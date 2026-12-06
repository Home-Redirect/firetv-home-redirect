package app.homeredirect.tv;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

import app.homeredirect.tv.adb.AdbClient;
import app.homeredirect.tv.adb.AdbVpnService;

/**
 * "Set up on this TV": runs the same setup commands as the computer route, through the TV's own
 * ADB, with no computer. Fire OS refuses ADB connections from apps on the TV, so they go through
 * a short-lived VPN that only reaches the TV itself (see adb/AdbVpnService, from Stickman).
 * Two TV prompts: the VPN connection request, then "Allow USB debugging?". Both are explained
 * before they appear.
 */
final class TvSetup {
    static final int VPN_REQUEST = 43;
    private static final String TAG = RedirectService.TAG;
    /** Printed at the end of the setup commands. */
    private static final String DONE = "HOME_REDIRECT_SETUP_DONE";

    private final Activity activity;
    private final Runnable computerSetup;   // the fallback, offered when this doesn't work
    private AlertDialog working;
    private boolean retried;
    private boolean hadVpn;                 // a VPN app was connected when setup started
    private static final String KEY_RECONNECT = "reconnect_vpn";

    TvSetup(Activity activity, Runnable computerSetup) {
        this.activity = activity;
        this.computerSetup = computerSetup;
    }

    /** The row was selected: check ADB debugging, then explain what's about to happen. */
    void start() {
        retried = false;
        if (!adbOn(activity)) {
            dialog("Turn on ADB debugging first",
                    "Home Redirect sets itself up through the TV's ADB debugging setting.\n\n"
                            + "1. Go to Settings > My Fire TV > About and select your device name "
                            + "(e.g. Fire TV Stick 4K Max) 7 times, until it says you're a developer. "
                            + "Skip this if Developer options is already in My Fire TV.\n\n"
                            + "2. Go back to Settings > My Fire TV > Developer options and turn on ADB debugging.\n\n"
                            + "3. Come back here and select Set up on this TV again.",
                    "Open Settings", new Runnable() { @Override public void run() { openDeveloperOptions(); } });
            return;
        }
        if (alwaysOnVpn(activity) != null) {
            alwaysOnBlocked();
            return;
        }
        hadVpn = otherVpn(activity);
        Log.i(TAG, "setup on this TV: VPN connected at start: " + hadVpn);
        String vpn = hadVpn
                ? "\n\nYou're using a VPN at the moment. It will be disconnected while setup runs, and "
                        + "Home Redirect switches it back on afterwards (or opens it, so you can).\n"
                : "";
        dialog("Set up on this TV",
                "Home Redirect will set itself up, the same way a computer would. It takes a few "
                        + "seconds, and your TV will ask two questions:\n\n"
                        + "1. Connection request. Home Redirect opens a private connection to the TV "
                        + "itself. None of your internet traffic goes through it, and it closes as soon "
                        + "as setup is done. Select OK.\n\n"
                        + "2. Allow USB debugging? Tick Always allow from this computer, then select OK "
                        + "(not Back). This is Home Redirect asking for the TV's permission."
                        + vpn
                        + "\n\nAfterwards, you can switch ADB debugging off again if you like.",
                "Start", new Runnable() { @Override public void run() { askForVpn(); } });
    }

    private void askForVpn() {
        Intent ask;
        try {
            ask = VpnService.prepare(activity);
        } catch (Exception e) {
            failed("This TV doesn't allow the connection Home Redirect needs.");
            return;
        }
        if (ask == null) {
            run();
            return;
        }
        try {
            activity.startActivityForResult(ask, VPN_REQUEST);
        } catch (Exception e) {
            failed("This TV doesn't allow the connection Home Redirect needs.");
        }
    }

    /** From SettingsActivity.onActivityResult. */
    void vpnAnswered(boolean ok) {
        if (ok) run();
        else if (alwaysOnVpn(activity) != null) alwaysOnBlocked();
        else failed("The connection request was turned down, so Home Redirect couldn't set itself up.");
    }

    /**
     * Another VPN app is set as "always-on". Android then ignores OK on any other app's connection
     * request, so this route can't work until that's switched off (Fire OS has no menu for it).
     */
    private void alwaysOnBlocked() {
        String app = alwaysOnVpn(activity);
        Log.i(TAG, "setup on this TV: blocked by always-on VPN " + app);
        failed("Your VPN is set as always-on on this TV. While it is, Fire TV won't let any "
                + "other app make even a brief connection, so Home Redirect can't set itself up here.");
    }

