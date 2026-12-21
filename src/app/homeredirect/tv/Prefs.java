package app.homeredirect.tv;

import android.content.Context;
import android.content.SharedPreferences;

/** Small wrapper around the app's settings. */
final class Prefs {
    private static final String FILE = "settings";
    private static final String CEC_FILE = "cec";       // the TV's HDMI-CEC state, kept between runs of the service
    static final String KEY_TARGET = "target_package";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_INSTANT = "instant_home";                  // Instant Home, while the redirect is on
    static final String KEY_HOME_SOUND = "home_sound";                  // a sound on Home
    static final String KEY_TWICE = "home_twice";                      // Home with the launcher in front switches the TV's input
    static final String KEY_LAUNCHER_FEATURES = "launcher_features";   // keep the launcher's own service on
    static final String KEY_FEATURES_PAUSED = "launcher_features_paused"; // paused because the redirect is off

    private Prefs() {}

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** Not a setting: what the TV is showing over HDMI-CEC, and this box's address on the chain. */
    static SharedPreferences cec(Context c) {
        return c.getSharedPreferences(CEC_FILE, Context.MODE_PRIVATE);
    }

    static String target(Context c) { return get(c).getString(KEY_TARGET, null); }
    static boolean enabled(Context c) { return get(c).getBoolean(KEY_ENABLED, true); }
    /** Instant Home should run: the redirect is on, and the user hasn't switched Instant Home off. */
    static boolean instant(Context c) { return enabled(c) && get(c).getBoolean(KEY_INSTANT, true); }
    static boolean homeSound(Context c) { return enabled(c) && get(c).getBoolean(KEY_HOME_SOUND, false); }
    /** For TVs that never say when their input changes (see RedirectService.takeHome). Off by default. */
    static boolean homeTwice(Context c) { return instant(c) && get(c).getBoolean(KEY_TWICE, false); }
    static boolean launcherFeatures(Context c) {
        SharedPreferences p = get(c);
        return p.getBoolean(KEY_LAUNCHER_FEATURES, false) && !p.getBoolean(KEY_FEATURES_PAUSED, false);
    }
}
