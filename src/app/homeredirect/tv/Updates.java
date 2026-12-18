package app.homeredirect.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.ScrollView;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks GitHub for a newer release (at most every few hours, only if the user hasn't switched
 * it off) and installs it on request: the APK is downloaded straight into an install session
 * and the Fire TV's own install screen asks the user to confirm.
 */
final class Updates {
    private Updates() {}

    static final String REPO = "Home-Redirect/firetv-home-redirect";
    private static final String LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    static final String APK = "https://github.com/" + REPO + "/releases/latest/download/home-redirect.apk";

    static final String KEY_CHECK = "update_check";             // on/off, default on
    private static final String KEY_LATEST = "update_latest";   // newest version seen
    private static final String KEY_CHECKED = "update_checked_at";
    private static final String KEY_DISMISSED = "update_dismissed_at";
    private static final long CHECK_EVERY = 6 * 3600 * 1000L;
    private static final long REMIND_AFTER = 24 * 3600 * 1000L;

    private static final Pattern TAG = Pattern.compile("\"tag_name\"\\s*:\\s*\"v?([0-9][0-9.]*)\"");

    // "What's new": the latest release's notes (its GitHub "body", markdown tidied into plain text)
    // are kept with its version, shown in the update popup and once after updating to it.
    private static final String KEY_NOTES = "update_notes";
    private static final String KEY_NOTES_FOR = "update_notes_for";
    private static final String KEY_SEEN = "whats_new_seen";        // the version that last opened
    private static final Pattern BODY = Pattern.compile("\"body\"\\s*:\\s*\"");
    private static final String BULLET = (char) 0x2022 + " ";
    private static final String MORE = String.valueOf((char) 0x2026);

    static boolean enabled(Context c) { return Repair.setUp(c) && Prefs.get(c).getBoolean(KEY_CHECK, true); }

    static String current(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    /** The newer version available, or null if up to date (from the last check). */
    static String available(Context c) {
        String latest = Prefs.get(c).getString(KEY_LATEST, null);
        return latest != null && newer(latest, current(c)) ? latest : null;
    }

    static boolean dueForCheck(Context c) {
        return enabled(c) && System.currentTimeMillis() - Prefs.get(c).getLong(KEY_CHECKED, 0) > CHECK_EVERY;
    }

    /** Whether to pop up about an available update now (not dismissed in the last day). */
    static boolean shouldRemind(Context c) {
        return enabled(c) && available(c) != null
                && System.currentTimeMillis() - Prefs.get(c).getLong(KEY_DISMISSED, 0) > REMIND_AFTER;
    }

    static void dismissed(Context c) {
        Prefs.get(c).edit().putLong(KEY_DISMISSED, System.currentTimeMillis()).apply();
    }

    /** When GitHub last answered a check (0 if never). */
    static long lastChecked(Context c) { return Prefs.get(c).getLong(KEY_CHECKED, 0); }

    /** Asks GitHub for the latest release. Call off the main thread. True if it answered. */
    static boolean check(Context c) {
        HttpURLConnection http = null;
        try {
            http = (HttpURLConnection) new URL(LATEST).openConnection();
            http.setConnectTimeout(5000);
            http.setReadTimeout(5000);
            http.setRequestProperty("Accept", "application/vnd.github+json");
            http.setRequestProperty("User-Agent", "HomeRedirect/" + current(c));
            SharedPreferences.Editor e = Prefs.get(c).edit().putLong(KEY_CHECKED, System.currentTimeMillis());
            boolean ok = false;
            if (http.getResponseCode() == 200) {
                StringBuilder b = new StringBuilder();
                BufferedReader r = new BufferedReader(new InputStreamReader(http.getInputStream(), "UTF-8"));
                try {
                    String line;
                    while ((line = r.readLine()) != null && b.length() < 200000) b.append(line);
                } finally {
                    r.close();
                }
                Matcher m = TAG.matcher(b);
                if (m.find()) {
                    e.putString(KEY_LATEST, m.group(1));
                    String notes = tidy(jsonBody(b));
                    if (notes != null) e.putString(KEY_NOTES, notes).putString(KEY_NOTES_FOR, m.group(1));
                    else e.remove(KEY_NOTES).remove(KEY_NOTES_FOR);
                    ok = true;
                }
            } else {
                Log.i(RedirectService.TAG, "update check: HTTP " + http.getResponseCode());
            }
            e.apply();
            return ok;
        } catch (Exception ex) {
            Log.i(RedirectService.TAG, "update check failed: " + ex.getMessage());
            return false;
        } finally {
            if (http != null) http.disconnect();
        }
    }

    /** True if version a is newer than b (numeric, dot-separated). */
    static boolean newer(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length && !x[i].isEmpty() ? Integer.parseInt(x[i]) : 0;
            int q = i < y.length && !y[i].isEmpty() ? Integer.parseInt(y[i]) : 0;
            if (p != q) return p > q;
        }
        return false;
    }

