package app.homeredirect.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import app.homeredirect.tv.adb.AdbClient;
import app.homeredirect.tv.adb.AdbVpnService;

/**
 * Instant Home: a small helper program (native/homekeyd.c, based on Stickman's remapd) that runs as
 * the shell user and takes the remote for itself, so Fire OS never sees a short Home press. It tells
 * us about each press over a local connection, and we open the launcher straight away. A held Home
 * goes on to Fire OS (the quick menu). Holding Back for 10 seconds stops it and switches the
 * redirect off, until the user switches it on again (the way out if the helper ever misbehaves).
 * <p>
 * It's part of the redirect: while Redirect Home button is on, the helper runs whenever it can,
 * unless the user switched Instant Home off (Prefs.instant). Only shell can run it, so it's started through the TV's own ADB
 * (adb/AdbVpnService), like Set up on this TV (which starts it the first time). It keeps running
 * until the TV restarts; then this starts it again as soon as possible (when the redirect service
 * connects, at boot, or when the app opens). Until it's running, and whenever it can't run, the
 * normal redirect (the black cover) catches Home: the two never clash, because while the helper
 * runs, Fire OS doesn't get short Home presses at all.
 */
final class FastHome {
    static final int VPN_REQUEST = 44;
    private static final String TAG = RedirectService.TAG;
    private static final int PORT = 47811;              // native/homekeyd.c
    static final String DIR = "/data/local/tmp/homeredirect";
    private static final String KEY_WORKED = "fast_home_worked";       // it started at least once
    /**
     * Paused: the redirect (or just Instant Home) is off, but the helper was left running (passing every Home press on to
     * Fire OS) because Home Redirect couldn't start it again by itself, as with an always-on VPN.
     * Switching the redirect back on then brings instant Home straight back, with no setup.
     */
    private static final String KEY_PAUSED = "fast_home_paused";
    private static final String STARTED = "FAST_STARTED", RELEASED = "FAST_RELEASED";
    /** With an always-on VPN: start instant Home from another device (a computer, phone or server). */
    static final String COMMAND = "adb shell \"content read --uri content://app.homeredirect.tv/instant | sh\"";
    /** Keep my VPN on: the VPN app Home Redirect switches on after the helper starts (instead of always-on). */
    static final String KEY_KEEP_VPN = "keep_vpn", KEY_KEEP_VPN_ON = "keep_vpn_on";
    private static final long KEEP_EVERY = 120000;
    /**
     * After a restart, the helper's short VPN waits until Wi-Fi or Ethernet works (validated), for at most this
     * long after boot. On Wi-Fi, starting it while the TV was still connecting made Amazon's home see no working
     * network and open Fire TV's Network page (GreatestDonkiiy, reproduced on Arron's stick 13/12).
     */
    private static final long NET_WAIT_UNTIL = 180000;
    private static boolean netWaitSaid;

