package app.homeredirect.tv;

import android.content.Context;
import android.content.SharedPreferences;

/** Small wrapper around the app's settings. */
final class Prefs {
    private static final String FILE = "settings";
    static final String KEY_TARGET = "target_package";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_LAUNCHER_FEATURES = "launcher_features";   // keep the launcher's own service on
    static final String KEY_FEATURES_PAUSED = "launcher_features_paused"; // paused because the redirect is off
    static final String KEY_APPS_BUTTON = "apps_button";   // app the remote's APPS button opens; none = the launcher
    static final String APPS_AMAZON = "amazon";            // ...or left to Fire OS: Amazon's apps list

    private Prefs() {}

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static String target(Context c) { return get(c).getString(KEY_TARGET, null); }
    static String appsButton(Context c) { return get(c).getString(KEY_APPS_BUTTON, null); }
    static boolean enabled(Context c) { return get(c).getBoolean(KEY_ENABLED, true); }
    static boolean launcherFeatures(Context c) {
        SharedPreferences p = get(c);
        return p.getBoolean(KEY_LAUNCHER_FEATURES, false) && !p.getBoolean(KEY_FEATURES_PAUSED, false);
    }
}
