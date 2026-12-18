package app.homeredirect.tv;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fire OS 6 (Android 7.1) stand-in for RedirectService. Fire OS 6 never runs other apps'
 * accessibility services, so neither instant Home nor the normal redirect can work there.
 * Instead this plain service:
 *  1. spots Amazon's home from the system log ("START ... category.HOME", needs READ_LOGS) and,
 *     with usage access (GET_USAGE_STATS, optional), from the screens that come to the front;
 *  2. puts a black cover over it (needs "draw over other apps");
 *  3. brings our own invisible screen (Bounce) forward with AppTask.moveToFront, which Android 7.1's
 *     5-second hold after Home doesn't stop, and that screen opens the launcher: an app in front
 *     may start activities during the hold.
 * Idea from Glass Pro Launcher (MIT), whose HomeKeeper does the same for its own screen.
 * Only on Android 7.1 and older, and it stands aside whenever the accessibility service does run.
 */
public class FireOs6 extends Service implements SharedPreferences.OnSharedPreferenceChangeListener {

    private static final String TAG = RedirectService.TAG;
    static final String EXTRA_PRIME = "prime";

    private static final long POLL = 250;               // usage events, while the screen is on
    private static final long LOOK_BACK = 15000;        // on start, screens this recent still count
    private static final long SETTLE = 350;             // after the log line, let Amazon's home come up
    private static final long RETRY_GAP = 1200;         // Amazon's home still in front: bounce again
    private static final long REVEAL = 350;             // after the launcher is in front
    private static final long COVER_LIMIT = 7000;       // longer than the 5-second hold
    private static final long APP_HANDOFF = 2500;
    private static final long BOOT_WINDOW = 180000;
    private static final Pattern START_LINE =
            Pattern.compile("START u\\d+ \\{.*category\\.HOME.*cmp=([\\w.]+)/.*from uid (\\d+)");
    // Fire OS screens that open Amazon's home as a Home press would (wake-up, start-up)
    private static final Set<String> SYSTEM_OPENERS = new HashSet<>(Arrays.asList(
            "com.amazon.ftv.profilepicker", "com.amazon.tv.consents", "com.amazon.tv.settings.v2",
            "com.amazon.tv.settings", "com.android.settings"));

    static volatile boolean running;
    private static FireOs6 self;                        // main thread only
    private static boolean wantLauncher;                // main thread only: Bounce should open it

    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private UsageStatsManager usage;

    private String target;
    private boolean usable;
    private Map<String, Set<String>> stockHomes = Collections.emptyMap();
    private boolean screenOn = true;

    private boolean redirecting;
    private long redirectStart, lastBounce, handoffUntil;
    private long handledUpTo;                           // wall clock: usage events read up to here
    private String lastPkg, lastCls;                    // newest screen to come to the front
    private int bounces;
    private long bouncedAt, restUntil;

    private FrameLayout cover;
    private LoaderView logo;
    private boolean coverShown;

    private volatile boolean logRunning;
    private volatile Process logProcess;

    /** Wanted here: Android 7.1 or older (Fire OS 6), once set up. */
    static boolean wanted(Context c) {
        return Build.VERSION.SDK_INT <= 25 && Repair.setUp(c);
    }

    /** Starts it where it's wanted. prime: also make our invisible screen ready (not mid-video). */
    static void start(Context c, boolean prime) {
        if (!wanted(c)) return;
        try {
            c.startService(new Intent(c, FireOs6.class).putExtra(EXTRA_PRIME, prime));
        } catch (RuntimeException e) {
            Log.w(TAG, "fire os 6: couldn't start", e);
        }
    }

