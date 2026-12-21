package app.homeredirect.tv;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends the Home button to the launcher the user picked.
 *
 * How a redirect works:
 *  1. Detect that the built-in home screen is coming up. Two sources:
 *     - the system log (needs READ_LOGS): Fire OS logs "START ... category.HOME ..." the
 *       instant Home is pressed, often a second before anything is drawn;
 *     - accessibility window events: the built-in home activity appearing (also catches
 *       Back to home and waking from sleep).
 *  2. Put a black cover over the screen straight away (with the logo animation if it takes a moment).
 *  3. Open the chosen launcher once the built-in home has settled (opening it any earlier
 *     makes Fire OS stall for ~0.5 s), then keep checking until the launcher is really in
 *     front, re-opening it if the built-in home pops back on top.
 *  4. Take the cover away shortly after the launcher is confirmed in front.
 *
 * While the cover is up, remote presses are ignored, so pressing OK on the black screen
 * can't open whatever was selected on the hidden built-in home screen.
 *
 * Only the built-in launcher's exact home activity triggers a redirect, so its other
 * screens (Fire OS Settings lives inside the Amazon launcher) are left alone.
 */
public class RedirectService extends AccessibilityService
        implements SharedPreferences.OnSharedPreferenceChangeListener {

    static final String TAG = "HomeRedirect";

    // Timings (ms). Tuned on a Fire TV Stick 4K Max (2nd gen).
    private static final long FALLBACK_OPEN = 900;     // open the launcher even if no settle event
    private static final long POLL = 300;              // how often to check while redirecting
    private static final long STALE = 150;             // ignore "launcher in front" reports this soon
    private static final long RELAUNCH_GAP = 350;      // minimum gap between re-opens
    private static final long HOLD_AFTER_ARRIVAL = 450;// let Fire OS finish its fade first
    private static final long COVER_LIMIT = 3500;      // the cover never stays longer than this
    private static final long LOADER_DELAY = 250;      // no animation flicker on quick switches

    private static final Pattern START_LINE =
            Pattern.compile("START u\\d+ \\{.*category\\.HOME.*cmp=([\\w.]+)/.*from uid (\\d+)");
    // Some apps open the built-in home on purpose, e.g. a launcher's "System settings" button
    // goes Settings -> Amazon home -> Amazon settings. Don't redirect for this long after that.
    private static final long APP_HANDOFF = 2500;
    // Fire OS's own screens that open the built-in home when they're done, as a Home press would:
    // the profile picker shown on wake-up ("Who's watching?") and the consent screen before it.
    // When one of these opens it, redirect as usual.
    private static final Set<String> WAKE_SCREENS = new HashSet<>(Arrays.asList(
            "com.amazon.ftv.profilepicker", "com.amazon.tv.consents"));
    // Without the system log we can't tell who opened the home screen, so wait this long to
    // see whether it's about to move on to another screen (like Settings) before redirecting.
    private static final long SETTLE_NO_LOG = 150;
    // A Home press that wakes the TV: Fire OS opens its own home as it wakes, just after we've
    // opened the launcher. For this long after such a press, that is taken as part of the press.
    private static final long WAKE_HOME = 8000;
    private static final long JUST_WOKE = 2000;
    // At startup Fire OS's boot screen (FallbackHome, part of Amazon's Settings app) opens the
    // built-in home once the TV is ready, often a moment before this service is running. For
    // this long after boot, a home opened by that app is taken as the TV's own start-up.
    private static final String BOOT_SCREEN = "com.amazon.tv.settings.v2";
    private static final long BOOT_WINDOW = 180000;          // screen on this recently: the press woke it

    private final Handler main = new Handler(Looper.getMainLooper());

    private String target;                          // chosen launcher package
    private volatile boolean usable;                // launcher chosen, installed, redirect switched on
    private Map<String, Set<String>> stockHomes = Collections.emptyMap();

    // redirect state (main thread only)
    private boolean redirecting;
    private long redirectStart, lastOpen;
    private boolean targetArrived;
    private String lastStockActivity = "";          // last built-in launcher screen we saw
    private long appHandoffUntil;                   // built-in home was opened by an app
    private boolean screenOn = true;
    private long screenOnAt;                        // uptime the screen last came on
    private long wakeHomeUntil;                     // a Home press just woke the TV

    // A button set to Amazon's home opened it: leave it alone until Home is pressed, the launcher is
    // opened or the TV sleeps. Apps opened from it can come back to it.
    private boolean visiting;
    private long visitAt;

    // cover
    private WindowManager wm;
    private FrameLayout cover;
    private LoaderView logo;                        // the app logo, breathing
    private boolean coverShown;
    private int keysIgnored;                        // remote presses swallowed under the cover

    // update notice
    private static final long NOTICE_TIME = 10000;
    private LinearLayout notice;
    private TextView noticeTitle;
    private boolean noticeShown;

    // system log watcher
    private volatile boolean logRunning;
    private volatile Process logProcess;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onServiceConnected() {
        if (Repair.testNoService()) {               // testing self mode: act as if the TV refused us
            if (android.os.Build.VERSION.SDK_INT >= 24) disableSelf();
            return;
        }
        if (Repair.freshStart(this)) return;        // comes straight back with a clean start
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        running = this;
        Prefs.get(this).registerOnSharedPreferenceChangeListener(this);
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addDataScheme("package");
        registerReceiver(packagesChanged, f);
        IntentFilter sf = new IntentFilter(Intent.ACTION_SCREEN_ON);
        sf.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenChanged, sf);
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        screenOn = pm == null || pm.isInteractive();
        otherInput = Prefs.cec(this).getBoolean(CEC_OTHER, false);
        ourAddress = Prefs.cec(this).getString(CEC_OURS, null);
        reload();
        startLogWatcher();
        Log.i(TAG, "running; launcher=" + target + " built-in homes=" + stockHomes.keySet()
                + " systemLog=" + logRunning);
        FastHome.ensure(this, "redirect service connected");   // as early as possible after boot
        FastHome.syncSelf(this);                    // running after all: the app opens the launcher again
        FastHome.changed();
        if (justBooted()) main.postDelayed(startupCheck, 500);
        learnOurAddress();
    }

    /**
     * Our physical address on the HDMI chain, from what Fire OS has already said on it: it
     * announces the address whenever this box joins the CEC chain (a restart, an HDMI change),
     * and on every Home it handles itself. The backlog is read once at start-up, because the
     * lines don't repeat while Instant Home takes every press, and without the address the
     * lines of the other devices can't be told apart from ours (see tvMessage).
     */
    private void learnOurAddress() {
        if (ourAddress != null) return;
        new Thread(new Runnable() { @Override public void run() {
            try {
                Process p = new ProcessBuilder("logcat", "-d", "-s", "HDMI:D")
                        .redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                for (String line; (line = r.readLine()) != null; ) {
                    if (line.contains("[S]:<Active Source>") || line.contains("[S]:<Report Physical Address>")) {
                        cecUs(line);
                        if (ourAddress != null) break;
                    }
                }
                p.destroy();
                if (ourAddress != null) Log.i(TAG, "our HDMI address from the log: " + ourAddress);
            } catch (Exception e) {
                Log.w(TAG, "couldn't read the HDMI log for our address", e);
            }
        }}, "HomeRedirectCec").start();
    }

    private static boolean justBooted() {
        return SystemClock.elapsedRealtime() < BOOT_WINDOW;
    }

    private static boolean startupChecked;              // once per boot (this process)

    /**
     * Just after boot: if the start-up screen opened the built-in home before we were running,
     * redirect it now. Only if that is still the last screen opened (read from the system log):
     * Fire TV Settings lives in the same app as the built-in home, so the window alone can't tell.
     */
    private final Runnable startupCheck = new Runnable() { @Override public void run() {
        if (startupChecked || !logRunning) return;
        startupChecked = true;
        new Thread(new Runnable() { @Override public void run() {
            String last = null;
            try {
                Process p = new ProcessBuilder("logcat", "-d", "-s", "ActivityTaskManager:I").redirectErrorStream(true).start();
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                for (String line; (line = r.readLine()) != null; ) if (line.contains("START u")) last = line;
                p.destroy();
            } catch (Exception e) {
                Log.w(TAG, "startup check: can't read the system log", e);
                return;
            }
            Matcher m = last == null ? null : START_LINE.matcher(last);
            if (m == null || !m.find()) return;
            final String pkg = m.group(1);
            final int uid = Integer.parseInt(m.group(2));
            main.post(new Runnable() { @Override public void run() {
                if (running != RedirectService.this || !usable || !screenOn || redirecting || visiting()) return;
                if (!stockHomes.containsKey(pkg) || !Arrays.asList(packagesOrNone(uid)).contains(BOOT_SCREEN)) return;
                if (!pkg.equals(topAppPackage())) return;
                appHandoffUntil = 0;
                beginRedirect("built-in home open at startup");
                main.removeCallbacks(fallbackOpen);
                main.postDelayed(fallbackOpen, SETTLE_NO_LOG);
            }});
        }}, "HomeRedirectStartup").start();
    }};

    @Override
    public void onDestroy() {
        if (running == this) {
            running = null;
            HomeSound.set(this, false);
            FastHome.changed();
        }
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(this);
        try { unregisterReceiver(packagesChanged); } catch (Exception ignored) { }
        try { unregisterReceiver(screenChanged); } catch (Exception ignored) { }
        stopLogWatcher();
        main.removeCallbacksAndMessages(null);
        removeCover();
        removeNotice();
        super.onDestroy();
    }

    /**
     * The TV's power, from Fire OS's HDMI-CEC log lines: off once the TV says it's going to
     * standby, on again when Fire OS wakes it or the TV asks for a source.
     */
    private volatile boolean tvOff;

    /**
     * The TV is on, but showing another input. Also from the HDMI-CEC lines: the devices on the
     * HDMI chain say when the TV's source changes, and Fire OS speaks for us when it handles a
     * Home itself. A Home press is then handed to Fire OS, whose own handling makes the TV
     * switch back to this box (see takeHomeFromHelper). Kept between runs of the service, so a
     * restart (and so of the log watcher that reads the lines) doesn't lose it: the lines only
     * come when something changes, and while Instant Home takes every press, nothing changes.
     */
    private volatile boolean otherInput;
    /** This box's physical address on the HDMI chain ("30:00" = HDMI 3.0.0.0), from the CEC lines. */
    private volatile String ourAddress;
    private static final String CEC_OTHER = "other_input", CEC_OURS = "our_address";

    private void tvMessage(String line) {
        // The TV (CEC address 0) reports its power: 00 on, 01 standby, 02 turning on, 03 turning off.
        boolean tvSaysOff = line.matches(".*\\[R\\]:<Report Power Status> 0.:90:0[13].*");
        if (line.contains("[R]:<Standby>") || line.contains("[S]:<Standby>") || tvSaysOff) {
            if (!tvOff) Log.i(TAG, "TV went to standby");
            tvOff = true;
        } else if (line.contains("[S]:<Text View On>") || line.contains("[S]:<Image View On>")
                || line.contains("[R]:<Request Active Source>") || line.contains("[R]:<Set Stream Path>")
                || line.contains("[R]:<Routing Change>") || line.matches(".*\\[R\\]:<Report Power Status> 0.:90:0[02].*")) {
            if (tvOff) Log.i(TAG, "TV is on again");
            tvOff = false;
        }
        // Whose picture the TV is showing. Fire OS speaks for us ([S]: our <Active Source> when it
        // handles a Home itself, and <Report Physical Address> whenever this box joins the CEC
        // chain); the other devices speak up when they take over, or when the TV switches input
        // (<Routing Change> ends with the address it switched to, <Set Stream Path> names the device
        // it's asking for). The bytes after the opcode are the physical address: the HDMI port a
        // device is plugged into ("30:00" = HDMI 3.0.0.0). That a Home press while the TV shows
        // another input should go to Fire OS (so the TV switches back) is decided in
        // takeHomeFromHelper.
        if (line.contains("[S]:<Active Source>")) {
            cecUs(line);
            cecOther(false);
        } else if (line.contains("[S]:<Report Physical Address>")) {
            cecUs(line);
        } else if (line.contains("[R]:<Active Source>") || line.contains("[R]:<Set Stream Path>")
                || line.contains("[R]:<Routing Change>")) {
            String a = cecAddress(line, line.contains("<Routing Change>") ? 4 : 2);
            if (a != null && ourAddress != null) cecOther(!a.equals(ourAddress));
        }
    }

    /** Reads the physical address at the end of a CEC line. fromByte is where it starts in the
     *  hex blob: 2 ("BF:82:30:00") for <Active Source> and friends, 4 for <Routing Change>, whose
     *  blob ends with the address switched to ("00:80:00:00:10:00"). Null if there isn't one. */
    private static String cecAddress(String line, int fromByte) {
        int space = line.lastIndexOf(' ');
        if (space < 0) return null;
        String[] hex = line.substring(space + 1).split(":");
        return hex.length < fromByte + 2 ? null : hex[fromByte] + ":" + hex[fromByte + 1];
    }

    /** Remembers the physical address Fire OS announced for this box. */
    private void cecUs(String line) {
        String a = cecAddress(line, 2);
        if (a == null || a.equals(ourAddress)) return;
        ourAddress = a;
        cecSave(CEC_OURS, a);
        Log.i(TAG, "our HDMI address: " + a);
    }

    /** Notes whose picture the TV is showing: another input (true) or this box (false). */
    private void cecOther(boolean other) {
        if (other == otherInput) return;
        otherInput = other;
        cecSave(CEC_OTHER, other);
        Log.i(TAG, other ? "the TV is now showing another input" : "the TV is showing this box again");
    }

    private void cecSave(String key, String value) { Prefs.cec(this).edit().putString(key, value).apply(); }
    private void cecSave(String key, boolean value) { Prefs.cec(this).edit().putBoolean(key, value).apply(); }

    private final BroadcastReceiver screenChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            boolean on = Intent.ACTION_SCREEN_ON.equals(i.getAction());
            if (on && !screenOn) screenOnAt = SystemClock.uptimeMillis();
            screenOn = on;
            if (!on) endVisit("screen off");
            if (redirecting || SystemClock.uptimeMillis() < wakeHomeUntil) Log.i(TAG, "screen " + (on ? "on" : "off"));
        }
    };

    @Override
    public void onInterrupt() {
        finishRedirect();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        reload();
    }

    private void reload() {
        target = Prefs.target(this);
        stockHomes = Launchers.stockHomes(this, target);
        HomeSound.set(this, Prefs.homeSound(this));
        usable = target != null && Prefs.enabled(this) && Launchers.openIntent(this, target) != null;
        // Switched off, or the launcher was removed, mid-redirect: take the cover away now
        // rather than leaving a black screen up until the time limit.
        if (!usable && redirecting) finishRedirect();
    }

    // Re-check when apps are installed/removed (e.g. the launcher is updated).
    private final BroadcastReceiver packagesChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { reload(); }
    };

    // ------------------------------------------------------------------ detection: window events

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        // An error here would take the process down, and Fire OS doesn't start a service that died
        // again until the app is opened by hand: Home would quietly stop working.
        try {
            handleEvent(e);
        } catch (Throwable ex) {
            Log.e(TAG, "error handling a window change", ex);
        }
    }

    /**
     * Amazon's home coming back by itself again and again (something opening it on purpose): four
     * times in ten seconds without a Home press, and it's left alone for a minute instead of
     * fighting it. A Home press (seen in the system log) always counts and resets this.
     */
    private boolean tugOfWar() {
        long now = SystemClock.uptimeMillis();
        if (now < restUntil) return true;
        if (now - bouncedAt > 10000) bounces = 0;
        bouncedAt = now;
        if (++bounces > 3) {
            bounces = 0;
            restUntil = now + 60000;
            Log.i(TAG, "built-in home keeps coming back: leaving it for a minute");
            return true;
        }
        return false;
    }

    private int bounces;
    private long bouncedAt, restUntil;

    /** On a visit to the built-in home. Not if a Home press could go unseen (no helper, no system log). */
    private boolean visiting() {
        return visiting && (logRunning || FastHome.running());
    }

    private void endVisit(String why) {
        if (!visiting) return;
        visiting = false;
        Log.i(TAG, "visit to built-in home over (" + why + ")");
    }

    private void handleEvent(AccessibilityEvent e) {
        if (e == null || !usable) return;
        // The service only subscribes to window state and window list changes.
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            String pkg = str(e.getPackageName());
            String cls = str(e.getClassName());
            if (pkg == null) return;

            if (pkg.equals(target)) {
                if (e.getEventTime() > visitAt + 1000) endVisit("launcher opened");
                if (redirecting && e.getEventTime() >= lastOpen && lastOpen > 0) onTargetArrived();
                return;
            }
            Set<String> homes = stockHomes.get(pkg);
            if (homes == null) return;                  // some other app: nothing to do

            if (homes.contains(cls)) {
                lastStockActivity = cls;
                if (SystemClock.uptimeMillis() < appHandoffUntil || visiting()) return;   // opened by an app
                // The built-in home screen itself is now in front.
                if (!redirecting) {
                    if (tugOfWar()) return;
                    beginRedirect("built-in home appeared");
                }
                main.removeCallbacks(fallbackOpen);
                if (logRunning) {
                    openTarget("built-in home settled");
                } else {
                    main.postDelayed(fallbackOpen, SETTLE_NO_LOG);
                }
            } else if (isActivity(pkg, cls)) {
                // Another screen of the built-in launcher (e.g. Fire OS Settings): leave it.
                lastStockActivity = cls;
                if (redirecting) finishRedirect();
            }
            return;
        }

        // Window list changed (no class name). Only useful as an early hint when the user
        // returns to the built-in home screen (e.g. with Back) and we're not redirecting yet.
        if (!redirecting && !visiting() && SystemClock.uptimeMillis() >= appHandoffUntil) {
            String top = topAppPackage();
            Set<String> homes = top == null ? null : stockHomes.get(top);
            if (homes != null && homes.contains(lastStockActivity)) {
                if (tugOfWar()) return;
                beginRedirect("back on built-in home");
                main.removeCallbacks(fallbackOpen);
                main.postDelayed(fallbackOpen, SETTLE_NO_LOG);
            }
        }
    }

    // ------------------------------------------------------------------ detection: system log

    private void startLogWatcher() {
        if (logRunning) return;
        if (checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "READ_LOGS not granted: using window events only (slower)");
            return;
        }
        logRunning = true;
        Thread t = new Thread(new Runnable() { @Override public void run() {
            while (logRunning) {
                long started = SystemClock.elapsedRealtime();
                try {
                    logProcess = Runtime.getRuntime().exec(new String[]{
                            "logcat", "-b", "system", "-b", "main", "-v", "brief", "-T", "1",
                            "ActivityTaskManager:I", "ActivityManager:I", "HDMI:D", "*:S"});
                    BufferedReader r = new BufferedReader(new InputStreamReader(logProcess.getInputStream()));
                    String line;
                    while (logRunning && (line = r.readLine()) != null) {
                        if (SystemClock.elapsedRealtime() - started < 800) continue; // old backlog
                        if (line.contains("HDMI")) { tvMessage(line); continue; }
                        Matcher m = START_LINE.matcher(line);
                        if (!m.find()) continue;
                        final String pkg = m.group(1);
                        final int uid = Integer.parseInt(m.group(2));
                        main.post(new Runnable() { @Override public void run() { onHomeStarting(pkg, uid); } });
                    }
                } catch (Exception ex) {
                    Log.w(TAG, "log watcher stopped", ex);
                } finally {
                    Process p = logProcess;
                    if (p != null) p.destroy();
                }
                if (logRunning) SystemClock.sleep(2000);
            }
        }}, "HomeRedirectLog");
        t.setDaemon(true);
        t.start();
        // On its own, so it can't hold up the watcher above.
        Thread size = new Thread(new Runnable() { @Override public void run() {
            growLog("main", 4);                     // about 25 minutes on a 4K Max
            growLog("system", 1);                   // hours
        }}, "HomeRedirectLogSize");
        size.setDaemon(true);
        size.start();
    }

    /** "main: ring buffer is 256 KiB (...", or "256Kb" before Android 10. */
    private static final Pattern LOG_SIZE = Pattern.compile("ring buffer is (\\d+) ?([KMG])");

    /**
     * Give a system log more room, so our lines are still there when someone saves a log after a
     * problem. Never makes it smaller. Android sets it back when the TV restarts, so this runs
     * each time the service starts.
     */
    private static void growLog(String buffer, int megabytes) {
        try {
            Matcher m = LOG_SIZE.matcher(logcat("-b", buffer, "-g"));
            if (!m.find()) return;
            long kb = Long.parseLong(m.group(1)) * ("K".equals(m.group(2)) ? 1 : "M".equals(m.group(2)) ? 1024 : 1024 * 1024);
            if (kb >= megabytes * 1024L) return;
            logcat("-b", buffer, "-G", megabytes + "M");
            Log.i(TAG, "log size (" + buffer + "): " + kb + " KB -> " + megabytes + " MB, now "
                    + logcat("-b", buffer, "-g").trim());
        } catch (Exception ex) {
            Log.i(TAG, "couldn't change the log size: " + ex);
        }
    }

    /** Runs logcat with these options and returns the first line it prints. */
    private static String logcat(String... options) throws Exception {
        String[] cmd = new String[options.length + 1];
        cmd[0] = "logcat";
        System.arraycopy(options, 0, cmd, 1, options.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            String line = new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
            p.waitFor();
            return line == null ? "" : line;
        } finally {
            p.destroy();
        }
    }

    private void stopLogWatcher() {
        logRunning = false;
        Process p = logProcess;
        if (p != null) p.destroy();
    }

    /** Fire OS is opening a home screen. uid 0/1000 = the system (Home pressed); see also WAKE_SCREENS. */
    private void onHomeStarting(String pkg, int uid) {
        if (running != this) return;                            // a late line after the service stopped
        if (!usable || !stockHomes.containsKey(pkg)) return;   // ignores our own launches
        String why = "Home pressed";
        if (uid != 0 && uid != 1000) {
            String opener = wakeScreen(uid);
            if (opener == null && !startupChecked && justBooted()
                    && Arrays.asList(packagesOrNone(uid)).contains(BOOT_SCREEN)) {
                startupChecked = true;                  // only the first one after boot
                opener = "the start-up screen";
            }
            if (opener == null) {
                // An app opened it deliberately (e.g. on its way to Fire TV Settings): leave it.
                appHandoffUntil = SystemClock.uptimeMillis() + APP_HANDOFF;
                Log.i(TAG, "built-in home opened by an app (uid " + uid + " " + packagesOf(uid)
                        + "), not redirecting");
                if (redirecting) finishRedirect();
                return;
            }
            why = "built-in home opened by " + opener;
        }
        endVisit(why);
        appHandoffUntil = 0;
        bounces = 0;                                            // a real Home press: always answered
        restUntil = 0;
        boolean afterWake = SystemClock.uptimeMillis() < wakeHomeUntil;
        // Without instant Home this is the press itself. Not as the TV wakes, or while it's asleep:
        // Fire OS opens its home by itself then.
        if ((uid == 0 || uid == 1000) && !afterWake && screenOn
                && SystemClock.uptimeMillis() - screenOnAt > JUST_WOKE) homeSound();
        beginRedirect(afterWake ? why + ", just after Home woke the TV" : why);
        main.removeCallbacks(fallbackOpen);
        if (afterWake) {
            // Our launcher is already open (or opening) behind it: bring it straight back. The
            // cover stays until the launcher is in front again (see finishLater).
            lastOpen = 0;
            openTarget("Fire OS opened its home on waking");
            main.postDelayed(fallbackOpen, RELAUNCH_GAP);
            return;
        }
        // Don't open the launcher yet: wait for the built-in home to settle (window event),
        // or open it anyway after a short wait.
        main.postDelayed(fallbackOpen, FALLBACK_OPEN);
    }

    /** The Fire OS screen in WAKE_SCREENS that runs as this uid, or null. */
    private String wakeScreen(int uid) {
        String[] pkgs = getPackageManager().getPackagesForUid(uid);
        if (pkgs != null) for (String p : pkgs) if (WAKE_SCREENS.contains(p)) return p;
        return null;
    }

    private String[] packagesOrNone(int uid) {
        String[] pkgs = getPackageManager().getPackagesForUid(uid);
        return pkgs == null ? new String[0] : pkgs;
    }

    private String packagesOf(int uid) {
        String[] pkgs = getPackageManager().getPackagesForUid(uid);
        return pkgs == null ? "?" : Arrays.toString(pkgs);
    }

    // ------------------------------------------------------------------ detection: fast Home helper

    /**
     * The fast Home helper (FastHome) caught a short Home press, so Fire OS never saw it and its
     * home screen isn't coming: just open the launcher. Called on FastHome's thread; false means
     * the helper should hand the press to Fire OS after all (redirect off, or no launcher).
     */
    static boolean takeHomeFromHelper() {
        final RedirectService s = running;
        if (s == null || !s.usable) return false;
        if (!s.screenOn || s.tvOff) {
            // The stick is asleep, or awake with the TV off (e.g. it woke itself just as the TV
            // went to standby). Only Fire OS's own Home wakes the stick and turns the TV on (CEC),
            // so let it have this one; the redirect then takes its home screen to the launcher.
            s.tvOff = false;
            Log.i(TAG, s.screenOn ? "Home while the TV is off: letting Fire OS turn it on"
                    : "Home while asleep: letting Fire OS wake the stick and TV");
            return false;
        }
        if (s.otherInput || s.launcherInFront()) {
            // The TV is on, but showing another input (a console, say) - either the CEC chain
            // said so, or the launcher is already in front, so this press would change nothing
            // on this box: both mean the only useful thing it can do is bring the TV over, and
            // the second press of a Home that opened the launcher unseen is exactly that. Only
            // Fire OS's own Home does it (it sends HDMI-CEC "you're on now" for this box), so
            // let it have this one; the redirect then takes its home screen to the launcher.
            // This press isn't instant (a short black cover); Fire OS's answer marks us the
            // TV's source again (see tvMessage), and the next press is.
            boolean other = s.otherInput;
            s.otherInput = false;
            s.cecSave(CEC_OTHER, false);
            Log.i(TAG, (other ? "Home with the TV on another input"
                    : "Home with the launcher already in front") + ": letting Fire OS switch it back");
            return false;
        }
        s.main.post(new Runnable() { @Override public void run() { s.openFromHelper(); } });
        return true;
    }

    /** The settings screen: let the user hear the Home sound they've just switched on. */
    static void previewHomeSound() {
        final RedirectService s = running;
        if (s == null) return;
        s.main.postDelayed(new Runnable() { @Override public void run() { HomeSound.play(s); } }, 400);
    }

    /** True if the launcher the Home button opens is already what's in front. A Home press
     *  would then change nothing on this box, so the only useful thing it can do is bring the
     *  TV over, which is what takeHomeFromHelper lets Fire OS do with it. */
    private boolean launcherInFront() {
        String top = topAppPackage();
        return target != null && target.equals(top);
    }

    /**
     * One of the remote's app buttons (Buttons), from the helper: opens what the user chose for it.
     * False (the helper then passes it on to Fire OS) for its normal thing, or if the app is gone.
     */
    static boolean takeButtonFromHelper(final int code) {
        final RedirectService s = running;
        if (s == null || !s.usable) return false;
        final String choice = Buttons.choice(s, code);
        if (choice == null) return false;
        if (Buttons.LAUNCHER.equals(choice)) return takeHomeFromHelper();
        // The screensaver (see below): Ambient, or else Android's "start it now" screen (SystemUI's
        // Somnambulator), which any app may open, with no animation.
        final boolean dream = Buttons.SCREENSAVER.equals(choice);
        final boolean amazon = Buttons.AMAZON_HOME.equals(choice);
        final boolean card = Buttons.SMART_HOME.equals(choice);
        final Intent app = amazon ? Launchers.builtInHome(s) : card ? Launchers.smartHomeCard(s) : dream
                ? new Intent(Intent.ACTION_MAIN).setClassName("com.android.systemui", "com.android.systemui.Somnambulator")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                : Launchers.appIntent(s, choice);
        if (app == null) return false;
        s.main.post(new Runnable() { @Override public void run() {
            if (s.redirecting) s.finishRedirect();
            s.main.removeCallbacks(s.fallbackOpen);
            if (amazon) {
                s.visiting = true;
                s.visitAt = SystemClock.uptimeMillis();
            }
            try {
                if (dream) {
                    // Amazon's Ambient opened directly: it starts itself as the screensaver at once,
                    // with no flash (the "start now" screen flashes first). That screen only if Ambient
                    // isn't there or won't open. Other screensavers come with launchers, which have
                    // their own settings for them.
                    try {
                        s.startActivity(new Intent().setClassName("com.amazon.tv.ftvambient",
                                "com.amazon.tv.ftvambient.MainActivity")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
                        Log.i(TAG, "opening Ambient directly (" + Buttons.name(code) + " button)");
                        return;
                    } catch (Exception ex) {
                        Log.w(TAG, "could not open Ambient directly: " + ex);
                    }
                    s.startActivity(app);
                }
                else if (card) s.startActivity(app, android.app.ActivityOptions.makeCustomAnimation(s,
                        R.anim.card_in, R.anim.stay).toBundle());   // what's on screen stays behind it
                else s.startActivity(app, android.app.ActivityOptions.makeCustomAnimation(s,
                        android.R.anim.fade_in, android.R.anim.fade_out).toBundle());
                Log.i(TAG, "opening " + choice + " (" + Buttons.name(code) + " button)");
            } catch (Exception ex) {
                Log.w(TAG, "could not open " + choice, ex);
            }
        }});
        return true;
    }

    /** Once per press: one the helper took can still bring up Fire OS's home (on waking). */
    private void homeSound() {
        long now = SystemClock.uptimeMillis();
        if (now - soundAt < SOUND_GAP) return;
        soundAt = now;
        HomeSound.play(this);
    }

    private static final long SOUND_GAP = 250;
    private long soundAt = -SOUND_GAP;

    private void openFromHelper() {
        long now = SystemClock.uptimeMillis();
        homeSound();
        endVisit("Home pressed");
        if (!screenOn || now - screenOnAt < JUST_WOKE) {
            // This press woke the TV, and Fire OS opens its own home as it wakes: that comes
            // after the launcher below, so catch it straight away (onHomeStarting).
            wakeHomeUntil = now + WAKE_HOME;
            Log.i(TAG, "Home woke the TV (screen " + (screenOn ? "on " + (now - screenOnAt) + " ms" : "off") + ")");
        }
        if (redirecting) {
            // The built-in home is already on its way (e.g. Fire OS's own on waking): don't
            // lift the cover over it, just open the launcher as part of that redirect.
            lastOpen = 0;
            openTarget("Home from the helper during a redirect");
            return;
        }
        Intent i = Launchers.openIntent(this, target);
        if (i == null) return;
        // No cover here, so fade like a real Home press: the current app
        // fades out and the launcher fades in. (Fire OS plays no closing
        // animation of its own when the launcher is brought back.)
        i.setFlags(i.getFlags() & ~Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(i, android.app.ActivityOptions.makeCustomAnimation(this,
                    android.R.anim.fade_in, android.R.anim.fade_out).toBundle());
            Log.i(TAG, "opening launcher (fast Home)");
            main.removeCallbacks(finishLater);
            main.postDelayed(afterFastHome, 1000);     // the update reminder, once the launcher is up
        } catch (Exception ex) {
            Log.w(TAG, "could not open launcher", ex);
        }
    }

    private final Runnable afterFastHome = new Runnable() { @Override public void run() { afterHome(); } };

    // ------------------------------------------------------------------ the redirect

    private void beginRedirect(String why) {
        if (!redirecting) {
            redirecting = true;
            targetArrived = false;
            redirectStart = SystemClock.uptimeMillis();
            lastOpen = 0;
            Log.i(TAG, "redirect: " + why);
        }
        main.removeCallbacks(finishLater);   // a new Home press cancels a pending reveal
        showCover();
        main.removeCallbacks(poll);
        main.postDelayed(poll, POLL);
        main.removeCallbacks(coverLimit);
        main.postDelayed(coverLimit, COVER_LIMIT);
    }

    private final Runnable fallbackOpen = new Runnable() { @Override public void run() {
        if (redirecting && !targetArrived) openTarget("fallback");
    }};

    private void openTarget(String why) {
        long now = SystemClock.uptimeMillis();
        if (lastOpen > 0 && now - lastOpen < RELAUNCH_GAP) return;
        Intent i = Launchers.openIntent(this, target);
        if (i == null) return;
        try {
            startActivity(i);
            lastOpen = now;
            Log.i(TAG, "opening launcher (" + why + ")");
        } catch (Exception ex) {
            Log.w(TAG, "could not open launcher", ex);
            finishRedirect();
        }
    }

    /** Checks every POLL ms while redirecting. */
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!redirecting) return;
            if (!usable || target == null) { finishRedirect(); return; }
            String top = topAppPackage();
            long sinceOpen = SystemClock.uptimeMillis() - lastOpen;
            if (target.equals(top) && lastOpen > 0 && sinceOpen >= STALE) {
                onTargetArrived();
                return;
            }
            if (top != null && stockHomes.containsKey(top) && lastOpen > 0) {
                openTarget("built-in home still in front");
            }
            main.postDelayed(this, POLL);
        }
    };

    private void onTargetArrived() {
        if (!redirecting || targetArrived) return;
        targetArrived = true;
        Log.i(TAG, "launcher in front " + (SystemClock.uptimeMillis() - redirectStart) + " ms after Home");
        main.removeCallbacks(poll);
        main.removeCallbacks(fallbackOpen);
        main.postDelayed(finishLater, HOLD_AFTER_ARRIVAL);
    }

    private final Runnable finishLater = new Runnable() { @Override public void run() {
        String top = topAppPackage();
        if (top != null && stockHomes.containsKey(top)) {
            // The built-in home came back in front of the launcher (as on waking): never lift
            // the cover onto it. Open the launcher again and wait for it (coverLimit still holds).
            Log.i(TAG, "built-in home in front again before the reveal");
            targetArrived = false;
            openTarget("built-in home back in front");
            main.removeCallbacks(poll);
            main.postDelayed(poll, POLL);
            return;
        }
        finishRedirect();
        afterHome();
    }};

    // ------------------------------------------------------------------ updates

    /**
     * Just landed on the launcher: a good moment (never mid-video) to check for an update,
     * at most every few hours, and to mention it at most once a day.
     */
    private void afterHome() {
        if (!Updates.enabled(this)) return;
        if (Updates.dueForCheck(this)) {
            new Thread(new Runnable() { @Override public void run() {
                Updates.check(RedirectService.this);
                main.post(remindUpdate);
            }}, "HomeRedirectUpdate").start();
        } else {
            main.post(remindUpdate);
        }
    }

    private final Runnable remindUpdate = new Runnable() { @Override public void run() {
        if (redirecting || !Updates.shouldRemind(RedirectService.this)) return;
        showNotice(Updates.available(RedirectService.this));
    }};

    /**
     * A small card in the corner, like a TV notification: it doesn't take focus, so the
     * launcher keeps working. While it's up, Play/Pause downloads and installs the update and
     * Back dismisses it.
     */
    private void showNotice(String version) {
        if (noticeShown || wm == null || version == null) return;
        try {
            float dp = getResources().getDisplayMetrics().density;
            if (notice == null) {
                notice = new LinearLayout(this);
                notice.setOrientation(LinearLayout.HORIZONTAL);
                notice.setGravity(Gravity.CENTER_VERTICAL);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Color.argb(235, 32, 32, 36));
                bg.setCornerRadius(18 * dp);
                notice.setBackground(bg);
                notice.setPadding((int) (16 * dp), (int) (14 * dp), (int) (22 * dp), (int) (14 * dp));
                notice.setElevation(8 * dp);

                ImageView icon = new ImageView(this);
                icon.setImageResource(R.drawable.icon);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams((int) (44 * dp), (int) (44 * dp));
                ilp.rightMargin = (int) (14 * dp);
                notice.addView(icon, ilp);

                LinearLayout text = new LinearLayout(this);
                text.setOrientation(LinearLayout.VERTICAL);
                noticeTitle = new TextView(this);
                noticeTitle.setTextColor(Color.WHITE);
                noticeTitle.setTextSize(16);
                noticeTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                text.addView(noticeTitle);
                // [play/pause] Update   [back] Dismiss
                LinearLayout keys = new LinearLayout(this);
                keys.setGravity(Gravity.CENTER_VERTICAL);
                keys.setPadding(0, (int) (4 * dp), 0, 0);
                int dim = Color.argb(200, 255, 255, 255);
                addKey(keys, RemoteIcon.PLAY_PAUSE, "Update", dim, dp, 0);
                addKey(keys, RemoteIcon.BACK, "Dismiss", dim, dp, (int) (18 * dp));
                text.addView(keys);
                notice.addView(text);
            }
            noticeTitle.setText("Home Redirect " + version + " is available");
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.BOTTOM | Gravity.END;
            lp.x = (int) (48 * dp);
            lp.y = (int) (40 * dp);
            lp.windowAnimations = android.R.style.Animation_Toast;
            wm.addView(notice, lp);
            noticeShown = true;
            Updates.dismissed(this);               // counts as today's reminder
            filterKeys(true);                      // only to catch Play/Pause and Back
            main.postDelayed(hideNotice, NOTICE_TIME);
        } catch (Exception e) {
            Log.w(TAG, "could not show the update notice", e);
        }
    }

    private void addKey(LinearLayout row, int icon, String label, int colour, float dp, int gap) {
        RemoteIcon i = new RemoteIcon(this, icon, colour);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams((int) (17 * dp), (int) (17 * dp));
        ilp.leftMargin = gap;
        ilp.rightMargin = (int) (6 * dp);
        row.addView(i, ilp);
        TextView t = new TextView(this);
        t.setTextColor(colour);
        t.setTextSize(13);
        t.setText(label);
        row.addView(t);
    }

    private final Runnable hideNotice = new Runnable() { @Override public void run() {
        removeNotice();
    }};

    private void removeNotice() {
        main.removeCallbacks(hideNotice);
        if (!noticeShown) return;
        noticeShown = false;
        if (!coverShown) filterKeys(false);
        try {
            wm.removeView(notice);
        } catch (Exception ignored) {
        }
    }

    private final Runnable coverLimit = new Runnable() { @Override public void run() {
        if (redirecting) Log.i(TAG, "cover time limit reached");
        finishRedirect();
    }};

    private void finishRedirect() {
        if (keysIgnored > 0) Log.i(TAG, "ignored " + keysIgnored + " remote presses under the cover");
        keysIgnored = 0;
        redirecting = false;
        main.removeCallbacks(finishLater);
        main.removeCallbacks(poll);
        main.removeCallbacks(fallbackOpen);
        main.removeCallbacks(coverLimit);
        removeCover();
    }

    // ------------------------------------------------------------------ cover

    private void showCover() {
        removeNotice();
        if (coverShown || wm == null) return;
        try {
            if (cover == null) {
                cover = new FrameLayout(this);
                cover.setBackgroundColor(Color.BLACK);
                float dp = getResources().getDisplayMetrics().density;
                logo = new LoaderView(this);
                cover.addView(logo, new FrameLayout.LayoutParams((int) (104 * dp), (int) (104 * dp), Gravity.CENTER));
            }
            logo.animate().cancel();
            logo.setVisibility(View.INVISIBLE);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE);
            lp.windowAnimations = 0;
            wm.addView(cover, lp);
            coverShown = true;
            filterKeys(true);
            main.postDelayed(showLoader, LOADER_DELAY);
        } catch (Exception ex) {
            Log.w(TAG, "could not show cover", ex);
        }
    }

    private final Runnable showLoader = new Runnable() { @Override public void run() {
        if (!coverShown) return;
        logo.restart();
        logo.setAlpha(0f);
        logo.setVisibility(View.VISIBLE);
        logo.animate().alpha(1f).setDuration(200).start();
    }};

    private void removeCover() {
        main.removeCallbacks(showLoader);
        if (!coverShown) return;
        if (!noticeShown) filterKeys(false);
        try {
            wm.removeViewImmediate(cover);
        } catch (Exception ignored) {
        }
        coverShown = false;
    }

    // ------------------------------------------------------------------ remote presses

    /**
     * Ask for remote presses only while the cover is up, so the rest of the time key presses
     * go straight to apps without passing through this service.
     */
    private void filterKeys(boolean on) {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            int flags = on ? info.flags | AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                    : info.flags & ~AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            if (flags == info.flags) return;
            info.flags = flags;
            setServiceInfo(info);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        try {
            return handleKey(e);
        } catch (Throwable ex) {
            Log.e(TAG, "error handling a key", ex);
            return false;                                       // the key goes on as normal
        }
    }

    private boolean handleKey(KeyEvent e) {
        if (noticeShown && !coverShown) {
            switch (e.getKeyCode()) {
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                    if (e.getAction() == KeyEvent.ACTION_UP) {
                        removeNotice();
                        Updates.install(this);
                    }
                    return true;
                case KeyEvent.KEYCODE_BACK:
                    if (e.getAction() == KeyEvent.ACTION_UP) removeNotice();
                    return true;
                default:
                    return false;                  // everything else goes to the launcher
            }
        }
        if (!coverShown) return false;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_HOME:            // let the system handle these as normal
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP:
                return false;
            default:
                if (e.getAction() == KeyEvent.ACTION_DOWN) keysIgnored++;
                return true;                       // swallow: the screen is covered
        }
    }

    // ------------------------------------------------------------------ settings helper

    private static volatile RedirectService running;

    /** Really running, not just written in the setting: some TVs take it off the list again. */
    static boolean isRunning() { return running != null || FireOs6.running; }

    /** This accessibility service itself (Fire OS 6 never runs it: FireOs6 stands in there). */
    static boolean accessibilityRunning() { return running != null; }

    private String highlightLabel;
    private String highlightIn;                     // the Settings app's package
    private long highlightUntil;

    /**
     * Move the remote's highlight onto an app in a Settings list (Home Redirect under Install
     * unknown apps), so one press of Select switches it. Fire OS opens the page before that
     * list, so this keeps watching for a while until the user opens it. Only highlights:
     * switching it on is always the user's choice.
     */
    static void highlightInSettings(final String label, final String settingsPkg) {
        final RedirectService s = running;
        if (s == null) return;
        s.main.post(new Runnable() { @Override public void run() {
            s.highlightLabel = label;
            s.highlightIn = settingsPkg;
            s.highlightUntil = SystemClock.uptimeMillis() + 30000;   // time to open the list
            s.main.removeCallbacks(s.highlight);
            s.main.postDelayed(s.highlight, 400);
        }});
    }

    private final Runnable highlight = new Runnable() { @Override public void run() {
        if (highlightLabel == null) return;
        if (SystemClock.uptimeMillis() > highlightUntil) { highlightLabel = null; return; }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            String pkg = root == null ? null : str(root.getPackageName());
            if (pkg != null && !pkg.equals(highlightIn) && !pkg.equals(getPackageName())) {
                highlightLabel = null;              // left Settings: stop looking
                return;
            }
            if (pkg != null && pkg.equals(highlightIn)) {
                List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByText(highlightLabel);
                for (AccessibilityNodeInfo n : found) {
                    if (!highlightLabel.contentEquals(n.getText() == null ? "" : n.getText())) continue;
                    AccessibilityNodeInfo row = n;
                    while (row != null && !row.isFocusable()) row = row.getParent();
                    if (row == null) continue;
                    if (row.isFocused() || row.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                        Log.i(TAG, "highlighted " + highlightLabel + " in " + root.getPackageName());
                        highlightLabel = null;
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        main.postDelayed(this, 300);                // page still loading: look again shortly
    }};

    // ------------------------------------------------------------------ helpers

    /** Package of the top-most app window (updates sooner than input focus does). */
    private String topAppPackage() {
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            for (AccessibilityWindowInfo w : wins) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root != null && root.getPackageName() != null) return root.getPackageName().toString();
                break;
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) return root.getPackageName().toString();
        } catch (Exception ignored) {
        }
        return null;
    }

    /** True if cls is a real activity of pkg (not a dialog, popup or view class). */
    private boolean isActivity(String pkg, String cls) {
        if (cls == null) return false;
        try {
            getPackageManager().getActivityInfo(new ComponentName(pkg, cls), 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static String str(CharSequence s) {
        return s == null ? null : s.toString();
    }
}
