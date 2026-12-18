package app.homeredirect.tv;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Switches accessibility services on by itself: Home Redirect's own, and (if the user turned
 * it on) the chosen launcher's, which powers launcher features such as an app switcher.
 *
 * Android turns an accessibility service off when its app is force-stopped, and Fire OS
 * hides third-party services from its menus, so normally the only way back is ADB. With
 * WRITE_SECURE_SETTINGS (granted once over ADB, kept until the app is uninstalled) the app
 * can edit the list itself: when Home Redirect is opened, at start-up and after an update.
 * Other services in the list are always kept.
 */
public class Repair extends BroadcastReceiver {

    static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";

    /** Start-up and app update. */
    @Override
    public void onReceive(Context c, Intent i) {
        ensureServiceOn(c);
        ensureLauncherServiceOn(c);
        // At boot it has usually been started already, when the redirect service connected.
        // After an update, a helper that's still running is the old one: swap it for the new one.
        if (Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) FastHome.ensure(c, "boot completed");
        else FastHome.refresh(c);
        FireOs6.start(c, Intent.ACTION_BOOT_COMPLETED.equals(i.getAction()));   // Fire OS 6 only
    }

    static ComponentName mine(Context c) {
        return new ComponentName(c.getPackageName(), RedirectService.class.getName());
    }


    static boolean allowed(Context c) {
        return c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Set up at all: Auto-repair is allowed, or the service was switched on directly. Not after Undo setup. */
    static boolean setUp(Context c) {
        return allowed(c) || serviceOn(c);
    }

    /** The accessibility services that are switched on, as written in the setting. */
    static List<String> enabled(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        List<String> out = new ArrayList<>();
        if (on == null) return out;
        for (String s : on.split(":")) if (!s.isEmpty()) out.add(s);
        return out;
    }

    /** True if the service is in the list (in either its short or full spelling). */
    static boolean isOn(Context c, ComponentName svc) {
        for (String s : enabled(c)) {
            if (svc.equals(ComponentName.unflattenFromString(s))) return true;
        }
        return false;
    }

    static boolean serviceOn(Context c) {
        return isOn(c, mine(c));
    }

    /** Switch a service on or off, keeping every other service as it is. */
    static boolean set(Context c, ComponentName svc, boolean on) {
        if (!allowed(c)) return false;
        try {
            List<String> list = new ArrayList<>();
            for (String s : enabled(c)) {
                if (!svc.equals(ComponentName.unflattenFromString(s))) list.add(s);
            }
            if (on) list.add(svc.flattenToString());
            ContentResolver r = c.getContentResolver();
            Settings.Secure.putString(r, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, join(list));
            if (on) Settings.Secure.putInt(r, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            Log.i(RedirectService.TAG, "switched " + svc.flattenToShortString() + (on ? " on" : " off"));
        } catch (Exception e) {
            Log.w(RedirectService.TAG, "could not change " + svc.flattenToShortString(), e);
        }
        return isOn(c, svc) == on;
    }

    /**
     * Makes sure the redirect service is on, switching it on if needed and allowed.
     * Returns true if it's on.
     */
    static boolean ensureServiceOn(Context c) {
        if (testNoService()) {                     // acting as a TV that refuses the service
            if (serviceOn(c)) set(c, mine(c), false);
            return false;
        }
        if (serviceOn(c)) return true;
        set(c, mine(c), true);
        return serviceOn(c);
    }

    /** If the user turned on the launcher's features, keep its service on too. */
    static void ensureLauncherServiceOn(Context c) {
        if (!Prefs.launcherFeatures(c)) return;
        ComponentName svc = Launchers.accessibilityService(c, Prefs.target(c));
        if (svc != null && !isOn(c, svc)) set(c, svc, true);
    }

    /**
     * For testing self mode on a TV that allows the service: "adb shell setprop debug.homeredirect.noservice 1"
     * makes the app act as if the service were refused (it switches it off and leaves it off). Gone at restart.
     */
    static boolean testNoService() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return "1".equals(sp.getMethod("get", String.class).invoke(null, "debug.homeredirect.noservice"));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The TV won't run our accessibility service: set up (Auto-repair allowed), yet it isn't running and
     * isn't in the list. Fire OS 14 TVs with Fire TV built in were seen refusing it by device admin policy
     * (the setting reads null straight after we switch it on). FastHome then lets the helper open the
     * launcher itself (self mode).
     */
    static boolean blocked(Context c) {
        if (testNoService()) return true;
        return allowed(c) && !RedirectService.accessibilityRunning() && !serviceOn(c);
    }

    static String join(List<String> list) {
        StringBuilder b = new StringBuilder();
        for (String s : list) {
            if (b.length() > 0) b.append(':');
            b.append(s);
        }
        return b.toString();
    }

    private static final String KEY_BOUND_PID = "service_bound_pid";

    /**
     * Fire OS lets an accessibility service open apps straight after Home is pressed, but only
     * when the service was switched on normally. If the app's process is killed (for example by
     * a permission change) Android restarts the service without that allowance, and the launcher
     * then only opens after a 5-second block. So the first time the service starts in each new
     * process, switch it off and on again to give it a clean start. Needs Auto-repair.
     * Returns true if a restart was started.
     */
    static boolean freshStart(Context c) {
        if (!allowed(c)) return false;
        int pid = android.os.Process.myPid();
        android.content.SharedPreferences p = Prefs.get(c);
        if (p.getInt(KEY_BOUND_PID, 0) == pid) return false;       // already did it in this process
        p.edit().putInt(KEY_BOUND_PID, pid).commit();
        final Context app = c.getApplicationContext();
        final ComponentName svc = mine(app);
        Log.i(RedirectService.TAG, "restarting the redirect service cleanly");
        set(app, svc, false);
        // Separate handler: the service's own one is cleared when it stops.
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { set(app, svc, true); }
        }, 500);
        return true;
    }
}
