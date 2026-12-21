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
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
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
    private static final int GREY = Color.argb(70, 255, 255, 255);   // rows that don't apply right now
    private static final int FOCUS_TEXT = Color.rgb(20, 20, 24);
    private static final int FOCUS_DIM = Color.rgb(110, 110, 118);
    private static final int NEEDS = Color.rgb(255, 120, 100);

    private static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private static final int ROW_HEIGHT = 37;       // the main list's ten rows just fit without scrolling

    private LinearLayout list;
    private LinearLayout doneBar;                   // holds Done, pinned under the list
    private LinearLayout rows;                      // where row() adds to
    private String focusKey;
    private boolean building;                       // rows are being replaced: the highlight moves by itself
    private ScrollView scroll;
    // Which page is showing: the main list (null) or one of the pages a row opens.
    private static final String PAGE_BUTTONS = "buttons", PAGE_UPDATES = "updates";
    private String page;
    private View appSide, buttonsSideView;          // left of the list: the app, or the remote's buttons
    private ButtonsDiagram diagram;
    private Dance dance;                            // over the app icon, see there
    private boolean checkingNow;                  // a Check now is in progress
    private TvSetup tvSetup;                        // "Set up on this TV"
    // The redirect service takes a moment to start. Until then it's "Starting", after that "Not working".
    private static final long SERVICE_WAIT = 8000;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private long serviceWaitUntil;                  // uptime
    private static final long HELPER_WAIT = 5000;
    private long helperWaitUntil;                   // uptime
    private boolean switchOn;                       // switch the service on at the next build, not at every one
    private boolean serviceRan;                     // it was running at the last build
    private boolean couldRepair;                    // Auto-repair was allowed the last time we looked
    private boolean switchedBackOn;                 // say so once the service is really running

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout screen = new LinearLayout(this);
        screen.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOTTOM}));
        screen.setPadding(dp(64), dp(30), dp(64), dp(24));   // TV-safe margins

        // Left: icon and name, centred (on the Preset app buttons page: the remote's buttons instead).
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER);
        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setGravity(Gravity.CENTER);
        appSide = side;
        left.addView(side, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout buttonsSide = new LinearLayout(this);
        buttonsSide.setOrientation(LinearLayout.VERTICAL);
        buttonsSide.setGravity(Gravity.CENTER);
        buttonsSide.setVisibility(View.GONE);
        diagram = new ButtonsDiagram(this);
        buttonsSide.addView(diagram, new LinearLayout.LayoutParams(dp(220), dp(230)));
        TextView caption = text(buttonsSide, "The four app buttons at the bottom of your remote, "
                + "whatever is printed on them.", 14, DIM, REGULAR);
        caption.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(240), ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(18);
        caption.setLayoutParams(clp);
        buttonsSideView = buttonsSide;
        left.addView(buttonsSide, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.icon);
        icon.setClipToOutline(true);
        icon.setBackground(round(Color.BLACK, 26));
        icon.setElevation(dp(10));
        android.widget.FrameLayout logo = new android.widget.FrameLayout(this);
        logo.addView(icon);
        dance = new Dance(this, dp(26));
        dance.setElevation(dp(10));
        logo.addView(dance);
        logo.setClipChildren(false);                    // the icon's shadow
        side.setClipChildren(false);
        side.addView(logo, new LinearLayout.LayoutParams(dp(150), dp(150)));
        TextView name = text(side, getString(R.string.app_name), 24, TEXT, MEDIUM);
        name.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(22);
        name.setLayoutParams(nlp);
        TextView version = text(side, "Version " + Updates.current(this), 14, DIM, REGULAR);
        version.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.topMargin = dp(8);
        version.setLayoutParams(vlp);
        screen.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.9f));

        // Right: the list.
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setGravity(Gravity.CENTER_VERTICAL);
        list.setPadding(dp(40), dp(8), dp(4), dp(8));
        // Scrolls with the remote when the rows don't all fit; centred when they do.
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(28));
        scroll.setClipToPadding(false);
        scroll.addView(list, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        doneBar = new LinearLayout(this);
        doneBar.setOrientation(LinearLayout.VERTICAL);
        doneBar.setPadding(dp(40), dp(10), dp(4), 0);
        right.addView(doneBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        screen.addView(right, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.1f));
        setContentView(screen);
    }

    @Override
    protected void onResume() {
        super.onResume();
        TvSetup.reconnectVpn(this);                 // after Set up on this TV, if it disconnected a VPN
        FastHome.setListener(rebuild);
        FastHome.ensure(this, "app opened");
        FireOs6.start(this, true);                  // Fire OS 6 only
        waitForService();
        // The helper connection can take a moment after opening: don't call it Not running yet.
        helperWaitUntil = android.os.SystemClock.uptimeMillis() + HELPER_WAIT;
        main.postDelayed(rebuild, HELPER_WAIT + 100);
        build();
        if (Updates.whatsNew(this)) {
            // One popup at a time: the update check waits for the next opening.
        } else if (Updates.dueForCheck(this)) {
            new Thread(new Runnable() { @Override public void run() {
                Updates.check(SettingsActivity.this);
                runOnUiThread(new Runnable() { @Override public void run() {
                    if (isFinishing() || isDestroyed()) return;
                    build();
                    if (Updates.shouldRemind(SettingsActivity.this)) showUpdate();
                }});
            }}, "HomeRedirectUpdate").start();
        } else if (Updates.shouldRemind(this)) {
            showUpdate();
        }
    }

    @Override
    protected void onPause() {
        FastHome.setListener(null);
        main.removeCallbacks(rebuild);
        dance.stop();
        super.onPause();
    }

    /** Rebuilds the list when instant Home starts, stops or pauses. */
    private final Runnable rebuild = new Runnable() { public void run() {
        if (!isFinishing() && !isDestroyed()) build();
    }};

    /** Give the redirect service time to start, then look again (if it starts sooner, it says so itself). */
    private void waitForService() {
        switchOn = true;
        if (!RedirectService.isRunning()) startWait();
    }

    private void startWait() {
        serviceWaitUntil = android.os.SystemClock.uptimeMillis() + SERVICE_WAIT;
        main.removeCallbacks(rebuild);
        main.postDelayed(rebuild, SERVICE_WAIT + 100);
    }

    private void build() {
        building = true;
        try { buildRows(); } finally { building = false; }
    }

    private void buildRows() {
        list.removeAllViews();
        rows = list;
        autoPickLauncher();
        final String target = Prefs.target(this);
        final String pkg = getPackageName();
        // Nothing works until setup (or after Undo setup): show those rows greyed Off, not On.
        final boolean setUp = Repair.setUp(this);
        final boolean on = setUp && Prefs.enabled(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);

        // Switch the redirect service back on by itself if it was turned off (needs Auto-repair).
        boolean wasOn = Repair.serviceOn(this);
        // Once each time the screen opens: if the TV takes it off again, say so instead of fighting it.
        boolean repair = Repair.allowed(this);
        if (repair && !couldRepair) waitForService();   // just set up
        couldRepair = repair;
        boolean a11y = switchOn ? Repair.ensureServiceOn(this) : wasOn;
        switchOn = false;
        Repair.ensureLauncherServiceOn(this);
        if (a11y && !wasOn) switchedBackOn = true;
        final boolean serviceRuns = RedirectService.isRunning();
        if (serviceRan && !serviceRuns) startWait();    // it may just be restarting
        serviceRan = serviceRuns;
        if (switchedBackOn && serviceRuns) {
            switchedBackOn = false;
            Toast.makeText(this, "Redirect service switched back on", Toast.LENGTH_SHORT).show();
        }
        boolean bg = Settings.canDrawOverlays(this);
        boolean logs = checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED;
        boolean kept = pm != null && pm.isIgnoringBatteryOptimizations(pkg);
        String launcher = target == null ? null : Launchers.label(this, target).toString();

        // A page whose rows no longer apply (Remap app buttons with the redirect off) closes itself.
        if (PAGE_BUTTONS.equals(page) && !(on && Prefs.instant(this) && launcher != null)) page = null;
        boolean buttonsPage = PAGE_BUTTONS.equals(page);
        appSide.setVisibility(buttonsPage ? View.GONE : View.VISIBLE);
        buttonsSideView.setVisibility(buttonsPage ? View.VISIBLE : View.GONE);
        if (page != null) {
            buildPage(target, launcher);
            doneRow();
            return;
        }

        row("launcher", "Launcher", launcher == null ? "Choose" : launcher, launcher == null,
                new Runnable() { public void run() { chooseLauncher(target); } });
        if (!setUp) disabledRow("enabled", "Redirect Home button", "Off");
        else toggle("enabled", "Redirect Home button", on ? "On" : "Off", new Runnable() { public void run() {
            Prefs.get(SettingsActivity.this).edit().putBoolean(Prefs.KEY_ENABLED, !on).apply();
            redirectChanged(target, !on);
            FastHome.switched(SettingsActivity.this);   // instant Home goes with it
            build();
        }});

        // Instant Home, always right under the redirect it's part of: On or Off; Set up when something
        // is in the way (explained behind it); Paused if the helper was left running while the
        // redirect is off (FastHome.switched), or greyed Off while the redirect is off.
        boolean computerDone = bg && repair && logs && kept;   // the service itself: see serviceRuns
        final String instant = computerDone && on ? FastHome.state(this) : FastHome.READY;
        final boolean vpnBlocked = FastHome.VPN_BLOCKED.equals(instant);
        // The helper runs but can't hold the remote: say so, instead of letting it look like it works.
        final boolean instantOn = on && Prefs.instant(this);
        final String held = instantOn ? FastHome.remoteState() : null;
        FastHome.syncSelf(this);                    // tell the helper if it has to open the launcher itself
        if (instantOn && FastHome.running() && (serviceRuns || FastHome.selfMode())) instantWorks();
        // After a Fire OS update Instant Home can stop until setup is redone (issue #9).
        final String fireOsTip = fireOsChanged()
                ? "Your Fire TV's software has updated since Instant Home last worked. After an update, "
                        + "select Undo setup, set up Home Redirect again, then restart your Fire TV.\n\n" : "";
        if (instantOn && computerDone && !serviceRuns && !FastHome.selfMode()) {
            // The helper asks the redirect service to open the launcher, so without it Home goes to
            // Fire OS, even with the helper connected.
            boolean wait = android.os.SystemClock.uptimeMillis() < serviceWaitUntil;
            row("instant", "Instant Home", wait ? "Starting\u2026" : "Not working", !wait, new Runnable() { public void run() {
                TvSetup.dialog(SettingsActivity.this, "Instant Home",
                        "Home Redirect's accessibility service isn't running, so Home goes to Amazon's home screen.\n\n"
                                + fireOsTip
                                + "Try again, or restart your Fire TV and open Home Redirect. If it still isn't "
                                + "working, please let us know: select Report a problem in Home Redirect.",
                        "Try again", new Runnable() { public void run() {
                            waitForService();
                            build();
                        }});
            }});
        } else if (FastHome.NO_COPY.equals(held)) {
            row("instant", "Instant Home", "Unavailable", false, new Runnable() { public void run() {
                TvSetup.dialog(SettingsActivity.this, "Instant Home",
                        "This Fire TV doesn't let instant Home take hold of the remote, so it can't work here. "
                                + "Home still goes to your launcher, with the short loading screen.\n\n"
                                + "Please let us know, so it can be looked into: select Report a problem in "
                                + "Home Redirect.", null, null);
            }});
        } else if (FastHome.HELD_ELSEWHERE.equals(held)) {
            row("instant", "Instant Home", "Blocked", false, new Runnable() { public void run() {
                TvSetup.dialog(SettingsActivity.this, "Instant Home",
                        "Another app is holding the remote (for example a button remapper), so instant Home "
                                + "can't. Home still goes to your launcher, with the short loading screen.\n\n"
                                + "Remove or switch off that app, then restart your Fire TV.", null, null);
            }});
        } else if (!on && FastHome.paused(this)) {
            row("instant", "Instant Home", "Paused", false, new Runnable() { public void run() {
                TvSetup.dialog(SettingsActivity.this, "Instant Home",
                        "Redirect Home button is off, so Home goes to Fire TV as usual.\n\n"
                                + "Instant Home is still running in the background, because Home Redirect can't "
                                + "start it again by itself on this TV (for example with an always-on VPN). "
                                + "That way it's back straight away when you switch the redirect on.\n\n"
                                + "Stop it to give the remote fully back to Fire TV. You'll then need to start "
                                + "instant Home again after switching the redirect on, as after a restart.",
                        "Stop instant Home", new Runnable() { public void run() {
                            FastHome.stopPaused(SettingsActivity.this);
                            build();
                        }});
            }});
        } else if (!on || !computerDone) {
            disabledRow("instant", "Instant Home", "Off");
        } else if (instantOn && !FastHome.running() && !FastHome.READY.equals(instant)) {
            // Needs the user: never started here, ADB debugging is off, or an always-on VPN.
            row("instant", "Instant Home", "Set up", true, new Runnable() { public void run() {
                if (vpnBlocked) alwaysOnChoices();
                else FastHome.selected(SettingsActivity.this, rebuild);
            }});
        } else if (instantOn && !FastHome.running() && !FastHome.starting()
                && android.os.SystemClock.uptimeMillis() >= helperWaitUntil) {
            // Not running: explain and offer what helps, instead of quietly switching it off.
            final boolean changed = !fireOsTip.isEmpty();
            row("instant", "Instant Home", "Not running", true, new Runnable() { public void run() {
                TvSetup.dialog2(SettingsActivity.this, "Instant Home",
                        "Instant Home isn't running, so Home goes to your launcher with the short loading "
                                + "screen.\n\n" + fireOsTip
                                + (changed ? "" : "Try again, or restart your Fire TV and open Home Redirect. ")
                                + "If it still isn't working, please let us know: select Report a problem in "
                                + "Home Redirect.",
                        "Turn off", new Runnable() { public void run() { instantHome(false); } },
                        changed ? "Undo setup" : "Try again", new Runnable() { public void run() {
                            if (changed) {
                                UndoSetup.selected(SettingsActivity.this);
                            } else {
                                FastHome.ensure(SettingsActivity.this, "try again");
                                build();
                            }
                        }});
            }});
        } else {
            toggle("instant", "Instant Home", !instantOn ? "Off" : FastHome.running() ? "On"
                    : FastHome.starting() ? "Starting\u2026" : "Not running", new Runnable() { public void run() {
                instantHome(!instantOn);
            }});
        }

        // The launcher's own accessibility service (app switcher, dock and so on), if it has one.
        final ComponentName extra = Launchers.accessibilityService(this, target);
        if (extra != null) {
            final boolean extraOn = Repair.isOn(this, extra);
            final String name = launcher;
            final boolean paused = Prefs.get(this).getBoolean(Prefs.KEY_FEATURES_PAUSED, false);
            toggle("features", name + " features", extraOn ? "On" : paused ? "Paused" : "Off", new Runnable() { public void run() {
                launcherFeatures(name, extra, !extraOn);
            }});
        }
        // Keep my VPN on: chosen for instant Home instead of an always-on VPN (see alwaysOnChoices).
        final String keepPkg = Prefs.get(this).getString(FastHome.KEY_KEEP_VPN, null);
        if (keepPkg != null && TvSetup.alwaysOnVpn(this) == null) {   // always-on: Android keeps it on, nothing to switch
            final boolean keepOn = FastHome.keptVpn(this) != null;
            toggle("keepvpn", "Keep VPN on", keepOn ? "On" : "Off", new Runnable() { public void run() {
                FastHome.setKeptVpn(SettingsActivity.this, null, !keepOn);
                build();
            }});
        }
        // The remote's preset app buttons (caught by instant Home) have a page of their own; greyed
        // out while either is off.
        if (launcher != null) {
            int changed = 0;
            for (int code : Buttons.ALL) if (buttonChoice(code) != null) changed++;
            String value = changed == 0 ? Buttons.NORMAL : changed + " changed";
            if (instantOn) row("page:" + PAGE_BUTTONS, "Preset app buttons", value, false, openPage(PAGE_BUTTONS));
            else disabledRow("page:" + PAGE_BUTTONS, "Preset app buttons", value);
        }

        // Amazon's home plays a sound on Home, which goes missing when Home goes to another launcher.
        if (setUp) {
            final boolean sound = Prefs.homeSound(this);
            if (!on) disabledRow("homesound", "Home sound", "Off");
            else toggle("homesound", "Home sound", sound ? "On" : "Off", new Runnable() { public void run() {
                Prefs.get(SettingsActivity.this).edit().putBoolean(Prefs.KEY_HOME_SOUND, !sound).apply();
                if (!sound) RedirectService.previewHomeSound();
                build();
            }});
        }

        // For TVs that don't say when their input changes. Without Instant Home every press goes
        // through Fire OS, which switches the TV anyway, so there's nothing to choose.
        if (setUp) {
            final boolean twice = Prefs.homeTwice(this);
            if (!instantOn) disabledRow("twice", "Input switch fix", "Off");
            else toggle("twice", "Input switch fix", twice ? "On" : "Off", new Runnable() { public void run() {
                Prefs.get(SettingsActivity.this).edit().putBoolean(Prefs.KEY_TWICE, !twice).apply();
                build();
                if (!twice) TvSetup.dialog(SettingsActivity.this, "Input switch fix",
                        "For TVs that stay on another input, such as a games console, when you press Home. "
                                + "Some TVs don't tell your Fire TV when the input changes.\n\n"
                                + "With this on, press Home a second time to bring the TV back. HDMI-CEC must be "
                                + "turned on in your TV's settings.\n\n"
                                + "You'll also see a short black screen if you press Home while already in your launcher.",
                        null, null);
            }});
        }

        // A waiting update stays here, where it can't be missed; the update settings have a page.
        final String update = Updates.available(this);
        if (update != null && Updates.enabled(this)) {
            row("update", "Update to " + update, "Update", true, new Runnable() { public void run() { showUpdate(); } });
        }
        if (!setUp) disabledRow("page:" + PAGE_UPDATES, "Updates", "Off");
        else row("page:" + PAGE_UPDATES, "Updates", Updates.enabled(this) ? "On" : "Off", false,
                openPage(PAGE_UPDATES));

        // Setup: until it's done, one row and one short command for everything that needs a computer.
        // Once it is, only Undo setup.
        boolean installOk = !Updates.enabled(this) || Updates.canInstall(this);
        if (!computerDone || !installOk) header("Setup");
        if (!computerDone) {
            row("setup:tv", "Set up on this TV", "Set up", true, new Runnable() { public void run() {
                tvSetup().start();
            }});
            row("setup:computer", "Set up with a computer", "Set up", true, new Runnable() { public void run() {
                computerSetup();
            }});
        }
        // The setup command also allows installing updates; this row is for anyone who set up
        // before it did, and can be done with the remote.
        if (computerDone && !installOk) {
            Intent allow = Updates.allowIntent(this);
            setup("Install updates", allow,
                    "Lets Home Redirect install its own updates. You'll still be asked to confirm each one."
                            + (allow == null ? "\n\nOn the remote, go to:\n" + Updates.FIRE_PATH
                            : Updates.fireTv()
                            ? "\n\nSelect Fix, press Select on Install unknown apps, then press Select on "
                                    + "Home Redirect to switch it on."
                            : "\n\nSelect Fix and switch it on."));
        }
        if (repair || logs || bg || kept) {             // something to take back
            row("undo", "Undo setup", "Before uninstalling", false, new Runnable() { public void run() {
                UndoSetup.selected(SettingsActivity.this);
            }});
        }
        // Always there: it's needed most when setup or instant Home doesn't work.
        row("report", "Report a problem", "", false, new Runnable() { public void run() {
            Report.show(SettingsActivity.this);
        }});
        // Last of all, and not before Home Redirect is set up: nobody should be asked before it works.
        if (computerDone) {
            row("tip", "Support the project", "Ko-fi", false, new Runnable() { public void run() { tip(); } });
        }

        doneRow();
    }

    /**
     * The list goes round: Down on Done goes to the first row, Up on the first row goes to Done.
     * Only on a fresh press, so holding Down stops at Done instead of spinning round.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (page == null && dance.key(e)) return true;
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0
                && (code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_UP)) {
            View now = getCurrentFocus();
            View first = firstFocusable(list), done = firstFocusable(doneBar);
            if (now != null && first != null && done != null) {
                if (code == KeyEvent.KEYCODE_DPAD_DOWN && now == done) {
                    scroll.scrollTo(0, 0);
                    first.requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP && now == first) {
                    done.requestFocus();
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(e);
    }

    private static View firstFocusable(View v) {
        if (v == null || v.getVisibility() != View.VISIBLE) return null;
        if (v.isFocusable() && v.isEnabled()) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = firstFocusable(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }

    /** Done sits below the list, always on screen. On a page it goes back to the main list. */
    private void doneRow() {
        doneBar.removeAllViews();
        rows = doneBar;
        row("done", "Done", "", false, new Runnable() { public void run() {
            if (page != null) {
                closePage();
                return;
            }
            Toast.makeText(SettingsActivity.this, "Settings saved", Toast.LENGTH_SHORT).show();
            openLauncher();
            finish();
        }});
        rows = list;
    }

    /**
     * Done goes home, like the Home button: straight to the launcher, so Amazon's home (often what's
     * behind this screen) doesn't show first. Not while the redirect is off or isn't set up.
     */
    private void openLauncher() {
        if (!Repair.setUp(this) || !Prefs.enabled(this)) return;
        Intent i = Launchers.openIntent(this, Prefs.target(this));
        if (i == null) return;
        i.setFlags(i.getFlags() & ~Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(i, android.app.ActivityOptions.makeCustomAnimation(this,
                    android.R.anim.fade_in, android.R.anim.fade_out).toBundle());
            android.util.Log.i(RedirectService.TAG, "opening launcher (Done)");
        } catch (Exception e) {
            android.util.Log.w(RedirectService.TAG, "could not open launcher", e);
        }
    }

    // ================================================================== pages

    private Runnable openPage(final String p) {
        return new Runnable() { public void run() {
            page = p;
            focusKey = null;                          // start on the page's first row
            scroll.scrollTo(0, 0);
            build();
        }};
    }

    /** Back to the main list, on the row that opened the page. */
    private void closePage() {
        focusKey = "page:" + page;
        page = null;
        scroll.scrollTo(0, 0);
        build();
    }

    @Override
    public void onBackPressed() {
        if (page != null) closePage();
        else super.onBackPressed();
    }

    private void buildPage(final String target, String launcher) {
        if (PAGE_BUTTONS.equals(page)) {
            header("Preset app buttons");
            for (final int code : Buttons.ALL) {
                final String choice = buttonChoice(code);
                row("button:" + code, Buttons.name(code), buttonValue(code, launcher), false, new Runnable() { public void run() {
                    chooseButton(code, target, choice);
                }});
            }
        } else if (PAGE_UPDATES.equals(page)) {
            header("Updates");
            final String update = Updates.available(this);
            final boolean checking = Updates.enabled(this);
            if (update != null && checking) {
                row("update", "Update to " + update, "Update", true, new Runnable() { public void run() { showUpdate(); } });
            }
            toggle("updatecheck", "Check for updates", checking ? "On" : "Off", new Runnable() { public void run() {
                Prefs.get(SettingsActivity.this).edit().putBoolean(Updates.KEY_CHECK, !checking).apply();
                build();
            }});
            if (!checking) {
                disabledRow("checknow", "Check now", "");  // stays in place, greyed out, so the list doesn't jump
            } else if (update == null) {
                row("checknow", "Check now", checkingNow ? "Checking\u2026"
                        : Updates.lastChecked(this) > 0 ? "Up to date" : "", false, new Runnable() { public void run() {
                    checkNow();
                }});
            }
        }
    }

    /** What a preset app button's row shows: Normal, the launcher's name or the app's. */
    private String buttonValue(int code, String launcher) {
        String choice = buttonChoice(code);
        return choice == null ? Buttons.NORMAL
                : Buttons.LAUNCHER.equals(choice) ? launcher
                : Buttons.SCREENSAVER.equals(choice) ? Buttons.SCREENSAVER_NAME
                : Buttons.AMAZON_HOME.equals(choice) ? Buttons.AMAZON_HOME_NAME
                : Buttons.SMART_HOME.equals(choice) ? Buttons.SMART_HOME_NAME
                : Launchers.label(this, choice).toString();
    }

    /** What a remote button is set to open, or null for its normal thing (also when the app has gone). */
    private String buttonChoice(int code) {
        String choice = Buttons.choice(this, code);
        if (choice == null || Buttons.special(choice)) return choice;
        return Launchers.appIntent(this, choice) == null ? null : choice;
    }

    // ================================================================== actions

    private TvSetup tvSetup() {
        if (tvSetup == null) tvSetup = new TvSetup(this, new Runnable() { public void run() { computerSetup(); } });
        return tvSetup;
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == TvSetup.VPN_REQUEST) tvSetup().vpnAnswered(result == RESULT_OK);
        if (request == FastHome.VPN_REQUEST) FastHome.vpnAnswered(this, result == RESULT_OK);
        if (request == UndoSetup.VPN_REQUEST) UndoSetup.vpnAnswered(this, result == RESULT_OK);
    }

    private void chooseLauncher(String current) {
        final List<String> choices = Launchers.choices(this);
        if (choices.isEmpty()) {
            alert("No launchers installed",
                    "Install a launcher such as Monet, Projectivy or FLauncher, then come back here.", null);
            return;
        }
        String[] names = new String[choices.size()];
        int checked = -1;
        for (int i = 0; i < names.length; i++) {
            String p = choices.get(i);
            names[i] = Launchers.label(this, p).toString();
            if (p.equals(current)) checked = i;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Launcher")
                .setSingleChoiceItems(names, checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        Prefs.get(SettingsActivity.this).edit()
                                .putString(Prefs.KEY_TARGET, choices.get(which)).apply();
                        d.dismiss();
                        build();
                    }
                })
                .show();
    }

    /** What one of the remote's app buttons opens: its normal thing, the launcher, or any app. */
    private void chooseButton(final int code, final String launcherPkg, String current) {
        final List<String> apps = Launchers.apps(this);
        apps.remove(launcherPkg);
        // First the choices that aren't just apps, and the Appstore, which people asked for.
        final List<String> first = new ArrayList<>();
        first.add(null);                                // null: its normal thing
        first.add(Buttons.LAUNCHER);
        first.add(Buttons.SCREENSAVER);
        Intent amazonHome = Launchers.builtInHome(this);
        if (amazonHome != null) first.add(Buttons.AMAZON_HOME);
        if (apps.remove(Launchers.APPSTORE)) first.add(Launchers.APPSTORE);
        if (Launchers.smartHomeCard(this) != null) first.add(Buttons.SMART_HOME);
        apps.addAll(0, first);
        CharSequence[] names = new CharSequence[apps.size()];
        String[] pkgs = new String[names.length];
        int checked = 0;
        for (int i = 0; i < names.length; i++) {
            String p = apps.get(i);
            pkgs[i] = Buttons.LAUNCHER.equals(p) ? launcherPkg
                    : Buttons.SMART_HOME.equals(p) ? Launchers.SMART_HOME_APP
                    : p;
            names[i] = p == null ? "Default (" + Buttons.normalMeaning(code) + ")"
                    : Buttons.LAUNCHER.equals(p) ? Launchers.label(this, launcherPkg) + " (your launcher)"
                    : Buttons.SCREENSAVER.equals(p) ? Buttons.SCREENSAVER_NAME
                    : Buttons.AMAZON_HOME.equals(p) ? Buttons.AMAZON_HOME_NAME
                    : Buttons.SMART_HOME.equals(p) ? Buttons.SMART_HOME_NAME
                    : Launchers.label(this, p).toString();
            if (p == null ? current == null : p.equals(current)) checked = i;
        }
        AppIcons icons = new AppIcons(this, pkgs);
        for (int i = 0; i < names.length; i++) names[i] = icons.beside(i, names[i].toString());
        AlertDialog list = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(Buttons.name(code) + " opens")
                .setSingleChoiceItems(names, checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        String p = apps.get(which);
                        Buttons.choose(SettingsActivity.this, code, p);
                        d.dismiss();
                        build();
                        // Button 3 is APPS on some remotes: Amazon's apps list opens inside Amazon's
                        // home, which a launcher with its own service (Monet's) may bounce straight
                        // back, but only while that service is on.
                        boolean toAmazon = Buttons.AMAZON_HOME.equals(p);
                        ComponentName own = toAmazon || code == Buttons.APPS && p == null
                                ? Launchers.accessibilityService(SettingsActivity.this, launcherPkg) : null;
                        if (own != null && Repair.isOn(SettingsActivity.this, own)) {
                            String name = Launchers.label(SettingsActivity.this, launcherPkg).toString();
                            TvSetup.dialog(SettingsActivity.this, Buttons.name(code), toAmazon
                                    ? name + " may bring itself straight back when Amazon's home opens, because "
                                            + name + "'s own features are on.\n\nIf that happens, switch those "
                                            + "features off in Home Redirect, or choose something else for this button."
                                    : "If button 3 is APPS on your remote: Amazon's apps list opens inside Amazon's "
                                            + "home screen, so " + name + " may bring itself straight back.\n\n"
                                            + "If that happens, choose " + name + " or another app for button 3 "
                                            + "instead.", null, null);
                        }
                    }
                })
                .show();
        icons.load(list);
    }

    /**
     * The launcher's own service can bring the launcher back by itself, so switching the
     * redirect off pauses it too (it can still be switched back on in its own row), and
     * switching the redirect on again restores it.
     */
    private void redirectChanged(String target, boolean redirectOn) {
        ComponentName svc = Launchers.accessibilityService(this, target);
        if (svc == null) return;
        String name = Launchers.label(this, target).toString();
        android.content.SharedPreferences p = Prefs.get(this);
        if (!redirectOn) {
            if (!Repair.isOn(this, svc)) return;
            if (Repair.allowed(this) && Repair.set(this, svc, false)) {
                p.edit().putBoolean(Prefs.KEY_FEATURES_PAUSED, true).apply();
                Toast.makeText(this, name + " features paused too, so " + name
                        + " won't bring itself back. You can switch them on again below.", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, name + "'s own features can still bring you back to " + name
                        + ". Switch off " + name + " features to stop that.", Toast.LENGTH_LONG).show();
            }
        } else if (p.getBoolean(Prefs.KEY_FEATURES_PAUSED, false)) {
            p.edit().putBoolean(Prefs.KEY_FEATURES_PAUSED, false).apply();
            Repair.set(this, svc, true);
        }
    }

    /**
     * Instant Home on or off, with the redirect staying on: without it, Home goes through the short
     * black screen, and the remote's app buttons do their normal thing.
     */
    // The Fire OS build Instant Home last worked on, to spot a Fire OS update (see fireOsTip in build).
    private static final String KEY_WORKED_ON = "instant_worked_on";

    private void instantWorks() {
        if (!android.os.Build.FINGERPRINT.equals(Prefs.get(this).getString(KEY_WORKED_ON, null))) {
            Prefs.get(this).edit().putString(KEY_WORKED_ON, android.os.Build.FINGERPRINT).apply();
        }
    }

    /** Fire OS has updated since Instant Home last worked (false if it never has). */
    private boolean fireOsChanged() {
        String was = Prefs.get(this).getString(KEY_WORKED_ON, null);
        return was != null && !was.equals(android.os.Build.FINGERPRINT)
                || testOldFireOs();
    }

    /** Test: "adb shell setprop debug.homeredirect.oldfireos 1" acts as if Fire OS had updated. */
    private static boolean testOldFireOs() { return Updates.testProp("debug.homeredirect.oldfireos"); }

    private void instantHome(boolean on) {
        Prefs.get(this).edit().putBoolean(Prefs.KEY_INSTANT, on).apply();
        FastHome.switched(this);
        if (!on) Toast.makeText(this, "Home still opens your launcher, with a short black screen. "
                + "Preset app buttons need Instant Home, so they do their normal thing.", Toast.LENGTH_LONG).show();
        build();
    }

    /**
     * Switch the launcher's own accessibility service on or off. With Auto-repair this is done
     * here and kept on; without it, show the ADB commands, already including every service
     * that's on now so nothing else gets switched off.
     */
    private void launcherFeatures(String name, ComponentName svc, boolean on) {
        Prefs.get(this).edit().putBoolean(Prefs.KEY_LAUNCHER_FEATURES, on)
                .putBoolean(Prefs.KEY_FEATURES_PAUSED, false).apply();
        if (Repair.allowed(this)) {
            if (Repair.set(this, svc, on) && on) {
                Toast.makeText(this, name + "'s extra features are on. Set them up in " + name + "'s settings.",
                        Toast.LENGTH_LONG).show();
            }
            build();
            return;
        }
        List<String> list = new ArrayList<>();
        for (String s : Repair.enabled(this)) {
            if (!svc.equals(ComponentName.unflattenFromString(s))) list.add(s);
        }
        if (on) list.add(svc.flattenToString());
        List<String> cmds = new ArrayList<>();
        cmds.add("adb connect " + ipOrPlaceholder() + ":5555");
        cmds.add("adb shell settings put secure enabled_accessibility_services " + Repair.join(list));
        if (on) cmds.add("adb shell settings put secure accessibility_enabled 1");
        codeDialog(name + " features",
                (on ? name + " has extra features, such as an app switcher or a dock, that need its own "
                        + "accessibility service. Fire TV hides that switch, so run these on a computer:"
                        : "Run these on a computer to switch " + name + "'s service off:"),
                cmds.toArray(new String[0]),
                "Home Redirect and any other services stay on. With the setup command run, you can "
                        + "switch this from here instead.");
    }

    private void alert(String title, String message, final Intent fix) {
        AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title).setMessage(message).setNegativeButton("Close", null);
        if (fix != null) b.setPositiveButton("Fix", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) {
                try {
                    if (Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES.equals(fix.getAction())) {
                        if (!Updates.openAllow(SettingsActivity.this)) throw new IllegalStateException();
                        return;
                    }
                    startActivity(fix);
                } catch (Exception e) {
                    Toast.makeText(SettingsActivity.this,
                            "Fire TV doesn't allow this here. Run the setup command instead.", Toast.LENGTH_LONG).show();
                }
            }
        });
        b.show();
    }

    private void showUpdate() {
        Updates.prompt(this, new Runnable() { @Override public void run() { build(); } });
    }

    /** Ask GitHub straight away instead of waiting for the next automatic check. */
    private void checkNow() {
        if (checkingNow) return;
        checkingNow = true;
        build();
        new Thread(new Runnable() { @Override public void run() {
            final boolean ok = Updates.check(SettingsActivity.this);
            runOnUiThread(new Runnable() { @Override public void run() {
                checkingNow = false;
                if (isFinishing() || isDestroyed()) return;
                build();
                if (Updates.available(SettingsActivity.this) != null) {
                    focusKey = "update";            // Check now is replaced by the Update row
                    build();
                    showUpdate();
                } else {
                    Toast.makeText(SettingsActivity.this, ok ? "Home Redirect is up to date"
                            : "Couldn't check for updates. Check the internet connection and try again.",
                            Toast.LENGTH_LONG).show();
                }
            }});
        }}, "HomeRedirectUpdate").start();
    }

    /** Step-by-step help for people who have never used ADB. */
    private void adbHelp() {
        String ip = ipAddress();
        String ipStep = ip != null
                ? "3. Note down your Fire TV's IP address: " + ip + "\n(It's also under Settings > My Fire TV > About > Network.)"
                : "3. Find your Fire TV's IP address under Settings > My Fire TV > About > Network, and note it down.";
        alert("Using ADB for the first time",
                "ADB lets a computer on the same Wi-Fi send setup commands to your Fire TV. "
                        + "You only need to set it up once.\n\n"
                        + "ON YOUR FIRE TV\n\n"
                        + "1. Go to Settings > My Fire TV > About and select your device name "
                        + "(e.g. Fire TV Stick 4K Max) 7 times, until it says you're a developer. "
                        + "Skip this if Developer options is already in My Fire TV.\n\n"
                        + "2. Go back to Settings > My Fire TV > Developer options and turn on ADB debugging.\n\n"
                        + ipStep + "\n\n"
                        + "ON A WINDOWS COMPUTER\n\n"
                        + "4. Right-click the Start button and choose Terminal (or Windows PowerShell).\n\n"
                        + "5. Install ADB by typing this and pressing Enter, then close the window and open it again:\n\n"
                        + "winget install Google.PlatformTools\n\n"
                        + "6. Connect to your Fire TV" + (ip != null ? ":" : " (replace YOUR-FIRE-TV-IP with the address from step 3):")
                        + "\n\nadb connect " + ipOrPlaceholder() + ":5555\n\n"
                        + "7. Your TV asks whether to allow debugging. Tick Always allow from this computer "
                        + "and select OK. If the first connect failed, run it again.\n\n"
                        + "8. Now type the second command from the previous screen.\n\n"
                        + "No computer? A phone app that sends ADB commands, such as Bugjaeger on Android, "
                        + "works too.",
                null);
    }

    /** If nothing's chosen yet and only one launcher is installed, choose it. */
    private void autoPickLauncher() {
        if (Prefs.target(this) != null) return;
        List<String> choices = Launchers.choices(this);
        if (choices.size() == 1) {
            Prefs.get(this).edit().putString(Prefs.KEY_TARGET, choices.get(0)).apply();
            Toast.makeText(this, Launchers.label(this, choices.get(0)) + " chosen as your launcher",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void computerSetup() {
        codeDialog("Set up with a computer",
                "Fire OS only allows this from a computer, and only once. On a computer on the same "
                        + "Wi-Fi, run these two commands:",
                new String[]{"adb connect " + ipOrPlaceholder() + ":5555", SetupScript.COMMAND},
                "Home Redirect restarts by itself and finishes setting up.");
    }

    void computerUndo() {
        codeDialog("Undo setup with a computer",
                "On a computer or phone on the same Wi-Fi, run these two commands:",
                new String[]{"adb connect " + ipOrPlaceholder() + ":5555", UndoSetup.COMMAND},
                "Home Redirect closes, then opens again when it's done.");
    }

    /**
     * Instant Home with another app as the always-on VPN: Home Redirect can't start the helper
     * itself, so offer the two ways round it. 1: keep always-on and start it from another device
     * after each restart. 2: switch always-on off and let Home Redirect keep the VPN on instead
     * (it switches it on once the helper is running, and whenever it's off).
     */
    void alwaysOnChoices() {
        final String vpn = TvSetup.alwaysOnVpn(this);
        if (vpn == null) {
            FastHome.selected(this, rebuild);
            return;
        }
        final String connect = "adb connect " + ipOrPlaceholder() + ":5555";
        final Runnable keepAlwaysOn = new Runnable() { @Override public void run() {
            codeDialog("Keep your VPN always-on",
                    "After each restart, run these on a computer or phone on the same Wi-Fi:",
                    new String[]{connect, FastHome.COMMAND},
                    "Home is instant a few seconds later. A computer or server that's always on "
                            + "can run them for you.");
        }};
        // Keeping the VPN on needs an app that can be asked to connect from outside (Tailscale can).
        if (!TvSetup.canAskToConnect(this, vpn)) {
            TvSetup.dialog(this, "Instant Home and your VPN",
                    "Your VPN is set as always-on, so Home Redirect can't start instant Home by itself. "
                            + "Home still goes to your launcher, with the short loading screen.\n\n"
                            + "To use instant Home, start it from a computer or phone after each restart.",
                    "Show me how", keepAlwaysOn);
            return;
        }
        TvSetup.dialog2(this, "Instant Home and your VPN",
                "Your VPN is set as always-on, so Home Redirect can't start instant Home by itself. "
                        + "Home still goes to your launcher, with the short loading screen.\n\n"
                        + "To use instant Home, you can:\n\n"
                        + "\u2022 Keep your VPN always-on, and start instant Home from a computer or phone "
                        + "after each restart.\n\n"
                        + "\u2022 Turn off always-on, and Home Redirect will restart your VPN for you. Instant "
                        + "Home then starts by itself after each restart, and your VPN restarts a few seconds "
                        + "after your home screen appears.",
                "Keep always-on", keepAlwaysOn,
                "Turn off always-on", new Runnable() { @Override public void run() {
                    FastHome.setKeptVpn(SettingsActivity.this, vpn, true);
                    build();
                    boolean lockdown = Settings.Secure.getInt(getContentResolver(), "always_on_vpn_lockdown", 0) == 1;
                    codeDialog("Turn off always-on",
                            "Home Redirect will now restart your VPN whenever it's off. To finish, turn off "
                                    + "always-on once, from a computer on the same Wi-Fi:",
                            new String[]{connect, "adb shell settings delete secure always_on_vpn_app"},
                            "Then restart the TV (Settings > My Fire TV > Restart). To undo, switch Keep VPN on off here."
                                    + (lockdown ? " Your TV will no longer block the internet while your VPN"
                                    + " is off." : ""));
                }});
    }

    /** A popup with commands in a left-aligned code box, so they're easy to read and type. */
    private void codeDialog(String title, String intro, String[] commands, String outro) {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(24), dp(8), dp(24), dp(4));
        text(v, intro, 15, TEXT, REGULAR);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(Color.argb(90, 0, 0, 0), 10));
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        for (int i = 0; i < commands.length; i++) {
            TextView c = text(box, commands[i], 14, TEXT, Typeface.MONOSPACE);
            if (i > 0) c.setPadding(0, dp(10), 0, 0);
        }
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(14);
        blp.bottomMargin = dp(14);
        v.addView(box, blp);
        text(v, outro, 15, DIM, REGULAR);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title).setView(v)
                .setNeutralButton("New to ADB?", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { adbHelp(); }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** The Ko-fi page, as a code to scan with a phone. */
    private void tip() {
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setPadding(dp(24), dp(12), dp(24), dp(4));
        v.addView(QrCode.tip(this), new LinearLayout.LayoutParams(dp(185), dp(185)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(dp(24), 0, 0, 0);
        text(words, "Home Redirect is free and always will be. If you like the app and would like to say "
                + "thanks, scan this with your phone to leave a small tip on Ko-fi. It's never expected, "
                + "but always appreciated.", 15, TEXT, REGULAR);
        text(words, QrCode.TIP, 15, DIM, MEDIUM).setPadding(0, dp(14), 0, 0);
        v.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Support the project").setView(v)
                .setNegativeButton("Close", null)
                .show();
    }

    /** This Fire TV's address on the home network, for the adb connect command. */
    private static String ipAddress() {
        try {
            String fallback = null;
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isVirtual() || n.isPointToPoint()) continue;
                String name = n.getName() == null ? "" : n.getName();
                if (name.startsWith("tun") || name.startsWith("tailscale") || name.startsWith("ppp")
                        || name.startsWith("wg")) continue;              // VPNs
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    if (a.isSiteLocalAddress()) return a.getHostAddress();   // 192.168.x, 10.x, 172.16-31.x
                    if (fallback == null) fallback = a.getHostAddress();
                }
            }
            return fallback;
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String ipOrPlaceholder() {
        String ip = ipAddress();
        return ip != null ? ip : "YOUR-FIRE-TV-IP";
    }

    // ================================================================== rows

    private void header(String s) {
        TextView t = text(list, s, 14, DIM, MEDIUM);
        t.setPadding(dp(18), dp(18), 0, dp(6));
    }

    /** A setup step that isn't done: a row that explains the fix. */
    private void setup(final String label, final Intent fix, final String note) {
        row("setup:" + label, label, "Set up", true, new Runnable() { public void run() {
            boolean canFix = fix != null && fix.resolveActivity(getPackageManager()) != null;
            alert(label, note, canFix ? fix : null);
        }});
    }

    /** An On/Off row. Select switches it; not left and right, which are too easy to press by accident. */
    private void toggle(String key, String label, String value, Runnable action) {
        row(key, label, value, false, action);
    }

    /**
     * A row that doesn't apply right now (for example Remap app buttons while the redirect is off):
     * kept in its place, greyed out and skipped by the highlight, so the list doesn't jump about.
     */
    private void disabledRow(String key, String label, String value) {
        LinearLayout r = new LinearLayout(this);
        r.setBaselineAligned(false);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(18), 0, dp(18), 0);
        TextView l = text(r, label, 17, GREY, REGULAR);
        l.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        l.setSingleLine(true);
        l.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView v = text(r, value, 16, GREY, REGULAR);
        v.setSingleLine(true);
        v.setPadding(dp(12), 0, 0, 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT));
        lp.topMargin = dp(2);
        rows.addView(r, lp);
        if (key.equals(focusKey)) focusKey = null;   // can't be highlighted: let the next row take it
    }

    /**
     * One Apple TV-style row: label on the left, value on the right. Highlighted, it becomes a
     * white rounded bar with dark text and a soft shadow, without changing size.
     */
    private void row(final String key, String label, final String value, boolean attention, final Runnable action) {
        LinearLayout r = new LinearLayout(this);
        r.setBaselineAligned(false);   // centre label and value instead of lining up baselines
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(18), 0, dp(18), 0);
        r.setFocusable(true);
        r.setClickable(true);
        final TextView l = text(r, label, 17, TEXT, REGULAR);
        l.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        l.setSingleLine(true);                       // rows are one line high: a long label ends in an ellipsis
        l.setEllipsize(android.text.TextUtils.TruncateAt.END);
        final int valueColour = attention ? NEEDS : DIM;
        final TextView v = text(r, value, 16, valueColour, REGULAR);
        v.setSingleLine(true);
        v.setPadding(dp(12), 0, 0, 0);
        final GradientDrawable lit = round(Color.WHITE, 10);
        r.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View view, boolean has) {
                if (has && !building) focusKey = key;   // a rebuild keeps the highlight where it is
                view.setBackground(has ? lit : null);
                view.setElevation(has ? dp(8) : 0);
                l.setTextColor(has ? FOCUS_TEXT : TEXT);
                l.setTypeface(has ? MEDIUM : REGULAR);
                v.setTextColor(has && valueColour == DIM ? FOCUS_DIM : valueColour);
                // On the Preset app buttons page, light up that button on the remote.
                if (has) diagram.highlight(key.startsWith("button:")
                        ? Buttons.number(Integer.parseInt(key.substring(7))) : 0);
            }
        });
        r.setOnClickListener(new View.OnClickListener() { public void onClick(View view) {
            focusKey = key;
            if (action != null) action.run();
        }});
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT));
        lp.topMargin = dp(2);
        rows.addView(r, lp);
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
