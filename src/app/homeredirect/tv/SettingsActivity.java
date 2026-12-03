package app.homeredirect.tv;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * TV settings and setup screen, built in code (no layout files or libraries).
 * Left column: choices. Right column: setup checklist with fixes for anything missing.
 * Every change is saved immediately.
 */
public class SettingsActivity extends Activity {

    private static final int BG = Color.rgb(18, 20, 28);
    private static final int ACCENT = Color.rgb(140, 170, 255);
    private static final int OK = Color.rgb(120, 220, 140);
    private static final int BAD = Color.rgb(255, 140, 120);

    private LinearLayout left, right, col;  // col = the column currently being filled
    private String focusKey;                // keeps the highlight in place after a change

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout outer = new LinearLayout(this);
        outer.setPadding(dp(48), dp(27), dp(48), dp(27));   // TV-safe margins
        outer.setBackgroundColor(BG);
        left = column(outer);
        outer.addView(new View(this), new LinearLayout.LayoutParams(dp(40), 1));
        right = column(outer);
        setContentView(outer);
    }

    @Override
    protected void onResume() {
        super.onResume();
        build();
    }

    private void build() {
        left.removeAllViews();
        right.removeAllViews();
        final String target = Prefs.target(this);
        final String pkg = getPackageName();

        // ---- left: choices
        col = left;
        text(getString(R.string.app_name), 26, Color.WHITE).setTypeface(Typeface.DEFAULT_BOLD);
        text("Sends the Home button to the launcher you choose.", 15, Color.LTGRAY);

        heading("Launcher");
        boolean any = false;
        for (ComponentName cn : Launchers.choices(this)) {
            any = true;
            final String p = cn.getPackageName();
            button((p.equals(target) ? "✓  " : "     ") + Launchers.label(this, p), "launcher:" + p,
                    new Runnable() { public void run() { Prefs.get(SettingsActivity.this).edit()
                            .putString(Prefs.KEY_TARGET, p).apply(); } });
        }
        if (!any) text("No other launchers are installed. Install one (for example Monet, "
                + "Projectivy or FLauncher), then come back here.", 15, Color.LTGRAY);

        heading("Options");
        toggle("Redirect Home button", Prefs.KEY_ENABLED, Prefs.enabled(this));
        toggle("Loading spinner while switching", Prefs.KEY_SPINNER, Prefs.spinner(this));

        col.addView(new View(this), new LinearLayout.LayoutParams(1, dp(16)));
        button("Done", "done", new Runnable() { public void run() {
            Toast.makeText(SettingsActivity.this, "Saved", Toast.LENGTH_SHORT).show();
            finish();
        }});

        // ---- right: setup checklist
        col = right;
        heading("Setup");
        String svc = pkg + "/" + RedirectService.class.getName();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        check(target != null, "Launcher chosen", null, null);
        check(accessibilityOn(svc), "Redirect service switched on",
                "adb shell settings put secure enabled_accessibility_services " + svc
                        + "\nadb shell settings put secure accessibility_enabled 1", null);
        check(Settings.canDrawOverlays(this), "Allowed to open your launcher in the background",
                "adb shell appops set " + pkg + " SYSTEM_ALERT_WINDOW allow",
                new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + pkg)));
        check(checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED,
                "Fast Home detection (recommended)",
                "adb shell pm grant " + pkg + " android.permission.READ_LOGS\nadb shell am force-stop " + pkg,
                null);
        check(pm != null && pm.isIgnoringBatteryOptimizations(pkg),
                "Kept running (Fire OS won't close it to save power)",
                "adb shell dumpsys deviceidle whitelist +" + pkg,
                new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + pkg)));
    }

    private boolean accessibilityOn(String svc) {
        String on = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return on != null && (on.contains(svc) || on.contains(getPackageName() + "/.RedirectService"));
    }

    // ------------------------------------------------------------------ building blocks

    private void toggle(String label, final String key, final boolean on) {
        button(label + ": " + (on ? "On" : "Off"), key, new Runnable() { public void run() {
            Prefs.get(SettingsActivity.this).edit().putBoolean(key, !on).apply();
        }});
    }

    /**
     * One checklist line. If it's not done: a Fix button when Fire OS has a screen for it,
     * and the ADB command (Fire OS often leaves those screens out).
     */
    private void check(boolean ok, String label, String adb, final Intent fix) {
        if (ok) {
            text("✓  " + label, 16, OK);
            return;
        }
        if (fix != null && fix.resolveActivity(getPackageManager()) != null) {
            button("✗  " + label + "  →  Fix", "fix:" + label, new Runnable() { public void run() {
                try {
                    startActivity(fix);
                } catch (Exception e) {
                    Toast.makeText(SettingsActivity.this, "Fire OS doesn't allow this here. "
                            + "Use the ADB command below.", Toast.LENGTH_LONG).show();
                }
            }});
        } else {
            text("✗  " + label, 16, BAD);
        }
        if (adb != null) {
            TextView t = text(adb, 12, Color.LTGRAY);
            t.setTypeface(Typeface.MONOSPACE);
            t.setPadding(dp(28), 0, 0, dp(8));
        }
    }

    /** A focusable bar. Its action runs, then the screen redraws with the highlight kept. */
    private void button(String label, final String key, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(18), dp(10), dp(18), dp(10));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        // Highlighted: bright bar, dark text, blue outline. Otherwise: dim bar, light text.
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, pill(Color.WHITE, true));
        bg.addState(new int[]{android.R.attr.state_pressed}, pill(Color.WHITE, true));
        bg.addState(new int[]{}, pill(Color.rgb(36, 40, 54), false));
        b.setBackground(bg);
        b.setTextColor(new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{Color.rgb(16, 18, 26), Color.rgb(225, 228, 238)}));
        b.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            focusKey = key;
            action.run();
            if (!isFinishing()) build();
        }});
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        col.addView(b, lp);
        // Start on the first launcher; afterwards stay on whatever was last pressed.
        if (focusKey == null && col == left && key.startsWith("launcher:")) focusKey = key;
        if (key.equals(focusKey)) b.requestFocus();
    }

    private GradientDrawable pill(int color, boolean outline) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(12));
        if (outline) d.setStroke(dp(3), ACCENT);
        return d;
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setPadding(0, dp(4), 0, dp(4));
        col.addView(t);
        return t;
    }

    private void heading(String s) {
        TextView t = text(s, 18, ACCENT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(18), 0, dp(6));
    }

    private LinearLayout column(LinearLayout parent) {
        ScrollView sv = new ScrollView(this);
        sv.setClipToPadding(false);
        sv.setPadding(dp(6), dp(6), dp(6), dp(6));   // room for the highlight outline
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        sv.addView(c);
        parent.addView(sv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        return c;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