    /**
     * Note which VPN app to switch back on afterwards. Android only lets one VPN run, so ours
     * replaced it. The shell lists the apps allowed to run a VPN; if that's one app besides this
     * one, it's the one that was connected. Otherwise we can't tell, and just say so later.
     */
    private void rememberVpn(String allowed) {
        String pkg = vpnToReconnect(activity, allowed);
        Log.i(TAG, "setup on this TV: VPN to switch back on: " + (pkg.length() > 0 ? pkg : "unknown"));
        Prefs.get(activity).edit().putString(KEY_RECONNECT, pkg).apply();
    }

    /** From "appops query-op ACTIVATE_VPN allow": the one other VPN app, or "" if it isn't clear. */
    static String vpnToReconnect(Context c, String allowed) {
        String found = "";
        int count = 0;
        if (allowed != null) {
            for (String line : allowed.split("\\s+")) {
                String p = line.trim();
                if (p.length() == 0 || p.equals(c.getPackageName()) || p.indexOf('.') < 0) continue;
                found = p;
                count++;
            }
        }
        return count == 1 ? found : "";
    }

    /**
     * After setup (from SettingsActivity once it has reopened, or straight after a failure):
     * switch the VPN that setup disconnected back on. Apps that accept "<package>.CONNECT_VPN"
     * (Tailscale does) reconnect by themselves; for any other, open the app so it's one press.
     * Android remembers the user already allowed that VPN, so it won't ask again.
     */
    static void reconnectVpn(final Activity a) {
        android.content.SharedPreferences p = Prefs.get(a);
        if (!p.contains(KEY_RECONNECT)) return;
        final String pkg = p.getString(KEY_RECONNECT, "");
        p.edit().remove(KEY_RECONNECT).apply();
        reconnect(a, pkg, a);
    }

    /**
     * Switch a VPN app back on. a: the screen the user is on, so the VPN app can be opened if it
     * doesn't reconnect by itself; null in the background, where it's only asked, never opened.
     */
    /** Does this VPN app accept "<package>.CONNECT_VPN", so it can be switched on from outside? */
    static boolean canAskToConnect(Context c, String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        Intent connect = new Intent(pkg + ".CONNECT_VPN").setPackage(pkg);
        return !c.getPackageManager().queryBroadcastReceivers(connect, 0).isEmpty();
    }

