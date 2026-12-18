package app.homeredirect.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import app.homeredirect.tv.adb.AdbClient;
import app.homeredirect.tv.adb.AdbVpnService;

/**
 * Undo setup: takes back everything the setup commands allowed, stops and removes the instant Home
 * helper, and clears Home Redirect's settings, so it's as it was when first installed. An app can't
 * take back its own permissions, so this needs ADB like setup did: from the TV itself (the same
 * brief connection as Set up on this TV) or from a computer.
 */
final class UndoSetup {
    static final int VPN_REQUEST = 45;
    static final String COMMAND = "adb shell \"content read --uri content://app.homeredirect.tv/undo | sh\"";
    private static final String TAG = RedirectService.TAG;
    private static final String STARTED = "UNDO_STARTED";
    private static final String MARKER = "/data/local/tmp/homeredirect-undo";
    private static final long GIVE_UP = 15000;

    private UndoSetup() {}

    /**
     * The commands, served by SetupScript. All in one function, so the shell has read every line
     * before the first one stops the app that's handing them over. The app is stopped first:
     * otherwise Auto-repair would switch the service back on, and start the helper again.
     */
    static String script(Context c) {
        String pkg = c.getPackageName();
        // The launcher's own service goes off too if it was switched on here: Fire OS hides that
        // switch, so nobody could turn it off afterwards, and it can keep bringing the launcher back.
        String launcher = "";
        ComponentName svc = featuresService(c);
        if (svc != null) launcher = "|'" + svc.flattenToString() + "'|'" + svc.flattenToShortString() + "'";
        return "undo() {\n"
                + "am force-stop " + pkg + "\n"
                // the accessibility services, keeping everyone else's
                + "L=$(settings get secure enabled_accessibility_services); N=\n"
                + "[ \"$L\" = null ] && L=\n"
                + "O=$IFS; IFS=:\n"
                + "for s in $L; do case \"$s\" in ''|" + pkg + "/*" + launcher + ") ;; *) N=\"${N:+$N:}$s\";; esac; done\n"
                + "IFS=$O\n"
                + "if [ -n \"$N\" ]; then settings put secure enabled_accessibility_services \"$N\"\n"
                + "else settings delete secure enabled_accessibility_services; settings put secure accessibility_enabled 0; fi\n"
                // the instant Home helper and its folder
                + "P=$(cat " + FastHome.DIR + "/homekeyd.pid 2>/dev/null)\n"
                + "[ -n \"$P\" ] && [ \"$(cat /proc/$P/comm 2>/dev/null)\" = homekeyd ] && kill $P\n"
                + "rm -rf " + FastHome.DIR + "\n"
                // what SetupScript.steps() allowed, and the connection request
                + "pm revoke " + pkg + " android.permission.WRITE_SECURE_SETTINGS\n"
                + "pm revoke " + pkg + " android.permission.READ_LOGS\n"
                + "appops set " + pkg + " SYSTEM_ALERT_WINDOW default\n"
                + "appops set " + pkg + " REQUEST_INSTALL_PACKAGES default\n"
                + "appops set " + pkg + " GET_USAGE_STATS default\n"
                + "appops set " + pkg + " ACTIVATE_VPN default\n"
                + "dumpsys deviceidle whitelist -" + pkg + "\n"
                // its settings, and its own key for the TV's ADB
                + "pm clear " + pkg + "\n"
                + "am start -n " + pkg + "/.SettingsActivity\n"
                + "}\n"
                + "undo </dev/null >/dev/null 2>&1\n"
                + "echo 'Done. Home Redirect is back to how it was when first installed.'\n";
    }

    /** The chosen launcher's own service, if the user switched its features on here; otherwise null. */
    private static ComponentName featuresService(Context c) {
        if (!Prefs.get(c).getBoolean(Prefs.KEY_LAUNCHER_FEATURES, false)) return null;
        return Launchers.accessibilityService(c, Prefs.target(c));
    }

    /**
     * On the TV: the same script, left running by itself, because it stops Home Redirect and the
     * connection with it. If that connection replaced a VPN app's, ask the app to connect again at
     * the end (Home Redirect has forgotten about it by then).
     * When this command ends, the TV hangs up on everything it started: hence the trap, and not
     * ending until the script has made its marker file.
     */
    private static String tvCommand(Context c, boolean hadVpn) {
        String pkg = c.getPackageName();
        return "trap '' HUP; F=" + MARKER + "; rm -f $F; V=; "
                + (hadVpn ? "n=0; for p in $(appops query-op ACTIVATE_VPN allow); do case $p in " + pkg + ") ;; "
                        + "*.*) V=$p; n=$((n+1));; esac; done; [ $n = 1 ] || V=; " : "")
                + "S=$(content read --uri content://" + pkg + "/undo); "
                + "case \"$S\" in 'undo()'*) setsid nohup sh -c \": > $F; sleep 4\n$S\n"
                + "[ -z '$V' ] || am broadcast -a $V.CONNECT_VPN -p $V\" </dev/null >/dev/null 2>&1 & "
                + "i=0; while [ $i -lt 30 ] && ! [ -f $F ]; do sleep 0.1; i=$((i+1)); done; "
                + "if [ -f $F ]; then rm -f $F; echo " + STARTED + "; else echo not running; fi;; "
                + "*) echo no commands;; esac";
    }

