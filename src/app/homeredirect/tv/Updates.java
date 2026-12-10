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
        String latest = available(a);
        if (latest == null) { if (done != null) done.run(); return; }
        dismissed(a);
        AlertDialog d = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Home Redirect update")
                .setMessage("Version " + latest + " is available (you have " + current(a) + ").\n\n"
                        + "Select Update, then Install. Your settings and permissions are kept.")
                .setPositiveButton("Update", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { install(a); }
                })
                .setNegativeButton("Later", null)
                .create();
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface x) { if (done != null) done.run(); }
        });
        d.show();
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