    static void reconnect(final Context c, final String pkg, final Activity a) {
        if (otherVpn(c)) return;                          // it's back already
        if (pkg == null || pkg.length() == 0) {
            if (a != null) Toast.makeText(a, "Open your VPN app to reconnect it", Toast.LENGTH_LONG).show();
            else Log.i(TAG, "a VPN was disconnected, and it isn't clear which app it was");
            return;
        }
        Intent connect = new Intent(pkg + ".CONNECT_VPN").setPackage(pkg);
        boolean canAsk = !c.getPackageManager().queryBroadcastReceivers(connect, 0).isEmpty();
        Log.i(TAG, "switching " + pkg + " back on" + (canAsk ? "" : a != null ? " (opening it)" : " (can't ask it)"));
        if (canAsk) {
            c.sendBroadcast(connect);
            if (a != null) Toast.makeText(a, "Switching your VPN back on", Toast.LENGTH_LONG).show();
            // If it didn't come back, open the app instead (only with the user there).
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() { @Override public void run() {
                boolean back = otherVpn(c);
                Log.i(TAG, pkg + (back ? " is back on" : " didn't come back" + (a != null ? ", opening it" : "")));
                if (!back && a != null) openVpnApp(a, pkg);
            }}, 8000);
        } else if (a != null) {
            openVpnApp(a, pkg);
        }
    }

    private static void openVpnApp(Activity a, String pkg) {
        PackageManager pm = a.getPackageManager();
        Intent open = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (open == null) open = pm.getLaunchIntentForPackage(pkg);
        if (open == null) {
            Toast.makeText(a, "Open your VPN app to reconnect it", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            a.startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Toast.makeText(a, "Select Connect in your VPN app to switch it back on", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(a, "Open your VPN app to reconnect it", Toast.LENGTH_LONG).show();
        }
    }

    /** The package set as the always-on VPN, if it's another app; null if none. */
    static String alwaysOnVpn(Context c) {
        try {
            String app = Settings.Secure.getString(c.getContentResolver(), "always_on_vpn_app");
            if (app == null || app.length() == 0 || app.equals(c.getPackageName())) return null;
            return app;
        } catch (Exception e) {
            return null;
        }
    }

    private void run() {
        List<String> commands = new ArrayList<String>();
        if (hadVpn) commands.add("appops query-op ACTIVATE_VPN allow");   // which VPN app to switch back on
        commands.add(script(activity.getPackageName()));
        commands.add(FastHome.script(activity, true));   // instant Home, while the connection is up
        boolean started = AdbVpnService.run(activity, commands, new AdbVpnService.Callback() {
            @Override public void done(List<String> outputs, String error) { finished(outputs, error); }
        });
        if (!started) {
            failed("Setup is already running, or the connection request wasn't accepted. Try again in a moment.");
            return;
        }
        working = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Setting up\u2026")
                .setMessage("If your TV asks \"Allow USB debugging?\", tick Always allow from this "
                        + "computer, then select OK.")
                .setCancelable(false)
                .show();
        leftAlign(working);
    }

    /**
     * The setup commands, each allowed to fail on its own, then a marker so we know it all ran.
     * Leaves out allowing updates: Fire OS ends the app the moment that changes, so it runs on
     * its own at the very end (see restart).
     */
    static String script(String pkg) {
        StringBuilder sh = new StringBuilder();
        String[] steps = SetupScript.steps(pkg);
        for (int i = 0; i < steps.length; i++) {
            if (steps[i].contains("REQUEST_INSTALL_PACKAGES")) continue;
            sh.append(steps[i]).append(" >/dev/null 2>&1 || echo failed:").append(i + 1).append("; ");
        }
        return sh.append("echo ").append(DONE).toString();
    }

    /** The step that lets Home Redirect install its updates (it ends the app on Fire OS). */
    static String lastStep(String pkg) {
        for (String step : SetupScript.steps(pkg)) {
            if (step.contains("REQUEST_INSTALL_PACKAGES")) return step;
        }
        return null;
    }

    private void finished(List<String> outputs, String error) {
        if (working != null) {
            try { working.dismiss(); } catch (Exception ignored) { }
            working = null;
        }
        if (hadVpn) rememberVpn(outputs.isEmpty() ? null : outputs.get(0));
        int at = hadVpn ? 1 : 0;
        String out = outputs.size() > at ? outputs.get(at) : "";
        FastHome.startedBySetup(activity, outputs.size() > at + 1 ? outputs.get(at + 1) : null);
        Log.i(TAG, "setup on this TV: error=" + error + " output=" + out.replace('\n', ' '));
        if (error == null && out.contains(DONE)) {
            restart(out.contains("failed:"));
            return;
        }
        if (AdbClient.NO_ANSWER.equals(error)) {
            promptClosed();
            return;
        }
        if (AdbVpnService.OTHER_VPN.equals(error)) {
            Prefs.get(activity).edit().remove(KEY_RECONNECT).apply();   // it's back already
            failed("Another VPN app took over the connection while setup was running. Try again, "
                    + "and if it keeps happening, close your VPN app first.");
            return;
        }
        failed("Setup didn't finish (" + error + ").");
        reconnectVpn(activity);
    }

    /**
     * "Allow USB debugging?" got no answer. On Fire OS that usually means it was closed with Back:
     * it isn't shown again until ADB debugging restarts. With Auto-repair already allowed, restart
     * it here and try once more; otherwise explain how.
     */
    private void promptClosed() {
        if (!retried && Repair.allowed(activity)) {
            retried = true;
            Toast.makeText(activity, "Asking again: tick Always allow, then select OK", Toast.LENGTH_LONG).show();
            final ContentResolver cr = activity.getContentResolver();
            new Thread(new Runnable() { @Override public void run() {
                try {
                    Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 0);
                    Thread.sleep(1500);
                    Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1);
                    Thread.sleep(3000);                   // ADB back up and listening
                } catch (Exception ignored) {
                }
                activity.runOnUiThread(new Runnable() { @Override public void run() {
                    if (!activity.isFinishing()) run();
                }});
            }}, "HomeRedirectAdbRestart").start();
            return;
        }
        reconnectVpn(activity);
        dialog("The TV didn't get an answer",
                "Fire TV only asks \"Allow USB debugging?\" once, until ADB debugging is restarted.\n\n"
                        + "1. Go to Settings > My Fire TV > Developer options, and turn ADB debugging off, "
                        + "then on again.\n\n"
                        + "2. Come back here and select Set up on this TV again.\n\n"
                        + "3. When the TV asks, tick Always allow from this computer, then select OK (not Back).",
                "Open Settings", new Runnable() { @Override public void run() { openDeveloperOptions(); } });
    }

    private void failed(String why) {
        dialog("Couldn't set up on this TV",
                why + "\n\nYou can still set up with a computer or a phone instead.",
                "Use a computer", computerSetup);
    }

    /**
     * Done. The new permissions (reading the system log in particular) only apply to a fresh
     * start, so reopen Home Redirect in a moment and end this copy. Auto-repair then switches
     * the redirect on, just like after the computer setup.
     */
    private void restart(boolean someFailed) {
        Toast.makeText(activity, someFailed ? "Set up, with one or two steps skipped. Restarting\u2026"
                : "All set up. Home Redirect is restarting\u2026", Toast.LENGTH_LONG).show();
        Intent open = new Intent(activity, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int flags = PendingIntent.FLAG_CANCEL_CURRENT
                | (android.os.Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(activity, 1, open, flags);
        AlarmManager am = (AlarmManager) activity.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 3000, pi);
        // Last, allow updates. On Fire OS that ends this app straight away, which is the restart
        // we want anyway; the alarm above brings it back. Elsewhere, end it here.
        String last = lastStep(activity.getPackageName());
        List<String> commands = new ArrayList<String>();
        if (last != null) commands.add(last + " >/dev/null 2>&1");
        boolean started = !commands.isEmpty() && AdbVpnService.run(activity, commands, new AdbVpnService.Callback() {
            @Override public void done(List<String> outputs, String error) {
                Log.i(TAG, "setup on this TV: updates step error=" + error);
                endSoon(300);
            }
        });
        if (!started) endSoon(1000);
    }

    private void endSoon(long delay) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() { @Override public void run() {
            activity.finishAffinity();
            android.os.Process.killProcess(android.os.Process.myPid());
        }}, delay);
    }

    // ------------------------------------------------------------------ helpers

    static boolean adbOn(Context c) {
        return Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
    }

    /** Is a VPN app (such as Tailscale) connected? Ours would replace it while setup runs. */
    static boolean otherVpn(Context c) {
        // Fire OS doesn't always show another app's VPN to us as a network (Tailscale's wasn't),
        // but its link (tun0 and the like) is always listed.
        try {
            for (java.net.NetworkInterface n : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                String name = n.getName() == null ? "" : n.getName();
                if (n.isUp() && name.matches("(tun|ppp|wg|tailscale|ipsec)[0-9]*")) {   // not tunl0 (always there)
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void openDeveloperOptions() {
        openDeveloperOptions(activity);
    }

    static void openDeveloperOptions(Activity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Exception e) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    private void dialog(String title, String message, String action, final Runnable onAction) {
        dialog(activity, title, message, action, onAction);
    }

    /** A message with Close, and optionally a button that runs onAction. Left-aligned. */
    static void dialog(Activity activity, String title, String message, String action, final Runnable onAction) {
        AlertDialog.Builder b = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title).setMessage(message).setNegativeButton("Close", null);
        if (onAction != null) b.setPositiveButton(action, new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) { onAction.run(); }
        });
        leftAlign(b.show());
    }

    /** A message with two choices and Close. Left-aligned. */
    static void dialog2(Activity activity, String title, String message, String first, final Runnable onFirst,
                        String second, final Runnable onSecond) {
        AlertDialog.Builder b = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title).setMessage(message).setNegativeButton("Close", null)
                .setNeutralButton(first, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { onFirst.run(); }
                })
                .setPositiveButton(second, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { onSecond.run(); }
                });
        leftAlign(b.show());
    }

    /** Fire OS centres each line of a dialog's message: steps read better from one edge. */
    private static void leftAlign(AlertDialog d) {
        TextView message = (TextView) d.findViewById(android.R.id.message);
        if (message != null) {
            message.setGravity(Gravity.START);
            message.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        }
    }
}