    /** A network other than a VPN that Android has checked reaches the internet. Not knowable: true. */
    static boolean networkReady(Context c) {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        && nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return true;
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    /** Waits before each automatic restart after the helper stopped unexpectedly; then it gives up. */
    private static final long[] RETRY = {5000, 30000, 120000, 600000};

    /** What setup instant Home still needs, from state(). */
    static final String READY = "ready", SETUP = "setup", ADB_OFF = "adb", VPN_BLOCKED = "vpn";

    private static final Object lock = new Object();
    private static Context app;
    private static Thread watcher;
    private static String why;                          // what asked for the latest check
    private static boolean starting;
    private static int retries;
    private static long nextTry;
    private static String lastBlocker;
    private static volatile boolean connected;
    private static volatile Socket socket;
    private static volatile Runnable listener;          // the settings screen, to refresh itself
    private static boolean keeping;                     // the keep-my-VPN-on check is scheduled

    private FastHome() {}

    static boolean running() { return connected; }

    // ------------------------------------------------------------------ self mode

    private static volatile OutputStream helperOut;     // the connection to the helper, while connected
    private static volatile String selfSent;            // what we last told this helper: a launcher, "-", or null

    /** The helper opens the launcher itself (Repair.blocked), so no accessibility service is needed. */
    static boolean selfMode() {
        String s = selfSent;
        return connected && s != null && !s.equals("-");
    }

    /**
     * Tells the helper whether to open the launcher itself (see homekeyd.c, Self mode): on TVs that refuse
     * our accessibility service, Android freezes the app, so it can't answer HOME in time. Cheap: only sends
     * when it changes. Any thread.
     */
    static void syncSelf(Context c) {
        final Context a = c.getApplicationContext();
        new Thread(new Runnable() { @Override public void run() {
            OutputStream out = helperOut;
            if (out == null || !connected || helperVersion < SELF_MODE) return;
            String want = "-";
            if (Prefs.instant(a) && Repair.blocked(a)) {
                Intent i = Launchers.openIntent(a, Prefs.target(a));
                if (i != null && i.getComponent() != null) want = i.getComponent().flattenToShortString();
            }
            synchronized (out) {
                if (want.equals(selfSent)) return;
                try {
                    out.write(("SELF " + want + "\n").getBytes("UTF-8"));
                    out.flush();
                    selfSent = want;
                    Log.i(TAG, want.equals("-") ? "instant Home: self mode off"
                            : "instant Home: self mode on (the accessibility service isn't allowed to run), helper opens " + want);
                    changed();
                } catch (Exception e) {
                    // the connection is ending; the next one asks again
                }
            }
        }}, "HomeRedirectSelfMode").start();
    }

    /** For Report a problem: how it's doing, and why it didn't start last time. */
    static String describe(Context c) {
        String r = remote, error = lastError;
        if (connected) return "helper " + helperVersion + " running, remote " + (r == null ? "not known yet" : r)
                + (selfMode() ? ", opens the launcher itself" : "");
        return (starting() ? "starting" : "helper not running") + " (" + state(c) + ")"
                + (error == null ? "" : ", last try: " + error);
    }

    private static volatile String lastError;           // why the helper didn't start, the last time we tried

    /** The helper is being started right now. */
    static boolean starting() { synchronized (lock) { return starting; } }

    /** What the helper said about the remote: "ok ...", "notfound ...", "nocopy ...", "busy ..."; null if not connected. */
    private static volatile String remote;
    static final String NO_COPY = "nocopy", HELD_ELSEWHERE = "busy";

    /** The first word of the helper's remote state while connected, or null. */
    static String remoteState() {
        String r = remote;
        if (!connected || r == null) return null;
        int sp = r.indexOf(' ');
        return sp < 0 ? r : r.substring(0, sp);
    }
    static void setListener(Runnable r) { listener = r; }

    private static double sinceBoot() { return SystemClock.elapsedRealtime() / 1000.0; }

    /** Instant Home runs whenever it's switched on (and stays connected while paused). */
    private static boolean wanted(Context c) {
        return Prefs.instant(c) || Prefs.get(c).getBoolean(KEY_PAUSED, false);
    }

    /** The redirect is off but the helper is still running, passing Home on to Fire OS. */
    static boolean paused(Context c) {
        return connected && !Prefs.instant(c) && Prefs.get(c).getBoolean(KEY_PAUSED, false);
    }

    /** The paused helper is gone (stopped, or the TV restarted): nothing is left to resume. */
    private static void unpause(Context c, String why) {
        if (!Prefs.get(c).getBoolean(KEY_PAUSED, false)) return;
        Prefs.get(c).edit().putBoolean(KEY_PAUSED, false).apply();
        Log.i(TAG, "instant Home: no longer paused (" + why + ")");
        changed();
    }

    /** From the settings: stop a paused helper, giving the remote fully back to Fire OS. */
    static void stopPaused(Context c) {
        unpause(c, "stopped by the user");
        if (!Prefs.instant(c)) stop(c, "stopped while paused");
    }

    /** Something the settings screen shows has changed. */
    static void changed() {
        Runnable r = listener;
        if (r != null) new Handler(Looper.getMainLooper()).post(r);
    }

    /**
     * Has the user allowed our connection request? Only reads the setting. VpnService.prepare()
     * must not be used just to check: for an app that's already allowed, Android also takes the
     * VPN slot for it, which drops a connected VPN such as Tailscale (unless it's always-on).
     */
    @SuppressWarnings("deprecation")   // checkOpNoThrow: its replacement needs API 29
    static boolean vpnAllowed(Context c) {
        try {
            android.app.AppOpsManager ops = (android.app.AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            return ops != null && ops.checkOpNoThrow("android:activate_vpn", android.os.Process.myUid(),
                    c.getPackageName()) == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return Prefs.get(c).getBoolean(KEY_WORKED, false);   // can't tell: assume it's still allowed
        }
    }

    /**
     * READY when it can start by itself; otherwise what's in the way: SETUP (never started here, or
     * the connection request isn't allowed: needs the user once), ADB_OFF, VPN_BLOCKED (another app
     * is the always-on VPN).
     */
    static String state(Context c) {
        if (TvSetup.alwaysOnVpn(c) != null) return VPN_BLOCKED;
        if (!TvSetup.adbOn(c)) return ADB_OFF;
        if (!Prefs.get(c).getBoolean(KEY_WORKED, false)) return SETUP;
        if (!vpnAllowed(c)) return SETUP;
        return READY;
    }

    /**
     * Make sure the helper is running if it should be: starts the watcher, which connects to the
     * helper, or starts it if it isn't running. Cheap to call often.
     */
    static void ensure(Context c, String reason) {
        synchronized (lock) {
            if (app == null) app = c.getApplicationContext();
            why = reason;
            nextTry = 0;
            retries = 0;
            if (watcher == null) {
                Log.i(TAG, String.format(java.util.Locale.US, "instant Home: first check (%s), %.1f s after boot", reason, sinceBoot()));
                watcher = new Thread(new Runnable() { @Override public void run() { watch(); } }, "HomeRedirectFastHome");
                watcher.setDaemon(true);
                watcher.start();
            }
            if (!keeping) {
                keeping = true;
                new Handler(Looper.getMainLooper()).postDelayed(keeper, 60000);
            }
            lock.notifyAll();
        }
    }

    // ------------------------------------------------------------------ keep my VPN on

    /** The VPN app to keep on, or null if Keep my VPN on is off. */
    static String keptVpn(Context c) {
        android.content.SharedPreferences p = Prefs.get(c);
        String pkg = p.getString(KEY_KEEP_VPN, null);
        return pkg != null && pkg.length() > 0 && p.getBoolean(KEY_KEEP_VPN_ON, false) ? pkg : null;
    }

    /** Remember the user's VPN app and switch Keep my VPN on on or off. */
    static void setKeptVpn(Context c, String pkg, boolean on) {
        android.content.SharedPreferences.Editor e = Prefs.get(c).edit();
        if (pkg != null) e.putString(KEY_KEEP_VPN, pkg);
        e.putBoolean(KEY_KEEP_VPN_ON, on).apply();
        Log.i(TAG, "keep my VPN on: " + (on ? "on (" + Prefs.get(c).getString(KEY_KEEP_VPN, "") + ")" : "off"));
        if (on) keepVpnOn(c);
    }

    /** Every couple of minutes: switch the user's VPN back on if it's off. */
    private static final Runnable keeper = new Runnable() { @Override public void run() {
        Context c;
        synchronized (lock) { c = app; }
        if (c != null) keepVpnOn(c);
        new Handler(Looper.getMainLooper()).postDelayed(this, KEEP_EVERY);
    }};

    /**
     * Keep my VPN on (for people who switched off always-on so instant Home can start): switch
     * their VPN app on if it isn't connected. Not while the helper is being started, since that
     * needs the VPN slot for a moment (and switches it back on afterwards).
     */
    static void keepVpnOn(Context c) {
        String pkg = keptVpn(c);
        if (pkg == null || TvSetup.alwaysOnVpn(c) != null) return;   // always-on: Android keeps it on
        synchronized (lock) { if (starting) return; }
        if (TvSetup.otherVpn(c)) return;
        Log.i(TAG, String.format(java.util.Locale.US, "keep my VPN on: %s is off, switching it on, %.1f s after boot", pkg, sinceBoot()));
        TvSetup.reconnect(c, pkg, null);
    }

    /**
     * After an app update. A running helper swaps itself for the new one when asked (see connect),
     * without our own connection, which would drop the user's VPN for a moment. One from before
     * 2.1.1 can't, so it's replaced with the start script; and if none is running, the watcher starts it.
     */
    static void refresh(Context c) {
        replaceOld = true;
        ensure(c, "app updated");
        int v = helperVersion;                          // already connected to an old one
        if (connected && v > 0 && v < SWAPS_ITSELF && Prefs.instant(c) && READY.equals(state(c)) && claim()) {
            updateAsked = true;
            replaceOld = false;
            start(c.getApplicationContext(), false, "app updated", null);
        }
    }

    /** Redirect Home button or Instant Home was switched on or off in the settings (already saved). */
    static void switched(Context c) {
        if (!Prefs.instant(c)) {
            // Without an always-on VPN (and so on) it starts again by itself when switched back on,
            // so stop it. Otherwise it couldn't, so keep it running and only pass Home on.
            if (connected && !READY.equals(state(c))) {
                Prefs.get(c).edit().putBoolean(KEY_PAUSED, true).apply();
                Log.i(TAG, "instant Home: paused (switched off; it can't start again by itself: "
                        + state(c) + "), Home goes to Fire OS");
                changed();
            } else {
                unpause(c, "switched off");
                stop(c, "switched off");
            }
            return;
        }
        if (Prefs.get(c).getBoolean(KEY_PAUSED, false)) {
            Prefs.get(c).edit().putBoolean(KEY_PAUSED, false).apply();
            Log.i(TAG, "instant Home: resumed (switched on)" + (connected ? "" : ", but the helper isn't running"));
        }
        ensure(c, "switched on");
        if (!READY.equals(state(c)) || !claim()) return;
        start(c.getApplicationContext(), true, "switched on", null);
    }

    /** Set up on this TV started the helper. */
    static void startedBySetup(Context c, String output) {
        if (output == null || !output.contains(STARTED)) {
            Log.i(TAG, "instant Home: not started by setup (" + output + ")");
            return;
        }
        Prefs.get(c).edit().putBoolean(KEY_WORKED, true).apply();
        Log.i(TAG, String.format(java.util.Locale.US, "instant Home: helper started by setup, %.1f s after boot", sinceBoot()));
    }

    private static boolean claim() {
        synchronized (lock) {
            if (starting) return false;
            starting = true;
            return true;
        }
    }

    /** The watcher: stays connected to the helper while it's wanted, and (re)starts it when needed. */
    private static void watch() {
        for (;;) {
            Context c;
            synchronized (lock) { c = app; }
            if (!wanted(c)) { idle(0); continue; }
            if (connect(c)) { idle(300); continue; }   // returns when the connection ends
            if (!Prefs.instant(c)) { unpause(c, "the helper isn't running"); continue; }   // paused: never start it
            String reason;
            synchronized (lock) {
                if (starting) { idleLocked(500); continue; }
                if (SystemClock.elapsedRealtime() < swappingUntil) { idleLocked(300); continue; }
                long wait = nextTry - SystemClock.elapsedRealtime();
                if (wait > 0) { idleLocked(wait); continue; }
                if (retries > RETRY.length) { idleLocked(0); continue; }   // gave up until the next ensure()
                String s = state(c);
                if (!READY.equals(s)) {
                    if (!s.equals(lastBlocker)) Log.i(TAG, "instant Home: can't start the helper (" + s
                            + "); Home goes through the normal redirect");
                    lastBlocker = s;
                    idleLocked(5000);   // look again soon: another device may start it (always-on VPN)
                    continue;
                }
                lastBlocker = null;
                if (SystemClock.elapsedRealtime() < NET_WAIT_UNTIL && !networkReady(c)) {
                    if (!netWaitSaid) Log.i(TAG, String.format(java.util.Locale.US,
                            "instant Home: waiting for the network before starting the helper, %.1f s after boot", sinceBoot()));
                    netWaitSaid = true;
                    idleLocked(1000);
                    continue;
                }
                if (netWaitSaid) {
                    netWaitSaid = false;
                    Log.i(TAG, String.format(java.util.Locale.US, "instant Home: network ready, %.1f s after boot", sinceBoot()));
                }
                reason = why == null ? "check" : why;
                starting = true;
            }
            start(c, false, reason, null);
            idle(500);
        }
    }

    private static void idle(long ms) {
        synchronized (lock) { idleLocked(ms); }
    }

    private static void idleLocked(long ms) {
        try { lock.wait(ms); } catch (InterruptedException ignored) { }
    }

    private static boolean updateAsked, turnedAway;
    private static volatile int helperVersion;          // what the connected helper said it is; 0 = not yet
    private static volatile boolean replaceOld;         // the app was just updated
    private static volatile long swappingUntil;         // the helper is swapping itself for a new one
    private static final int SWAPS_ITSELF = 3;          // the first helper VERSION that knows UPDATE (2.1.1)
    private static final int SELF_MODE = 6;             // the first that knows SELF

    /**
     * Once per process (so once after each update): ask the running helper to swap itself for ours.
     * It does nothing if it's already the same. An older helper is replaced with the start script,
     * if the app was just updated and can run it.
     */
    private static void updateHelper(Context c, int version, OutputStream out) throws java.io.IOException {
        if (updateAsked || !Prefs.instant(c)) return;
        if (version >= SWAPS_ITSELF) {
            updateAsked = true;
            replaceOld = false;
            swappingUntil = SystemClock.elapsedRealtime() + 15000;
            out.write("UPDATE\n".getBytes("UTF-8"));
            out.flush();
            Log.i(TAG, "instant Home: asked the helper (" + version + ") to update itself if needed");
        } else if (replaceOld && READY.equals(state(c)) && claim()) {
            updateAsked = true;
            replaceOld = false;
            start(c, false, "app updated", null);
        }
    }

    /** Talks to the helper until the connection ends. False if it isn't running. */
    private static boolean connect(Context c) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
        } catch (Exception e) {
            try { s.close(); } catch (Exception ignored) { }
            return false;
        }
        socket = s;
        boolean released = false, hadHello = false;
        try {
            s.setTcpNoDelay(true);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            OutputStream out = s.getOutputStream();
            selfSent = null;
            helperOut = out;
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("HELLO ")) {
                    // It hangs up on anyone but its own app, so only now is this a working connection.
                    connected = true;
                    turnedAway = false;
                    synchronized (lock) { retries = 0; nextTry = 0; }
                    Log.i(TAG, String.format(java.util.Locale.US, "instant Home: connected to the helper, %.1f s after boot", sinceBoot()));
                    changed();
                    int version = 0;
                    try { version = Integer.parseInt(line.substring(6).trim()); } catch (NumberFormatException ignored) { }
                    helperVersion = version;
                    updateHelper(c, version, out);
                    // Give the redirect service a moment to start (it may still be switching on after boot).
                    final Context sc = c;
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override public void run() { syncSelf(sc); }
                    }, 4000);
                } else if (line.equals("HOME")) {
                    // Answer first: the helper hands the press to Fire OS if we don't, or say NO.
                    // Paused (redirect off): always NO, so Home goes to Fire OS as usual.
                    boolean ok = Prefs.instant(c) && RedirectService.takeHomeFromHelper();
                    out.write((ok ? "OK\n" : "NO\n").getBytes("UTF-8"));
                    out.flush();
                } else if (line.startsWith("KEY ")) {
                    // One of the remote's app buttons: what the user chose for it, or NO to leave it
                    // to Fire OS. Paused (redirect off): always NO, like Home.
                    boolean ok = false;
                    if (Prefs.instant(c)) {
                        try {
                            int code = Integer.parseInt(line.substring(4).trim());
                            ok = Buttons.known(code) && RedirectService.takeButtonFromHelper(code);
                        } catch (NumberFormatException ignored) { }
                    }
                    out.write((ok ? "OK\n" : "NO\n").getBytes("UTF-8"));
                    out.flush();
                } else if (line.equals("RELEASED")) {
                    released = true;
                } else if (line.startsWith("REMOTE ")) {
                    String r = line.substring(7);
                    if (!r.equals(remote)) {
                        remote = r;
                        Log.i(TAG, "instant Home: remote " + r);
                        changed();
                    }
                }
            }
        } catch (Exception e) {
            // the helper stopped, or we closed the connection
        } finally {
            try { s.close(); } catch (Exception ignored) { }
            helperOut = null;
            selfSent = null;
            socket = null;
            hadHello = connected;
            connected = false;
            helperVersion = 0;
            remote = null;
        }
        if (!hadHello) {
            // It hung up without a word: a helper from before Home Redirect was uninstalled and
            // installed again. It stops by itself within seconds; look again shortly.
            if (!turnedAway) Log.i(TAG, "instant Home: the helper running isn't ours; waiting for it to stop");
            turnedAway = true;
            idle(3000);
            return true;
        }
        if (released) {
            unpause(c, "Back held for 10 seconds");
            releasedByBack(c);
        } else if (!Prefs.instant(c)) {
            unpause(c, "the helper stopped");
        } else {
            synchronized (lock) {
                if (starting) {
                    // our own start script is replacing it (after an app update): just reconnect
                    Log.i(TAG, "instant Home: the helper is being replaced");
                    return true;
                }
                if (SystemClock.elapsedRealtime() < swappingUntil) {
                    Log.i(TAG, "instant Home: the helper is swapping itself for the new one");
                    return true;
                }
                long wait = retries < RETRY.length ? RETRY[retries] : 0;
                retries++;
                nextTry = SystemClock.elapsedRealtime() + wait;
                why = "helper stopped";
                Log.i(TAG, "instant Home: the helper stopped unexpectedly"
                        + (retries <= RETRY.length ? "; starting it again in " + wait / 1000 + " s" : "; giving up until the app is opened"));
            }
        }
        changed();
        return true;
    }

    /**
     * The user held Back for 10 seconds (the helper has let go of the remote): switch the redirect
     * off, so nothing starts the helper again, even after a restart, until they switch it back on.
     * The launcher's own service is paused too, as when the redirect is switched off by hand.
     */
    private static void releasedByBack(final Context c) {
        Log.i(TAG, "instant Home: Back held for 10 seconds, switching the redirect off");
        Prefs.get(c).edit().putBoolean(Prefs.KEY_ENABLED, false).apply();
        android.content.ComponentName svc = Launchers.accessibilityService(c, Prefs.target(c));
        if (svc != null && Repair.isOn(c, svc) && Repair.allowed(c) && Repair.set(c, svc, false)) {
            Prefs.get(c).edit().putBoolean(Prefs.KEY_FEATURES_PAUSED, true).apply();
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() {
            Toast.makeText(c, "Home Redirect switched off. Switch Redirect Home button on again in Home Redirect.",
                    Toast.LENGTH_LONG).show();
        }});
        changed();
    }

    /** Stop the helper: it gives the remote back to Fire OS. */
    private static void stop(Context c, String why) {
        final Socket s = socket;
        Log.i(TAG, "instant Home: stopping the helper (" + why + ")");
        new Thread(new Runnable() { @Override public void run() {
            try {
                if (s != null) {
                    s.getOutputStream().write("STOP\n".getBytes("UTF-8"));
                    s.getOutputStream().flush();
                } else {
                    // not connected to it: connect just to stop it, in case it's running anyway
                    Socket t = new Socket();
                    t.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
                    t.setSoTimeout(2000);
                    t.getOutputStream().write("STOP\n".getBytes("UTF-8"));
                    // Stay until it hangs up: it checks who is connected, which needs us still here.
                    try { while (t.getInputStream().read() >= 0) { } } finally { t.close(); }
                }
            } catch (Exception ignored) {
            }
        }}, "HomeRedirectFastHomeOff").start();
        changed();
    }

    interface Result { void done(boolean ok, String error); }

    /**
     * Starts the helper through the TV's own ADB. byUser: the user just switched it on or set it
     * up, so a past Back hold no longer counts. The caller has set starting. The callback runs on the main thread.
     */
    private static void start(final Context c, final boolean byUser, final String reason, final Result result) {
        changed();
        final long t0 = SystemClock.elapsedRealtime();
        final boolean hadVpn = TvSetup.otherVpn(c);
        Log.i(TAG, String.format(java.util.Locale.US, "instant Home: starting the helper (%s), %.1f s after boot%s",
                reason, sinceBoot(), hadVpn ? "; a VPN is connected and will be switched back on" : ""));
        List<String> commands = new ArrayList<String>();
        if (hadVpn) commands.add("appops query-op ACTIVATE_VPN allow");
        commands.add(script(c, byUser));
        boolean ok = AdbVpnService.run(c, commands, "Starting instant Home", new AdbVpnService.Callback() {
            @Override public void done(List<String> outputs, String error) {
                String out = outputs.size() > (hadVpn ? 1 : 0) ? outputs.get(hadVpn ? 1 : 0) : "";
                long took = SystemClock.elapsedRealtime() - t0;
                boolean started = error == null && out.contains(STARTED);
                lastError = started ? null : error != null ? error : out.trim().replace('\n', ' ');
                if (started) {
                    Prefs.get(c).edit().putBoolean(KEY_WORKED, true).apply();
                    Log.i(TAG, String.format(java.util.Locale.US,
                            "instant Home: helper running, %.1f s after boot (starting took %d ms)", sinceBoot(), took));
                } else if (out.contains(RELEASED)) {
                    Log.i(TAG, "instant Home: not started, Back was held for 10 seconds (while Home Redirect wasn't listening)");
                    releasedByBack(c);
                } else {
                    Log.i(TAG, "instant Home: the helper didn't start (" + (error != null ? error : out.replace('\n', ' '))
                            + ", " + took + " ms)");
                    synchronized (lock) {
                        long wait = retries < RETRY.length ? RETRY[retries] : 0;
                        retries++;
                        nextTry = SystemClock.elapsedRealtime() + wait;
                    }
                }
                if (hadVpn) {
                    String pkg = TvSetup.vpnToReconnect(c, outputs.isEmpty() ? null : outputs.get(0));
                    TvSetup.reconnect(c, pkg, c instanceof Activity ? (Activity) c : null);
                }
                synchronized (lock) {
                    starting = false;
                    lock.notifyAll();
                }
                if (!hadVpn) keepVpnOn(c);   // Keep my VPN on: now the helper is running
                changed();
                if (result != null) result.done(started, started ? null : error != null ? error : out.trim());
            }
        });
        if (!ok) {
            Log.i(TAG, "instant Home: couldn't start the connection (busy, or not allowed)");
            synchronized (lock) {
                starting = false;
                nextTry = SystemClock.elapsedRealtime() + 10000;
            }
            changed();
            if (result != null) new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() {
                result.done(false, "busy");
            }});
        }
    }

    /**
     * Copies the helper out of the app (Android unpacks it as a library) to where the shell user
     * keeps files, replaces a running older copy, and starts it in its own session so it outlives
     * the ADB connection. Prints FAST_STARTED, or FAST_RELEASED when Back was held and the user
     * hasn't switched the redirect on since (the helper leaves a "released" file).
     */
    static String script(Context c, boolean byUser) {
        int uid = android.os.Process.myUid();           // the helper only talks to this app
        String lib = c.getApplicationInfo().nativeLibraryDir + "/libhomekeyd.so";
        return "D=" + DIR + "; mkdir -p $D && cd $D || { echo FAST_FAILED: no folder; exit 0; }; "
                + (byUser ? "rm -f released; "
                        : "[ -f released ] && { echo " + RELEASED + "; exit 0; }; ")
                + "alive() { P=$(cat homekeyd.pid 2>/dev/null); [ -n \"$P\" ] && [ \"$(cat /proc/$P/comm 2>/dev/null)\" = homekeyd ]; }; "
                + "NEW=0; cmp -s '" + lib + "' homekeyd || { cp '" + lib + "' homekeyd.new && chmod 755 homekeyd.new "
                + "&& mv homekeyd.new homekeyd && NEW=1; }; "
                + "[ \"$(cat uid 2>/dev/null)\" = " + uid + " ] || NEW=1; "   // an older one, or from before a reinstall
                + "if alive && [ $NEW = 1 ]; then kill $P; sleep 0.5; fi; "
                + "alive || { rm -f state; setsid nohup ./homekeyd " + uid + " '" + c.getPackageCodePath() + "' </dev/null >/dev/null 2>&1 & }; "
                + "i=0; while [ $i -lt 30 ] && ! alive; do sleep 0.1; i=$((i+1)); done; "
                + "if alive; then echo " + STARTED + " $P; else echo FAST_FAILED: not running; fi";
    }

    /**
     * For COMMAND (SetupScript serves it): starts the helper from another device's ADB, for TVs
     * where Home Redirect can't start it itself (an always-on VPN). Only while the redirect is on.
     */
    static String externalScript(Context c) {
        // Not set up, or set up and undone: a server running this every minute mustn't bring it back.
        if (!Repair.setUp(c)) {
            return "echo 'Home Redirect is not set up on this TV. Open it there first.'\n";
        }
        if (!Prefs.enabled(c)) {
            return "echo 'Redirect Home button is off in Home Redirect. Switch it on first.'\n";
        }
        if (!Prefs.instant(c)) {
            return "echo 'Instant Home is off in Home Redirect. Switch it on first.'\n";
        }
        // Running isn't enough: wait (up to 3 s) for the helper to say whether it holds the remote.
        String report = "i=0; while [ $i -lt 30 ]; do S=$(cat state 2>/dev/null); "
                + "case \"$S\" in ''|starting*) sleep 0.1; i=$((i+1));; *) break;; esac; done; "
                + "case \"$S\" in "
                + "ok*) echo 'Instant Home is running.';; "
                + "notfound*) echo \"Instant Home is running. It will take hold of your remote when you next press "
                + "a button on it.\";; "
                + "nocopy*) echo \"Instant Home can't work on this TV: Fire OS doesn't let it take hold of the "
                + "remote. Home still goes to your launcher, with the short loading screen. Please let us know "
                + "your Fire TV model: " + ISSUES + "\";; "
                + "busy*) echo \"Instant Home can't take hold of the remote: another app is holding it (for "
                + "example a button remapper). Remove that app, then run this again.\";; "
                + "*) echo \"Instant Home started, but hasn't said yet whether it has your remote. Run this again "
                + "in a moment to check.\";; "
                + "esac";
        return script(c, true)
                .replace("echo " + STARTED + " $P", report)
                .replace("FAST_FAILED: ", "Instant Home did not start: ") + "\n";
    }

    /** Where people can report a TV instant Home doesn't work on. */
    static final String ISSUES = "https://github.com/Home-Redirect/firetv-home-redirect/issues";

    // ------------------------------------------------------------------ the settings screen

    /** The Setup row was selected. */
    static void selected(final Activity a, final Runnable refresh) {
        String s = state(a);
        if (VPN_BLOCKED.equals(s) && a instanceof SettingsActivity && TvSetup.alwaysOnVpn(a) != null) {
            ((SettingsActivity) a).alwaysOnChoices();   // the ways round it
            return;
        }
        if (VPN_BLOCKED.equals(s)) {
            String vpn = TvSetup.alwaysOnVpn(a);
            Log.i(TAG, "instant Home: blocked by always-on VPN " + vpn);
            TvSetup.dialog(a, "Instant Home isn't available",
                    "Your VPN is set as always-on on this TV. While it is, Fire TV won't let any other "
                            + "app make even a brief connection, so Home Redirect can't start the helper that "
                            + "makes Home instant.\n\nNothing else changes: Home still goes to your launcher, "
                            + "with the short loading screen.", null, null);
            return;
        }
        if (ADB_OFF.equals(s)) {
            TvSetup.dialog(a, "Turn on ADB debugging",
                    "Instant Home runs a small helper on your TV, started through the TV's ADB debugging "
                            + "setting, so that needs to stay on.\n\n"
                            + "Go to Settings > My Fire TV > Developer options and turn on ADB debugging, then "
                            + "come back here.",
                    "Open Settings", new Runnable() { @Override public void run() { TvSetup.openDeveloperOptions(a); } });
            return;
        }
        TvSetup.dialog(a, "Instant Home",
                "Home opens your launcher straight away, with no black screen. Holding Home still opens "
                        + "Fire TV's quick menu.\n\n"
                        + "If your TV asks:\n"
                        + "1. Connection request: press Down, then select OK.\n"
                        + "2. Allow USB debugging? Tick Always allow from this computer, then select OK "
                        + "(not Back).\n\n"
                        + "If you ever need to switch it off quickly, hold Back for 10 seconds."
                        + (TvSetup.otherVpn(a) ? "\n\nYour VPN disconnects for a moment now and after each "
                                + "restart, then comes back on." : ""),
                "Set up", new Runnable() { @Override public void run() { askForVpn(a, refresh); } });
    }

    private static Runnable pendingRefresh;

    private static void askForVpn(Activity a, Runnable refresh) {
        if (vpnAllowed(a)) {   // already allowed: don't call prepare(), which would drop a connected VPN now
            startByUser(a, refresh);
            return;
        }
        Intent ask;
        try {
            ask = VpnService.prepare(a);
        } catch (Exception e) {
            failed(a, "This TV doesn't allow the connection Home Redirect needs.");
            return;
        }
        if (ask == null) {
            startByUser(a, refresh);
            return;
        }
        pendingRefresh = refresh;
        try {
            a.startActivityForResult(ask, VPN_REQUEST);
        } catch (Exception e) {
            failed(a, "This TV doesn't allow the connection Home Redirect needs.");
        }
    }

    /** From SettingsActivity.onActivityResult. */
    static void vpnAnswered(Activity a, boolean ok) {
        Runnable refresh = pendingRefresh;
        pendingRefresh = null;
        if (refresh == null) refresh = new Runnable() { @Override public void run() { } };
        if (ok) startByUser(a, refresh);
        else if (TvSetup.alwaysOnVpn(a) != null) selected(a, refresh);   // explains
        else failed(a, "The connection request was turned down.");
    }

    private static void startByUser(final Activity a, final Runnable refresh) {
        synchronized (lock) { if (app == null) app = a.getApplicationContext(); }
        if (!claim()) {
            Toast.makeText(a, "Instant Home is already starting", Toast.LENGTH_SHORT).show();
            return;
        }
        final AlertDialog working = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Starting\u2026")
                .setMessage("If your TV asks \"Allow USB debugging?\", tick Always allow from this computer, "
                        + "then select OK.")
                .setCancelable(false)
                .show();
        start(a, true, "set up from the settings", new Result() {
            @Override public void done(boolean ok, String error) {
                try { working.dismiss(); } catch (Exception ignored) { }
                if (a.isFinishing() || a.isDestroyed()) return;
                if (ok) {
                    ensure(a, "set up");
                    Toast.makeText(a, Prefs.enabled(a) ? "Instant Home is on. Press Home to try it."
                            : "Instant Home is ready. Switch Redirect Home button on to use it.", Toast.LENGTH_LONG).show();
                } else if (AdbClient.NO_ANSWER.equals(error)) {
                    failed(a, "The TV didn't get an answer to \"Allow USB debugging?\". Turn ADB debugging off "
                            + "and on again in Developer options, then try again and select OK.");
                } else if (AdbVpnService.OTHER_VPN.equals(error)) {
                    failed(a, "Another VPN app took over the connection while the helper was starting. Try again.");
                } else if ("busy".equals(error)) {
                    failed(a, "Home Redirect is busy with its connection. Try again in a moment.");
                } else {
                    failed(a, "The helper didn't start (" + error + ").");
                }
                refresh.run();
            }
        });
    }

    private static void failed(Activity a, String why) {
        TvSetup.dialog(a, "Couldn't set up instant Home",
                why + "\n\nHome still goes to your launcher the usual way. If it keeps happening, select "
                        + "Report a problem in Home Redirect.", null, null);
    }
}