    /** The row was selected: say what it does, and offer the ways to do it. */
    static void selected(final SettingsActivity a) {
        if (!TvSetup.adbOn(a)) {
            TvSetup.dialog(a, "Turn on ADB debugging first",
                    "Undoing setup goes through the TV's ADB debugging setting, like setup did.\n\n"
                            + "Go to Settings > My Fire TV > Developer options and turn on ADB debugging, then "
                            + "come back here.",
                    "Open Settings", new Runnable() { @Override public void run() { TvSetup.openDeveloperOptions(a); } });
            return;
        }
        ComponentName svc = featuresService(a);
        boolean keepsVpn = FastHome.keptVpn(a) != null && TvSetup.alwaysOnVpn(a) == null;
        String what = "Home goes back to Amazon's home. Everything setup allowed is taken back, and your choices "
                + "in Home Redirect are cleared, as if you'd just installed it."
                + (svc == null ? "" : " " + Launchers.label(a, svc.getPackageName()) + " features are switched off too.")
                + (keepsVpn ? "\n\nHome Redirect will no longer switch your VPN back on, so turn always-on back "
                        + "on if you used it before." : "")
                + "\n\nADB debugging stays on. You can switch it off in Developer options.";
        Runnable computer = new Runnable() { @Override public void run() { a.computerUndo(); } };
        if (TvSetup.alwaysOnVpn(a) != null) {
            TvSetup.dialog(a, "Undo setup", what + "\n\nYour VPN is set as always-on, so this needs a computer or phone.",
                    "Show me how", computer);
            return;
        }
        if (TvSetup.otherVpn(a)) what += "\n\nYour VPN is disconnected for a moment. If it doesn't come back by "
                + "itself, open your VPN app.";
        if (!FastHome.vpnAllowed(a)) what += "\n\nIf your TV shows a Connection request, press Down, then select OK.";
        TvSetup.dialog2(a, "Undo setup", what, "Use a computer", computer,
                "Undo", new Runnable() { @Override public void run() { askForVpn(a); } });
    }

    private static void askForVpn(SettingsActivity a) {
        if (FastHome.vpnAllowed(a)) {       // don't call prepare() here: it would drop a connected VPN now
            run(a);
            return;
        }
        try {
            Intent ask = VpnService.prepare(a);
            if (ask == null) run(a);
            else a.startActivityForResult(ask, VPN_REQUEST);
        } catch (Exception e) {
            failed(a, "This TV doesn't allow the connection Home Redirect needs.");
        }
    }

    /** From SettingsActivity.onActivityResult. */
    static void vpnAnswered(SettingsActivity a, boolean ok) {
        if (ok) run(a);
        else failed(a, "The connection request was turned down.");
    }

    private static void run(final SettingsActivity a) {
        List<String> commands = new ArrayList<String>();
        commands.add(tvCommand(a, TvSetup.otherVpn(a)));
        final AlertDialog[] working = new AlertDialog[1];
        boolean started = AdbVpnService.run(a, commands, "Undoing setup", new AdbVpnService.Callback() {
            @Override public void done(List<String> outputs, String error) {
                String out = outputs.isEmpty() ? "" : outputs.get(0);
                Log.i(TAG, "undo setup: error=" + error + " output=" + out.replace('\n', ' '));
                if (out.contains(STARTED)) {
                    // The script closes Home Redirect within seconds, before it changes anything.
                    // Still here after that: it didn't run.
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() { @Override public void run() {
                        Log.i(TAG, "undo setup: started, but nothing happened");
                        try { if (working[0] != null) working[0].dismiss(); } catch (Exception ignored) { }
                        if (!a.isFinishing() && !a.isDestroyed()) failed(a, "It started, but then stopped.");
                    }}, GIVE_UP);
                    return;
                }
                try { if (working[0] != null) working[0].dismiss(); } catch (Exception ignored) { }
                if (a.isFinishing() || a.isDestroyed()) return;
                failed(a, AdbClient.NO_ANSWER.equals(error)
                        ? "The TV didn't get an answer to \"Allow USB debugging?\". Turn ADB debugging off and on "
                                + "again in Developer options, then try again and select OK."
                        : "It didn't start (" + (error != null ? error : out) + ").");
            }
        });
        if (!started) {
            failed(a, "Home Redirect is busy with its connection. Try again in a moment.");
            return;
        }
        working[0] = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Undoing setup\u2026")
                .setMessage("Home Redirect closes, then opens again when it's done.\n\nIf your TV asks "
                        + "\"Allow USB debugging?\", select OK.")
                .setCancelable(false)
                .show();
    }

    private static void failed(final SettingsActivity a, String why) {
        TvSetup.dialog(a, "Couldn't undo setup", why + "\n\nNothing has changed. You can use a computer or phone instead.",
                "Use a computer", new Runnable() { @Override public void run() { a.computerUndo(); } });
    }
}
