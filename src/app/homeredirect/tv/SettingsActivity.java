package app.homeredirect.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * Settings screen laid out like Apple TV's Settings app: app icon and name on the left,
 * one list of rows on the right, all on a single screen. Selecting a row changes it (or
 * explains how to finish a setup step). Every change is saved immediately.
 */
public class SettingsActivity extends Activity {

    private static final int BG_TOP = Color.rgb(44, 44, 50);
    private static final int BG_BOTTOM = Color.rgb(18, 18, 22);
    private static final int TEXT = Color.WHITE;
    private static final int DIM = Color.argb(150, 255, 255, 255);
    private static final int FOCUS_TEXT = Color.rgb(20, 20, 24);
    private static final int FOCUS_DIM = Color.rgb(110, 110, 118);
    private static final int NEEDS = Color.rgb(255, 120, 100);
    private static final int WORKING = Color.rgb(110, 210, 140);

    private static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private LinearLayout list;
    private String focusKey;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout screen = new LinearLayout(this);
        screen.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOTTOM}));
        screen.setPadding(dp(64), dp(30), dp(64), dp(24));   // TV-safe margins

        // Left: icon and name, centred.
        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setGravity(Gravity.CENTER);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.icon);
        icon.setClipToOutline(true);
        icon.setBackground(round(Color.BLACK, 26));
        icon.setElevation(dp(10));
        side.addView(icon, new LinearLayout.LayoutParams(dp(150), dp(150)));
        TextView name = text(side, getString(R.string.app_name), 24, TEXT, MEDIUM);
        name.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(22);
        name.setLayoutParams(nlp);
        screen.addView(side, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.9f));

        // Right: the list.
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setGravity(Gravity.CENTER_VERTICAL);
        list.setPadding(dp(40), 0, 0, 0);
        screen.addView(list, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.1f));
        setContentView(screen);
    }

    @Override
    protected void onResume() {
        super.onResume();
        build();
    }

    private void build() {
        list.removeAllViews();
        final String target = Prefs.target(this);
        final String pkg = getPackageName();
        final String svc = pkg + "/" + RedirectService.class.getName();
        final boolean on = Prefs.enabled(this);
        final boolean spin = Prefs.spinner(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);

        boolean a11y = accessibilityOn(svc);
        boolean bg = Settings.canDrawOverlays(this);
        boolean logs = checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED;
        boolean kept = pm != null && pm.isIgnoringBatteryOptimizations(pkg);
        String launcher = target == null ? null : Launchers.label(this, target).toString();

        row("launcher", "Launcher", launcher == null ? "Choose" : launcher, launcher == null,
                new Runnable() { public void run() { chooseLauncher(target); } });
        row("enabled", "Redirect Home button", on ? "On" : "Off", false, new Runnable() { public void run() {
            Prefs.get(SettingsActivity.this).edit().putBoolean(Prefs.KEY_ENABLED, !on).apply();
            build();
        }});
        row("spinner", "Loading spinner", spin ? "On" : "Off", false, new Runnable() { public void run() {
            Prefs.get(SettingsActivity.this).edit().putBoolean(Prefs.KEY_SPINNER, !spin).apply();
            build();
        }});

        header("Setup");
        setup("Redirect service", a11y,
                "adb shell settings put secure enabled_accessibility_services " + svc
                        + "\nadb shell settings put secure accessibility_enabled 1", null);
        setup("Open in background", bg, "adb shell appops set " + pkg + " SYSTEM_ALERT_WINDOW allow",
                new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + pkg)));
        setup("Fast Home detection", logs,
                "adb shell pm grant " + pkg + " android.permission.READ_LOGS\nadb shell am force-stop " + pkg, null);
        setup("Keep running", kept, "adb shell dumpsys deviceidle whitelist +" + pkg,
                new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + pkg)));

        list.addView(new View(this), new LinearLayout.LayoutParams(1, dp(14)));
        row("done", "Done", "", false, new Runnable() { public void run() {
            Toast.makeText(SettingsActivity.this, "Settings saved", Toast.LENGTH_SHORT).show();
            finish();
        }});
    }

    private boolean accessibilityOn(String svc) {
        String on = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return on != null && (on.contains(svc) || on.contains(getPackageName() + "/.RedirectService"));
    }

    // ================================================================== actions

    private void chooseLauncher(String current) {
        final List<ComponentName> choices = Launchers.choices(this);
        if (choices.isEmpty()) {
            alert("No launchers installed",
                    "Install a launcher such as Monet, Projectivy or FLauncher, then come back here.", null);
            return;
        }
        String[] names = new String[choices.size()];
        int checked = -1;
        for (int i = 0; i < names.length; i++) {
            String p = choices.get(i).getPackageName();
            names[i] = Launchers.label(this, p).toString();
            if (p.equals(current)) checked = i;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Launcher")
                .setSingleChoiceItems(names, checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        Prefs.get(SettingsActivity.this).edit()
                                .putString(Prefs.KEY_TARGET, choices.get(which).getPackageName()).apply();
                        d.dismiss();
                        build();
                    }
                })
                .show();
    }

    private void alert(String title, String message, final Intent fix) {
        AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title).setMessage(message).setNegativeButton("Close", null);
        if (fix != null) b.setPositiveButton("Fix", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) {
                try {
                    startActivity(fix);
                } catch (Exception e) {
                    Toast.makeText(SettingsActivity.this,
                            "Fire TV doesn't allow this here. Use the command instead.", Toast.LENGTH_LONG).show();
                }
            }
        });
        b.show();
    }

    // ================================================================== rows

    private void header(String s) {
        TextView t = text(list, s, 14, DIM, MEDIUM);
        t.setPadding(dp(18), dp(18), 0, dp(6));
    }

    /**
     * A setup step. Done: a plain, unselectable line with a green tick, so it reads as a
     * confirmation rather than a setting. Not done: a selectable row that explains the fix.
     */
    private void setup(final String label, boolean ok, final String adb, final Intent fix) {
        if (ok) {
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(18), 0, dp(18), 0);
            TextView l = text(r, label, 16, DIM, REGULAR);
            l.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            text(r, "\u2713", 18, WORKING, MEDIUM);
            list.addView(r, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)));
            return;
        }
        row("setup:" + label, label, "Set up", true, new Runnable() { public void run() {
            boolean canFix = fix != null && fix.resolveActivity(getPackageManager()) != null;
            alert(label, (canFix ? "Select Fix, or run this from a computer:\n\n"
                    : "Run this from a computer:\n\n") + adb, canFix ? fix : null);
        }});
    }

    /**
     * One Apple TV-style row: label on the left, value on the right. Highlighted, it becomes a
     * white rounded bar with dark text and a soft shadow, without changing size.
     */
    private void row(final String key, String label, String value, boolean attention, final Runnable action) {
        LinearLayout r = new LinearLayout(this);
        r.setBaselineAligned(false);   // centre label and value instead of lining up baselines
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(18), 0, dp(18), 0);
        r.setFocusable(true);
        r.setClickable(true);
        final TextView l = text(r, label, 17, TEXT, REGULAR);
        l.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final int valueColour = attention ? NEEDS : DIM;
        final TextView v = text(r, value, 16, valueColour, REGULAR);
        final GradientDrawable lit = round(Color.WHITE, 10);
        r.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View view, boolean has) {
                view.setBackground(has ? lit : null);
                view.setElevation(has ? dp(8) : 0);
                l.setTextColor(has ? FOCUS_TEXT : TEXT);
                l.setTypeface(has ? MEDIUM : REGULAR);
                v.setTextColor(has && valueColour == DIM ? FOCUS_DIM : valueColour);
            }
        });
        r.setOnClickListener(new View.OnClickListener() { public void onClick(View view) {
            focusKey = key;
            if (action != null) action.run();
        }});
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        lp.topMargin = dp(3);
        list.addView(r, lp);
        if (focusKey == null) focusKey = key;        // start on the first row
        if (key.equals(focusKey)) r.requestFocus();
    }

    // ================================================================== helpers

    private TextView text(ViewGroup parent, String s, int sp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        parent.addView(t);
        return t;
    }

    private GradientDrawable round(int colour, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(colour);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
