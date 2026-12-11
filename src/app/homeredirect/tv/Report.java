package app.homeredirect.tv;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Report a problem: one screen with what's needed to look into a problem, to photograph with a
 * phone, for people without a computer. Nothing is sent anywhere. It leaves out the TV's address
 * and the names of other apps.
 */
final class Report {
    private static final int TEXT = Color.rgb(235, 235, 240), DIM = Color.rgb(160, 160, 170);
    private static final int EVENTS = 10, PRESSES = 4;      // lines shown of each kind

    /** "12-11 13:22:09.832 I/HomeRedirect( 7524): message" */
    private static final Pattern LINE = Pattern.compile("^\\S+ (\\d\\d:\\d\\d:\\d\\d)\\S* [A-Z]/\\w+ *\\( *\\d+\\): (.*)$");
    /** Everyday Home presses: only the last few, so they don't push out what went wrong. */
    private static final Pattern PRESS = Pattern.compile("^(helper: (Home|App button|Live TV)|opening |launcher in front"
            + "|redirect: |screen |Home woke|visit to |built-in home )");
    private static final Pattern PACKAGE = Pattern.compile("\\b[a-z]\\w*(\\.\\w+){2,}");

    private Report() {}

    static void show(final Activity a) {
        final Dialog d = new Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        LinearLayout page = new LinearLayout(a);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(a, 48), dp(a, 27), dp(a, 48), dp(a, 27));

