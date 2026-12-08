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

    // Where they sit on the 4K Max remote (Arron's photo): Prime Video top left, Netflix top right,
    // APPS bottom left, Amazon Music bottom right.
    static final int TOP_LEFT = 0x2e9;                  // Prime Video on all the remotes seen
    static final int TOP_RIGHT = 0x2e8;                 // Netflix
    static final int APPS = 0x2ea;                      // bottom left: APPS on the 4K Max remote
    static final int BOTTOM_RIGHT = 0x2eb;

    /** In order, 1 to 4. */
    static final int[] ALL = { TOP_LEFT, TOP_RIGHT, APPS, BOTTOM_RIGHT };

    /** A choice meaning the launcher (any other value is an app's package; none = its normal thing). */
    static final String LAUNCHER = "@launcher";

    private static final String OLD_APPS = "apps_button";   // a test build's single APPS setting

    /** 1 to 4, or 0 if it isn't one of them. */
    static int number(int code) {
        for (int i = 0; i < ALL.length; i++) if (ALL[i] == code) return i + 1;
        return 0;
    }

    static String name(int code) {
        return "Button " + number(code);
    }

    /** What a button without a choice shows: it does what's printed on it (the default). */
    static final String NORMAL = "Default";

    private static String key(int code) { return "button_" + code; }

    /** The choice for a button: LAUNCHER, an app's package, or null for its normal thing. */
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