    /**
     * The update popup, from the settings screen. Showing it counts as a reminder, so the
     * corner notice won't appear again for a day.
     */
    static void prompt(final Activity a, final Runnable done) {
        final String latest = available(a);
        if (latest == null) { if (done != null) done.run(); return; }
        dismissed(a);
        final String notes = longTest(notes(a, latest));
        // Only the notes' first line (their summary) fits here; What's new shows them all.
        AlertDialog.Builder b = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Home Redirect update")
                .setMessage("Version " + latest + " is available (you have " + current(a) + ").\n\n"
                        + (notes != null ? summary(notes) + "\n\n" : "")
                        + "Select Update, then Install. Your settings and permissions are kept.")
                .setPositiveButton("Update", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { install(a); }
                })
                .setNegativeButton("Later", null);
        if (notes != null) b.setNeutralButton("What's new", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) { showNotes(a, latest, notes, true); }
        });
        AlertDialog d = b.create();
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface x) { if (done != null) done.run(); }
        });
        d.show();
        Button up = d.getButton(AlertDialog.BUTTON_POSITIVE);
        if (up != null) up.requestFocus();
    }

    /** All the notes, scrollable with the remote; with Update and Later when it's an update. */
    private static void showNotes(final Activity a, String version, String notes, boolean update) {
        AlertDialog.Builder b = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("What's new in Home Redirect " + version)
                .setMessage(notes);
        if (update) {
            b.setPositiveButton("Update", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) { install(a); }
            }).setNegativeButton("Later", null);
        } else {
            b.setPositiveButton("OK", null);
        }
        AlertDialog d = b.create();
        d.show();
        scrollable(d, false);
    }

    /** The notes' first paragraph, kept short. */
    static String summary(String notes) {
        int end = notes.indexOf("\n\n");
        return shorten(end > 0 ? notes.substring(0, end) : notes, 200);
    }

    /** Test: setprop debug.homeredirect.whatsnew 2 makes the notes three times as long. */
    private static String longTest(String notes) {
        return notes != null && "2".equals(prop("debug.homeredirect.whatsnew"))
                ? notes + "\n\n" + notes + "\n\n" + notes : notes;
    }

    /**
     * Once after updating: the new version's notes, if the update check fetched them before the
     * update. Not after a new install. True if it showed them.
     * Test: "adb shell setprop debug.homeredirect.whatsnew 1" shows the stored notes at every opening.
     */
    static boolean whatsNew(Activity a) {
        if (!Repair.setUp(a)) return false;
        String cur = current(a);
        SharedPreferences p = Prefs.get(a);
        String seen = p.getString(KEY_SEEN, null);
        boolean test = !prop("debug.homeredirect.whatsnew").isEmpty() && !"0".equals(prop("debug.homeredirect.whatsnew"));
        if (cur.equals(seen) && !test) return false;
        p.edit().putString(KEY_SEEN, cur).apply();
        if (seen == null && !test) return false;        // a new install (or from a version before this)
        String notes = longTest(test ? p.getString(KEY_NOTES, null) : notes(a, cur));
        if (notes == null) return false;
        showNotes(a, cur, notes, false);
        Log.i(RedirectService.TAG, "showed what's new in " + cur);
        return true;
    }

    /** The stored notes, if they're for that version. */
    static String notes(Context c, String version) {
        SharedPreferences p = Prefs.get(c);
        return version != null && version.equals(p.getString(KEY_NOTES_FOR, null)) ? p.getString(KEY_NOTES, null) : null;
    }

    /** At most max characters, cut at the end of a line where possible. */
    static String shorten(String s, int max) {
        if (s.length() <= max) return s;
        int cut = s.lastIndexOf('\n', max);
        if (cut < max / 2) cut = s.lastIndexOf(". ", max) + 1;      // after a whole sentence
        if (cut < max / 2) cut = s.lastIndexOf(' ', max);           // or at least a whole word
        if (cut < max / 2) cut = max;
        return s.substring(0, cut).trim() + "\n" + MORE;
    }

    /**
     * A long message can't be scrolled with the remote, as nothing in it takes focus: let its
     * scroll view take focus (Up/Down scroll it; past the end, focus moves on to the buttons).
     * Left-aligned, for the bullet points. buttonFirst: start on the main button.
     */
    private static void scrollable(final AlertDialog d, final boolean buttonFirst) {
        TvSetup.leftAlign(d);
        View m = d.findViewById(android.R.id.message);
        ViewParent v = m == null ? null : m.getParent();
        while (v != null && !(v instanceof ScrollView)) v = v.getParent();
        if (v == null) return;
        final ScrollView sv = (ScrollView) v;
        sv.setFocusable(true);
        sv.post(new Runnable() { @Override public void run() {
            Button b = d.getButton(AlertDialog.BUTTON_POSITIVE);
            if (!buttonFirst && sv.canScrollVertically(1)) {
                sv.requestFocus();
                sv.scrollTo(0, 0);                      // taking focus can scroll it: start at the top
            }
            else if (b != null) b.requestFocus();
        }});
    }

    /** The "body" string of GitHub's release JSON, unescaped, or null. */
    static String jsonBody(CharSequence s) {
        Matcher m = BODY.matcher(s);
        if (!m.find()) return null;
        StringBuilder out = new StringBuilder();
        for (int i = m.end(); i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"') return out.toString();
            if (ch != '\\') { out.append(ch); continue; }
            if (++i >= s.length()) break;
            char esc = s.charAt(i);
            if (esc == 'n') out.append('\n');
            else if (esc == 't') out.append(' ');
            else if (esc == 'r' || esc == 'b' || esc == 'f') { /* dropped */ }
            else if (esc == 'u') {
                if (i + 4 >= s.length()) return null;
                try {
                    out.append((char) Integer.parseInt(s.subSequence(i + 1, i + 5).toString(), 16));
                } catch (NumberFormatException e) {
                    return null;
                }
                i += 4;
            } else out.append(esc);                     // quote, backslash, slash
        }
        return null;                                    // cut off: better nothing than half
    }

    /** Release notes' markdown as plain text: no headings marks, bold, code or link addresses. */
    static String tidy(String md) {
        if (md == null) return null;
        StringBuilder out = new StringBuilder();
        for (String line : md.split("\n")) {
            String t = line.replaceAll("<!--.*?-->|<[^>]+>", "")
                    .replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "")
                    .replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
                    .replace("**", "").replace("__", "").replace("`", "")
                    .trim();
            if (t.matches("[-*_]{3,}")) t = "";
            else if (t.startsWith("#")) t = t.replaceFirst("^#+\\s*", "");
            else if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("+ ")) t = BULLET + t.substring(2).trim();
            out.append(t).append('\n');
        }
        String s = out.toString().replaceAll("\n{3,}", "\n\n").trim();
        if (s.isEmpty()) return null;
        return s.length() > 4000 ? shorten(s, 4000) : s;
    }

    /** A debug system property for tests, set with adb shell setprop. Gone at restart. */
    static boolean testProp(String name) { return "1".equals(prop(name)); }

    private static String prop(String name) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return String.valueOf(sp.getMethod("get", String.class).invoke(null, name));
        } catch (Exception e) {
            return "";
        }
    }

    /** Whether Home Redirect may install apps (always true before Android 8 / Fire OS 6). */
    static boolean canInstall(Context c) {
        return Build.VERSION.SDK_INT < 26 || c.getPackageManager().canRequestPackageInstalls();
    }

    static boolean fireTv() { return "Amazon".equalsIgnoreCase(Build.MANUFACTURER); }

    /** Where to allow it by hand on a Fire TV. */
    static final String FIRE_PATH = "Settings > My Fire TV > Developer options > Install unknown apps "
            + "> Home Redirect > On";

    /**
     * The "install unknown apps" page. Fire OS opens its list of apps (and only does so
     * reliably as a fresh Settings screen); other devices open Home Redirect's own switch.
     */
    static Intent allowIntent(Context c) {
        if (Build.VERSION.SDK_INT < 26) return null;
        Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        return i.resolveActivity(c.getPackageManager()) != null ? i : null;
    }

    /** Open that page with Home Redirect highlighted, ready to switch on. False if it can't. */
    static boolean openAllow(Context c) {
        Intent i = allowIntent(c);
        if (i == null) return false;
        android.content.pm.ResolveInfo ri = c.getPackageManager().resolveActivity(i, 0);
        try {
            c.startActivity(i);
        } catch (Exception e) {
            return false;
        }
        if (ri != null && ri.activityInfo != null) {
            RedirectService.highlightInSettings(c.getString(R.string.app_name), ri.activityInfo.packageName);
        }
        return true;
    }

    /** Download the latest release and open the system install screen for it. */
    static void install(final Context c) {
        final Context app = c.getApplicationContext();
        if (!canInstall(app)) {
            if (openAllow(app)) {
                toast(app, fireTv() ? "Open Install unknown apps, switch on Home Redirect, then try again."
                        : "Switch on Home Redirect to let it install updates, then try again.");
            } else {
                toast(app, "First allow Home Redirect to install updates: " + FIRE_PATH);
            }
            return;
        }
        toast(app, "Downloading the update\u2026");
        new Thread(new Runnable() { @Override public void run() {
            String error = download(app);
            if (error != null) {
                Log.w(RedirectService.TAG, "update failed: " + error);
                toast(app, "Couldn't download the update. Check the internet connection and try again.");
            }
        }}, "HomeRedirectInstall").start();
    }

    /** Streams the APK into an install session and commits it. Returns an error, or null. */
    private static String download(Context c) {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        HttpURLConnection http = null;
        InputStream in = null;
        OutputStream out = null;
        PackageInstaller.Session session = null;
        int id = -1;
        try {
            http = (HttpURLConnection) new URL(APK).openConnection();
            http.setConnectTimeout(10000);
            http.setReadTimeout(20000);
            http.setRequestProperty("User-Agent", "HomeRedirect/" + current(c));
            if (http.getResponseCode() != 200) return "HTTP " + http.getResponseCode();
            PackageInstaller.SessionParams sp =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sp.setAppPackageName(c.getPackageName());
            id = pi.createSession(sp);
            session = pi.openSession(id);
            in = http.getInputStream();
            out = session.openWrite("home-redirect.apk", 0, -1);
            byte[] buf = new byte[16384];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
                if (total > 20L * 1024 * 1024) throw new IllegalStateException("too large");
            }
            session.fsync(out);
            out.close();
            out = null;
            PendingIntent done = PendingIntent.getBroadcast(c, id,
                    new Intent(c, UpdateResult.class), PendingIntent.FLAG_UPDATE_CURRENT);
            session.commit(done.getIntentSender());
            id = -1;                                // committed: no longer ours to abandon
            return null;
        } catch (Exception e) {
            return String.valueOf(e);
        } finally {
            // Close everything, even after a failed download, so nothing is left open.
            if (out != null) try { out.close(); } catch (Exception ignored) { }
            if (in != null) try { in.close(); } catch (Exception ignored) { }
            if (session != null) try { session.close(); } catch (Exception ignored) { }
            if (id != -1) try { pi.abandonSession(id); } catch (Exception ignored) { }
            if (http != null) http.disconnect();
        }
    }

    static void toast(final Context c, final String msg) {
        new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() {
            Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
        }});
    }
}