        LinearLayout top = new LinearLayout(a);
        LinearLayout left = new LinearLayout(a);
        left.setOrientation(LinearLayout.VERTICAL);
        text(left, "Report a problem", 22, TEXT, Typeface.DEFAULT_BOLD);
        text(left, "Take a photo of this screen with your phone and send it with a few words about what happens. "
                + "Nothing is sent by itself. Press Back to close.", 13, DIM, Typeface.DEFAULT).setPadding(0, dp(a, 4), dp(a, 24), dp(a, 8));
        final LinearLayout details = new LinearLayout(a);
        details.setOrientation(LinearLayout.VERTICAL);
        left.addView(details);
        top.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout right = new LinearLayout(a);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.CENTER_HORIZONTAL);
        right.addView(QrCode.issues(a), new LinearLayout.LayoutParams(dp(a, 144), dp(a, 144)));
        TextView where = text(right, "Scan to report it on GitHub, or post your photo on Reddit", 12, DIM, Typeface.DEFAULT);
        where.setGravity(Gravity.CENTER);
        where.setPadding(0, dp(a, 6), 0, 0);
        top.addView(right, new LinearLayout.LayoutParams(dp(a, 180), ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(top);

        text(page, "Latest messages", 13, DIM, Typeface.DEFAULT_BOLD).setPadding(0, dp(a, 8), 0, dp(a, 2));
        final ScrollView scroll = new ScrollView(a);        // Up and Down, if they don't all fit
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(true);
        final TextView log = text(scroll, "Reading\u2026", 11, TEXT, Typeface.MONOSPACE);
        page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        d.setContentView(page);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        d.show();
        scroll.requestFocus();

        final Context c = a.getApplicationContext();
        Thread t = new Thread(new Runnable() { @Override public void run() {
            final Map<String, String> facts = facts(c);
            final String lines = log(c);
            a.runOnUiThread(new Runnable() { @Override public void run() {
                if (!d.isShowing()) return;
                for (Map.Entry<String, String> f : facts.entrySet()) fact(details, f.getKey(), f.getValue());
                log.setText(lines);
                scroll.post(new Runnable() { @Override public void run() { scroll.fullScroll(ScrollView.FOCUS_DOWN); } });
            }});
        }}, "HomeRedirectReport");
        t.setDaemon(true);
        t.start();
    }

    private static Map<String, String> facts(Context c) {
        Map<String, String> f = new LinkedHashMap<String, String>();
        String fire = first("getprop", "ro.build.version.name");
        if (fire.isEmpty()) fire = Build.DISPLAY;
        f.put("Home Redirect", Updates.current(c));
        f.put("Fire TV", Build.MODEL + ", " + fire + ", Android " + Build.VERSION.RELEASE);

        String target = Prefs.target(c);
        String launcher = "none chosen";
        if (target != null) {
            launcher = target;
            try {
                launcher = Launchers.label(c, target) + " " + c.getPackageManager().getPackageInfo(target, 0).versionName;
            } catch (Exception e) {
                launcher += " (not installed)";
            }
        }
        f.put("Launcher", launcher);

        List<String> missing = new ArrayList<String>();
        if (!Repair.allowed(c)) missing.add("settings");
        if (c.checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) missing.add("log");
        if (!Settings.canDrawOverlays(c)) missing.add("cover");
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        if (pm == null || !pm.isIgnoringBatteryOptimizations(c.getPackageName())) missing.add("background");
        f.put("Setup", missing.isEmpty() ? "complete" : "not allowed: " + Repair.join(missing).replace(":", ", "));

        f.put("Redirect", (Prefs.enabled(c) ? "on" : "off") + ", service "
                + (Repair.serviceOn(c) ? "switched on" : "switched off")
                + (RedirectService.isRunning() ? " and running" : ", not running"));
        f.put("Instant Home", (Prefs.instant(c) ? "on, " : "off, ") + FastHome.describe(c));
        f.put("Connection", "ADB debugging " + (TvSetup.adbOn(c) ? "on" : "off") + ", VPN "
                + (TvSetup.alwaysOnVpn(c) != null ? "always-on" : TvSetup.otherVpn(c) ? "connected" : "none"));
        return f;
    }

    /** Our own lines from the system log: the last few of what happened, and fewer of plain Home presses. */
    private static String log(Context c) {
        // Kept by position, so the two kinds go back together in the order they happened.
        TreeMap<Integer, String> events = new TreeMap<Integer, String>(), presses = new TreeMap<Integer, String>();
        Process p = null;
        try {
            p = new ProcessBuilder("logcat", "-d", "-v", "time", "-s", RedirectService.TAG).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line, last = "";
            for (int n = 0; (line = r.readLine()) != null; n++) {
                Matcher m = LINE.matcher(line);
                if (!m.matches()) continue;
                String what = m.group(2);
                if (what.isEmpty() || what.startsWith("\tat ") || what.equals(last)) continue;   // a trace, or a repeat
                last = what;
                boolean press = PRESS.matcher(what).find();
                TreeMap<Integer, String> list = press ? presses : events;
                list.put(n, m.group(1) + " " + what);
                if (list.size() > (press ? PRESSES : EVENTS)) list.pollFirstEntry();
            }
        } catch (Exception e) {
            return "Couldn't read the log: " + e;
        } finally {
            if (p != null) p.destroy();
        }
        events.putAll(presses);
        if (events.isEmpty()) return "None";
        StringBuilder b = new StringBuilder();
        for (String s : events.values()) b.append(b.length() > 0 ? "\n" : "").append(withoutApps(c, s));
        return b.toString();
    }

    /** Leaves out which other apps are installed or used: only Amazon's, the launcher and our own are named. */
    private static String withoutApps(Context c, String s) {
        String target = Prefs.target(c);
        Matcher m = PACKAGE.matcher(s);
        StringBuffer b = new StringBuffer();
        while (m.find()) {
            String p = m.group();
            boolean keep = p.startsWith("com.amazon.") || p.startsWith("android.") || p.startsWith("com.android.")
                    || p.startsWith("java.") || p.startsWith(c.getPackageName()) || target != null && p.startsWith(target);
            m.appendReplacement(b, Matcher.quoteReplacement(keep ? p : "(app)"));
        }
        return m.appendTail(b).toString();
    }

    /** The first line a command prints, or "". */
    private static String first(String... command) {
        Process p = null;
        try {
            p = new ProcessBuilder(command).redirectErrorStream(true).start();
            String line = new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
            return line == null ? "" : line.trim();
        } catch (Exception e) {
            return "";
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static void fact(LinearLayout to, String name, String value) {
        LinearLayout r = new LinearLayout(to.getContext());
        r.setPadding(0, dp(to.getContext(), 1), dp(to.getContext(), 24), dp(to.getContext(), 1));
        text(r, name, 14, DIM, Typeface.DEFAULT).setLayoutParams(
                new LinearLayout.LayoutParams(dp(to.getContext(), 112), ViewGroup.LayoutParams.WRAP_CONTENT));
        text(r, value, 14, TEXT, Typeface.DEFAULT).setLayoutParams(
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        to.addView(r);
    }

    private static TextView text(ViewGroup parent, String s, int sp, int colour, Typeface tf) {
        TextView t = new TextView(parent.getContext());
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(colour);
        t.setTypeface(tf);
        parent.addView(t);
        return t;
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