    static boolean usageAccess(Context c) {
        AppOpsManager ops = (AppOpsManager) c.getSystemService(APP_OPS_SERVICE);
        return ops != null && ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), c.getPackageName()) == AppOpsManager.MODE_ALLOWED;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        usage = (UsageStatsManager) getSystemService("usagestats");
        running = true;
        self = this;
        handledUpTo = System.currentTimeMillis() - LOOK_BACK;
        Prefs.get(this).registerOnSharedPreferenceChangeListener(this);
        IntentFilter pf = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pf.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pf.addDataScheme("package");
        registerReceiver(packagesChanged, pf);
        IntentFilter sf = new IntentFilter(Intent.ACTION_SCREEN_ON);
        sf.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenChanged, sf);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        screenOn = pm == null || pm.isInteractive();
        reload();
        startLogWatcher();
        Log.i(TAG, "fire os 6: running; launcher=" + target + " built-in homes=" + stockHomes.keySet()
                + " systemLog=" + logRunning + " usageAccess=" + usageAccess(this)
                + " overlay=" + Settings.canDrawOverlays(this));
        if (screenOn) main.post(poll);
        main.postDelayed(startupCheck, 500);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra(EXTRA_PRIME, false)) main.postDelayed(prime, 1500);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        running = false;
        if (self == this) self = null;
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(this);
        try { unregisterReceiver(packagesChanged); } catch (Exception ignored) { }
        try { unregisterReceiver(screenChanged); } catch (Exception ignored) { }
        logRunning = false;
        Process p = logProcess;
        if (p != null) p.destroy();
        main.removeCallbacksAndMessages(null);
        removeCover();
        super.onDestroy();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences p, String key) { reload(); }

    private void reload() {
        target = Prefs.target(this);
        stockHomes = Launchers.stockHomes(this, target);
        usable = target != null && Prefs.enabled(this) && Launchers.openIntent(this, target) != null;
        if (!usable && redirecting) finish("switched off");
    }

    private final BroadcastReceiver packagesChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { reload(); }
    };

    private final BroadcastReceiver screenChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            screenOn = Intent.ACTION_SCREEN_ON.equals(i.getAction());
            main.removeCallbacks(poll);
            if (screenOn) main.post(poll);
            else if (redirecting) finish("screen off");
        }
    };

    /** On duty: set up, switched on, screen on, and the accessibility service isn't doing it. */
    private boolean onDuty() {
        return usable && screenOn && !RedirectService.accessibilityRunning();
    }

    private static boolean justBooted() {
        return SystemClock.elapsedRealtime() < BOOT_WINDOW;
    }

    private boolean systemOpener(int uid) {
        if (uid == 0 || uid == 1000) return true;
        String[] pkgs = getPackageManager().getPackagesForUid(uid);
        if (pkgs != null) for (String p : pkgs) if (SYSTEM_OPENERS.contains(p)) return true;
        return false;
    }

    private boolean isStockHome(String pkg, String cls) {
        Set<String> homes = pkg == null ? null : stockHomes.get(pkg);
        return homes != null && cls != null && homes.contains(cls);
    }

    // ------------------------------------------------------------------ detection

    private void startLogWatcher() {
        if (checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "fire os 6: READ_LOGS not granted, Home presses can't be seen");
            return;
        }
        logRunning = true;
        Thread t = new Thread(new Runnable() { @Override public void run() {
            while (logRunning) {
                long started = SystemClock.elapsedRealtime();
                try {
                    logProcess = Runtime.getRuntime().exec(new String[]{
                            "logcat", "-b", "system", "-b", "main", "-v", "brief", "-T", "1",
                            "ActivityManager:I", "ActivityTaskManager:I", "*:S"});
                    BufferedReader r = new BufferedReader(new InputStreamReader(logProcess.getInputStream()));
                    String line;
                    while (logRunning && (line = r.readLine()) != null) {
                        if (SystemClock.elapsedRealtime() - started < 800) continue;   // old backlog
                        Matcher m = START_LINE.matcher(line);
                        if (!m.find()) continue;
                        final String pkg = m.group(1);
                        final int uid = Integer.parseInt(m.group(2));
                        main.post(new Runnable() { @Override public void run() { onHomeStarting(pkg, uid); } });
                    }
                } catch (Exception ex) {
                    Log.w(TAG, "fire os 6: log watcher stopped", ex);
                } finally {
                    Process p = logProcess;
                    if (p != null) p.destroy();
                }
                if (logRunning) SystemClock.sleep(2000);
            }
        }}, "HomeRedirect6Log");
        t.setDaemon(true);
        t.start();
    }

    /** Fire OS is opening a home screen (from the system log). */
    private void onHomeStarting(String pkg, int uid) {
        if (!onDuty() || !stockHomes.containsKey(pkg)) return;
        if (!systemOpener(uid)) {
            handoffUntil = SystemClock.uptimeMillis() + APP_HANDOFF;
            Log.i(TAG, "fire os 6: built-in home opened by an app (uid " + uid + "), not redirecting");
            if (redirecting) finish("an app opened the built-in home");
            return;
        }
        handoffUntil = 0;
        bounces = 0;
        restUntil = 0;
        begin(uid == 0 || uid == 1000 ? "Home pressed" : "built-in home opened by Fire OS (uid " + uid + ")");
        main.removeCallbacks(bounceNow);
        main.postDelayed(bounceNow, SETTLE);
    }

    /** Every POLL ms while the screen is on, if usage access is allowed: what came to the front. */
    private final Runnable poll = new Runnable() { @Override public void run() {
        if (!screenOn) return;
        if (usage != null && usageAccess(FireOs6.this)) {
            try { readUsage(); } catch (Exception ex) { Log.w(TAG, "fire os 6: usage events", ex); }
            main.postDelayed(this, POLL);
        } else {
            main.postDelayed(this, 5000);       // look again now and then, in case it's allowed later
        }
    }};

    private void readUsage() {
        long now = System.currentTimeMillis();
        UsageEvents ev = usage.queryEvents(handledUpTo, now + 1000);
        UsageEvents.Event e = new UsageEvents.Event();
        String pkg = null, cls = null;
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            if (e.getEventType() != UsageEvents.Event.MOVE_TO_FOREGROUND) continue;
            // Android 7.1 lists an event a moment after its time stamp: carry on from the newest one
            handledUpTo = Math.max(handledUpTo, e.getTimeStamp() + 1);
            pkg = e.getPackageName();
            cls = e.getClassName();
        }
        if (pkg == null) return;
        lastPkg = pkg;
        lastCls = cls;
        onFront(pkg, cls);
    }

    private void onFront(String pkg, String cls) {
        if (pkg.equals(getPackageName())) return;               // our own screens
        if (pkg.equals(target)) {
            if (redirecting) arrived("launcher in front (usage events)");
            return;
        }
        if (isStockHome(pkg, cls)) {
            if (!onDuty() || SystemClock.uptimeMillis() < handoffUntil) return;
            if (!redirecting) {
                if (tugOfWar()) return;
                begin("built-in home in front");
                bounce("built-in home in front");
            } else if (lastBounce == 0 || SystemClock.uptimeMillis() - lastBounce > RETRY_GAP) {
                bounce("built-in home still in front");
            }
            return;
        }
        if (redirecting && !"com.android.systemui".equals(pkg)) finish("another app came up: " + pkg);
    }

    /** Amazon's home coming back again and again without a Home press: leave it for a minute. */
    private boolean tugOfWar() {
        long now = SystemClock.uptimeMillis();
        if (now < restUntil) return true;
        if (now - bouncedAt > 10000) bounces = 0;
        bouncedAt = now;
        if (++bounces > 3) {
            bounces = 0;
            restUntil = now + 60000;
            Log.i(TAG, "fire os 6: built-in home keeps coming back: leaving it for a minute");
            return true;
        }
        return false;
    }

    /** Just after boot, Amazon's home may have opened before this service ran. */
    private final Runnable startupCheck = new Runnable() { @Override public void run() {
        if (!justBooted() || !onDuty() || redirecting) return;
        if (usageAccess(FireOs6.this)) return;      // the first poll already covered the last 15 s
        new Thread(new Runnable() { @Override public void run() {
            String last = null;
            try {
                Process p = new ProcessBuilder("logcat", "-d", "-s", "ActivityManager:I").redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                for (String line; (line = r.readLine()) != null; ) if (line.contains("START u")) last = line;
                p.destroy();
            } catch (Exception e) {
                return;
            }
            Matcher m = last == null ? null : START_LINE.matcher(last);
            if (m == null || !m.find()) return;
            final String pkg = m.group(1);
            final int uid = Integer.parseInt(m.group(2));
            main.post(new Runnable() { @Override public void run() {
                if (!onDuty() || redirecting || !stockHomes.containsKey(pkg) || !systemOpener(uid)) return;
                begin("built-in home open at startup");
                bounce("startup");
            }});
        }}, "HomeRedirect6Startup").start();
    }};

    // ------------------------------------------------------------------ the redirect

    private void begin(String why) {
        if (!redirecting) {
            redirecting = true;
            redirectStart = SystemClock.uptimeMillis();
            lastBounce = 0;
            Log.i(TAG, "fire os 6: redirect: " + why);
        }
        main.removeCallbacks(reveal);
        showCover();
        main.removeCallbacks(coverLimit);
        main.postDelayed(coverLimit, COVER_LIMIT);
    }

    private final Runnable bounceNow = new Runnable() { @Override public void run() {
        if (redirecting) bounce("after Home");
    }};

    /** Bring our invisible screen forward; it opens the launcher (see Bounce, openLauncher). */
    private void bounce(String why) {
        wantLauncher = true;
        lastBounce = SystemClock.uptimeMillis();
        ActivityManager.AppTask task = bounceTask(this);
        if (task != null) {
            try {
                task.moveToFront();
                Log.i(TAG, "fire os 6: bringing our screen forward (" + why + ")");
                return;
            } catch (Exception ex) {
                Log.w(TAG, "fire os 6: couldn't bring our screen forward", ex);
            }
        }
        try {
            startActivity(new Intent(this, Bounce.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
            Log.i(TAG, "fire os 6: starting our screen (" + why + "; may be held for 5 s after Home)");
        } catch (Exception ex) {
            Log.w(TAG, "fire os 6: couldn't start our screen", ex);
            finish("couldn't start our screen");
        }
    }

    /** Our invisible screen's task, if Android still has it. */
    static ActivityManager.AppTask bounceTask(Context c) {
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(ACTIVITY_SERVICE);
            List<ActivityManager.AppTask> tasks = am.getAppTasks();
            ComponentName mine = new ComponentName(c, Bounce.class);
            for (ActivityManager.AppTask t : tasks) {
                ActivityManager.RecentTaskInfo info = t.getTaskInfo();
                ComponentName base = info == null || info.baseIntent == null ? null : info.baseIntent.getComponent();
                if (mine.equals(base)) return t;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Make our screen's task ready in advance, so the first Home press isn't held for 5 s. */
    private final Runnable prime = new Runnable() { @Override public void run() {
        if (redirecting || !onDuty() || bounceTask(FireOs6.this) != null) return;
        try {
            startActivity(new Intent(FireOs6.this, Bounce.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
            Log.i(TAG, "fire os 6: our screen made ready");
        } catch (Exception ex) {
            Log.w(TAG, "fire os 6: couldn't make our screen ready", ex);
        }
    }};

    /** Called by Bounce when it comes to the front. True if it opened the launcher. */
    static boolean openLauncher(Activity a) {
        FireOs6 s = self;
        if (!wantLauncher || s == null) return false;
        wantLauncher = false;
        Intent i = Launchers.openIntent(a, s.target);
        if (i == null) return false;
        try {
            a.startActivity(i);
            a.overridePendingTransition(0, 0);
            Log.i(TAG, "fire os 6: opening launcher from our screen, "
                    + (SystemClock.uptimeMillis() - s.redirectStart) + " ms after the redirect began");
            return true;
        } catch (Exception ex) {
            Log.w(TAG, "fire os 6: couldn't open the launcher", ex);
            return false;
        }
    }

    /** Called by Bounce once the launcher has covered it. */
    static void launcherShown() {
        FireOs6 s = self;
        if (s != null && s.redirecting) s.arrived("launcher covered our screen");
    }

    private void arrived(String why) {
        if (!redirecting) return;
        main.removeCallbacks(reveal);
        Log.i(TAG, "fire os 6: " + why + ", " + (SystemClock.uptimeMillis() - redirectStart) + " ms after the redirect began");
        main.postDelayed(reveal, REVEAL);
    }

    private final Runnable reveal = new Runnable() { @Override public void run() {
        if (lastPkg != null && isStockHome(lastPkg, lastCls) && usageAccess(FireOs6.this)) {
            bounce("built-in home back in front before the reveal");     // the cover stays
            return;
        }
        finish(null);
    }};

    private final Runnable coverLimit = new Runnable() { @Override public void run() {
        if (redirecting) finish("cover time limit reached");
    }};

    private void finish(String why) {
        if (why != null && redirecting) Log.i(TAG, "fire os 6: redirect ended: " + why);
        redirecting = false;
        wantLauncher = false;
        main.removeCallbacks(bounceNow);
        main.removeCallbacks(reveal);
        main.removeCallbacks(coverLimit);
        removeCover();
    }

    // ------------------------------------------------------------------ cover

    @SuppressWarnings("deprecation")
    private void showCover() {
        if (coverShown || wm == null || !Settings.canDrawOverlays(this)) return;
        try {
            if (cover == null) {
                cover = new FrameLayout(this);
                cover.setBackgroundColor(Color.BLACK);
                float dp = getResources().getDisplayMetrics().density;
                logo = new LoaderView(this);
                cover.addView(logo, new FrameLayout.LayoutParams((int) (104 * dp), (int) (104 * dp), Gravity.CENTER));
            }
            logo.animate().cancel();
            logo.setVisibility(View.INVISIBLE);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE);
            lp.windowAnimations = 0;
            wm.addView(cover, lp);
            coverShown = true;
            main.postDelayed(showLoader, 250);
        } catch (Exception ex) {
            Log.w(TAG, "fire os 6: could not show cover", ex);
        }
    }

    private final Runnable showLoader = new Runnable() { @Override public void run() {
        if (!coverShown) return;
        logo.restart();
        logo.setAlpha(0f);
        logo.setVisibility(View.VISIBLE);
        logo.animate().alpha(1f).setDuration(200).start();
    }};

    private void removeCover() {
        main.removeCallbacks(showLoader);
        if (!coverShown) return;
        try {
            wm.removeViewImmediate(cover);
        } catch (Exception ignored) {
        }
        coverShown = false;
    }
}
