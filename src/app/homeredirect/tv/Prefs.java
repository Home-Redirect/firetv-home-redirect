package app.homeredirect.tv;

import android.content.Context;
import android.content.SharedPreferences;

/** Small wrapper around the app's settings. */
final class Prefs {
    private static final String FILE = "settings";
    static final String KEY_TARGET = "target_package";
    static final String KEY_SPINNER = "show_spinner";   // older versions: loading spinner on/off
    static final String KEY_LOADER = "loader";
    static final String LOADER_LOGO = "logo", LOADER_SPINNER = "spinner", LOADER_OFF = "off";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_LAUNCHER_FEATURES = "launcher_features";   // keep the launcher's own service on
    static final String KEY_FEATURES_PAUSED = "launcher_features_paused"; // paused because the redirect is off

    private Prefs() {}

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static String target(Context c) { return get(c).getString(KEY_TARGET, null); }
    /** What to show on the black screen: the logo animation, a plain spinner, or nothing. */
    static String loader(Context c) {
        SharedPreferences p = get(c);
        String v = p.getString(KEY_LOADER, null);
        if (v != null) return v;
        return p.getBoolean(KEY_SPINNER, true) ? LOADER_LOGO : LOADER_OFF;
    }
    static boolean enabled(Context c) { return get(c).getBoolean(KEY_ENABLED, true); }
    static boolean launcherFeatures(Context c) {
        SharedPreferences p = get(c);
        return p.getBoolean(KEY_LAUNCHER_FEATURES, false) && !p.getBoolean(KEY_FEATURES_PAUSED, false);
    }
}
