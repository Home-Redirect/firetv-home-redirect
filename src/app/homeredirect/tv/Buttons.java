package app.homeredirect.tv;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The remote's four preset app buttons. While instant Home runs, the helper (native/homekeyd.c)
 * catches them like Home and asks the app ("KEY <code>"): each opens what the user chose for it here
 * (their launcher or an app), or does its normal thing.
 *
 * Every Fire TV remote seen so far sends the same four codes, but what's printed on the buttons
 * differs (Fire TV Stick 4K Max: Prime Video, Netflix, APPS, Amazon Music; Fire TV Cube remotes:
 * Prime Video, Netflix, YouTube, Disney+), so they're called buttons 1 to 4, numbered left to
 * right, top to bottom (ButtonsDiagram).
 */
final class Buttons {
    private Buttons() {}

    // Where they sit on the 4K Max remote (from a photo): Prime Video top left, Netflix top right,
    // APPS bottom left, Amazon Music bottom right.
    static final int TOP_LEFT = 0x2e9;                  // Prime Video on all the remotes seen
    static final int TOP_RIGHT = 0x2e8;                 // Netflix
    static final int APPS = 0x2ea;                      // bottom left: APPS on the 4K Max remote
    static final int BOTTOM_RIGHT = 0x2eb;
    // Live TV (the TV symbol, above them on the remote): Fire OS takes it before any app sees it
    // and opens its TV guide, so launchers' own remappers can't change it either.
    static final int LIVE_TV = 362;                     // KEY_PROGRAM

    /** The four app buttons, 1 to 4. */
    private static final int[] APP = { TOP_LEFT, TOP_RIGHT, APPS, BOTTOM_RIGHT };

    /** As on the remote, top to bottom: Live TV, then buttons 1 to 4. */
    static final int[] ALL = { LIVE_TV, TOP_LEFT, TOP_RIGHT, APPS, BOTTOM_RIGHT };

    /** number() for Live TV (ButtonsDiagram lights up its round button). */
    static final int LIVE = 5;

    /** A choice meaning the launcher (any other value is an app's package; none = its normal thing). */
    static final String LAUNCHER = "@launcher";

    /** A choice meaning the TV's screensaver, started at once (Android's "start now" screen). */
    static final String SCREENSAVER = "@screensaver";
    static final String SCREENSAVER_NAME = "Screensaver";

    /** A choice meaning Amazon's own home screen, left alone until Home is next pressed. */
    static final String AMAZON_HOME = "@amazonhome";
    static final String AMAZON_HOME_NAME = "Amazon's home";

    /** A choice meaning the Smart home card from Fire TV's quick menu (its app's own entry is a full page). */
    static final String SMART_HOME = "@smarthome";
    static final String SMART_HOME_NAME = "Smart home card";

    /** Is this one of the choices above, rather than an app's package? */
    static boolean special(String choice) {
        return choice != null && choice.startsWith("@");
    }

    private static final String OLD_APPS = "apps_button";   // a test build's single APPS setting

    /** 1 to 4 for the app buttons, LIVE for Live TV, or 0 if it isn't one of them. */
    static int number(int code) {
        if (code == LIVE_TV) return LIVE;
        for (int i = 0; i < APP.length; i++) if (APP[i] == code) return i + 1;
        return 0;
    }

    static String name(int code) {
        return code == LIVE_TV ? "Live TV" : "Button " + number(code);
    }

    /** What the button does by default, for the picker. */
    static String normalMeaning(int code) {
        return code == LIVE_TV ? "Amazon's Live TV guide" : "what's printed on the button";
    }

    /** What a button without a choice shows: it does what's printed on it (the default). */
    static final String NORMAL = "Default";

    private static String key(int code) { return "button_" + code; }

    /** The choice for a button: one of the special ones, an app's package, or null for its normal thing. */
    static String choice(Context c, int code) {
        SharedPreferences p = Prefs.get(c);
        if (code == APPS && p.contains(OLD_APPS)) {
            String old = p.getString(OLD_APPS, null);
            SharedPreferences.Editor e = p.edit().remove(OLD_APPS);
            if (old != null && !old.equals("amazon")) e.putString(key(APPS), old);
            e.apply();
            return "amazon".equals(old) ? null : old;
        }
        return p.getString(key(code), null);
    }

    static void choose(Context c, int code, String choice) {
        if (choice == null) Prefs.get(c).edit().remove(key(code)).apply();
        else Prefs.get(c).edit().putString(key(code), choice).apply();
    }

    static boolean known(int code) {
        return number(code) > 0;
    }
}
