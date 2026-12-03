package app.homeredirect.tv;

import android.content.Context;
import android.content.SharedPreferences;

/** Small wrapper around the app's settings. */
final class Prefs {
    private static final String FILE = "settings";
    static final String KEY_TARGET = "target_package";
    static final String KEY_SPINNER = "show_spinner";
    static final String KEY_ENABLED = "enabled";

    private Prefs() {}

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static String target(Context c) { return get(c).getString(KEY_TARGET, null); }
    static boolean spinner(Context c) { return get(c).getBoolean(KEY_SPINNER, true); }
    static boolean enabled(Context c) { return get(c).getBoolean(KEY_ENABLED, true); }
}
