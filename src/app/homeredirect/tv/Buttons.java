package app.homeredirect.tv;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The remote's app buttons (APPS, Prime Video, Netflix, Amazon Music). While instant Home runs, the
 * helper (native/homekeyd.c) catches them like Home and asks the app ("KEY <code>"): each opens what
 * the user chose for it here (their launcher or an app), or does its normal thing.
 */
final class Buttons {
    private Buttons() {}

    static final int APPS = 0x2ea;
    static final int PRIME = 0x2e9;
    static final int NETFLIX = 0x2e8;
    static final int MUSIC = 0x2eb;

    /** In the order they're listed in the settings. */
    static final int[] ALL = { APPS, PRIME, NETFLIX, MUSIC };

    /** A choice meaning the launcher (any other value is an app's package; none = its normal thing). */
    static final String LAUNCHER = "@launcher";

    private static final String OLD_APPS = "apps_button";   // a test build's single APPS setting

    static String name(int code) {
        return code == APPS ? "APPS" : code == PRIME ? "Prime Video" : code == NETFLIX ? "Netflix"
                : code == MUSIC ? "Amazon Music" : "Button " + code;
    }

    /** What the button does without a choice. */
    static String normal(int code) {
        return code == APPS ? "Amazon apps list" : name(code);
    }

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
        for (int k : ALL) if (k == code) return true;
        return false;
    }
}
