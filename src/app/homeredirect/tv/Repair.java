package app.homeredirect.tv;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

/**
 * Switches the redirect service back on by itself.
 *
 * Android turns an accessibility service off when its app is force-stopped, and Fire OS
 * hides third-party services from its menus, so normally the only way back is ADB. With
 * WRITE_SECURE_SETTINGS (granted once over ADB, kept until the app is uninstalled) the app
 * can switch its own service back on: when Home Redirect is opened, at start-up and after
 * an update.
 */
public class Repair extends BroadcastReceiver {

    static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";

    /** Start-up and app update. */
    @Override
    public void onReceive(Context c, Intent i) {
        ensureServiceOn(c);
    }

    static String component(Context c) {
        return c.getPackageName() + "/" + RedirectService.class.getName();
    }

    static boolean allowed(Context c) {
        return c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean serviceOn(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (on == null) return false;
        String shortName = c.getPackageName() + "/.RedirectService";
        for (String s : on.split(":")) {
            if (s.equals(component(c)) || s.equals(shortName)) return true;
        }
        return false;
    }

    /**
     * Makes sure the redirect service is on, switching it on if needed and allowed. Other
     * accessibility services that are already on are kept. Returns true if it's on.
     */
    static boolean ensureServiceOn(Context c) {
        if (serviceOn(c)) return true;
        if (!allowed(c)) return false;
        try {
            ContentResolver r = c.getContentResolver();
            String on = Settings.Secure.getString(r, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String mine = component(c);
            Settings.Secure.putString(r, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    TextUtils.isEmpty(on) ? mine : on + ":" + mine);
            Settings.Secure.putInt(r, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            Log.i(RedirectService.TAG, "switched the redirect service back on");
        } catch (Exception e) {
            Log.w(RedirectService.TAG, "could not switch the redirect service on", e);
        }
        return serviceOn(c);
    }
}
