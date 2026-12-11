package app.homeredirect.tv;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Everything to do with finding home-screen apps and opening the chosen one. */
final class Launchers {
    private Launchers() {}

    /** Every app that registers itself as a home screen (package -> its home activity class). */
    static Map<String, Set<String>> homeActivities(Context c) {
        Map<String, Set<String>> out = new HashMap<>();
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        for (ResolveInfo ri : c.getPackageManager().queryIntentActivities(home, 0)) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            Set<String> s = out.get(pkg);
            if (s == null) { s = new HashSet<>(); out.put(pkg, s); }
            s.add(ri.activityInfo.name);
        }
        return out;
    }

    /**
     * The built-in home screen(s) to redirect away from: every home app except the chosen
     * launcher, this app, and system Settings (Fire OS's Settings also registers as a home).
     */
    static Map<String, Set<String>> stockHomes(Context c, String target) {
        Map<String, Set<String>> all = homeActivities(c);
        Map<String, Set<String>> out = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : all.entrySet()) {
            String pkg = e.getKey();
            if (pkg.equals(target) || pkg.equals(c.getPackageName())) continue;
            if (pkg.toLowerCase().contains("setting")) continue;
            out.put(pkg, e.getValue());
        }
        return out;
    }

    /**
     * Packages the user can pick as their launcher: every home app that isn't built in.
     * Built in means a system app, not a package name: LeanBackOnFire, for one, is a
     * launcher you install yourself but is called com.amazon.tv.leanbacklauncher.
     */
    static List<String> choices(Context c) {
        List<String> out = new ArrayList<>();
        for (String pkg : homeActivities(c).keySet()) {
            if (pkg.equals(c.getPackageName()) || pkg.toLowerCase().contains("setting")) continue;
            if (isBuiltIn(c, pkg)) continue;
            out.add(pkg);
        }
        return out;
    }

    /** Is this app part of the TV's own software (installed with it, even if updated since)? */
    static boolean isBuiltIn(Context c, String pkg) {
        try {
            int flags = c.getPackageManager().getApplicationInfo(pkg, 0).flags;
            return (flags & (android.content.pm.ApplicationInfo.FLAG_SYSTEM
                    | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return true;
        }
    }

    /**
     * The launcher's own accessibility service, if it has one. Launchers use it for extra
     * features such as an app switcher or a dock, but Fire OS hides it from its menus.
     */
    static ComponentName accessibilityService(Context c, String pkg) {
        if (pkg == null) return null;
        Intent i = new Intent("android.accessibilityservice.AccessibilityService").setPackage(pkg);
        List<ResolveInfo> found = c.getPackageManager().queryIntentServices(i, 0);
        if (found == null || found.isEmpty() || found.get(0).serviceInfo == null) return null;
        return new ComponentName(pkg, found.get(0).serviceInfo.name);
    }

    static CharSequence label(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
        } catch (Exception e) {
            return pkg;
        }
    }

    /** How to open the chosen launcher: its home screen if it has one, else its normal entry. */
    static Intent openIntent(Context c, String pkg) {
        if (pkg == null) return null;
        PackageManager pm = c.getPackageManager();
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(pkg);
        ResolveInfo ri = pm.resolveActivity(home, 0);
        Intent i;
        if (ri != null && ri.activityInfo != null) {
            i = home.setClassName(pkg, ri.activityInfo.name);
        } else {
            i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        }
        if (i == null) return null;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        return i;
    }

    /** How to open the TV's own home screen, or null if there isn't one. */
    static Intent builtInHome(Context c) {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        // highest priority first, so Amazon's launcher comes before its other home activities
        for (ResolveInfo ri : c.getPackageManager().queryIntentActivities(home, 0)) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg.toLowerCase().contains("setting") || !isBuiltIn(c, pkg)) continue;
            return home.setClassName(pkg, ri.activityInfo.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        return null;
    }

    static final String APPSTORE = "com.amazon.venezia";

    /**
     * The Appstore itself. Its normal entry only jumps to Amazon's home screen, which the redirect
     * then leaves. Null if this TV's Appstore doesn't have this screen, or won't let us open it.
     */
    private static Intent appstoreIntent(Context c) {
        Intent i = new Intent("com.amazon.venezia.ade.FIND_LAUNCH").setPackage(APPSTORE);
        ResolveInfo ri = c.getPackageManager().resolveActivity(i, 0);
        if (ri == null || ri.activityInfo == null || !ri.activityInfo.exported) return null;
        String needs = ri.activityInfo.permission;
        if (needs != null && c.checkSelfPermission(needs) != PackageManager.PERMISSION_GRANTED) return null;
        return i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static final String SMART_HOME_APP = "com.amazon.smarthomemapviewapp";

    /** The card Fire TV's quick menu opens for Smart home, over what's on screen. Null if this TV doesn't have it. */
    static Intent smartHomeCard(Context c) {
        Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("com.amazon.smarthomemapviewapp://"
                + "smarthomedashboard?source=quickSettings&ingressType=smartHome"))
                .setPackage(SMART_HOME_APP);
        ResolveInfo ri = c.getPackageManager().resolveActivity(i, 0);
        if (ri == null || ri.activityInfo == null || !ri.activityInfo.exported) return null;
        return i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    /** How to open an app the normal way (as from the apps list), or null if it can't be. */
    static Intent appIntent(Context c, String pkg) {
        if (pkg == null) return null;
        if (APPSTORE.equals(pkg)) {
            Intent store = appstoreIntent(c);
            if (store != null) return store;
        }
        PackageManager pm = c.getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) return null;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return i;
    }

    /** Apps that can be opened from the apps list (not this one), sorted by name. */
    static List<String> apps(final Context c) {
        PackageManager pm = c.getPackageManager();
        Set<String> seen = new HashSet<>();
        String[] cats = { Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER };
        for (String cat : cats) {
            for (ResolveInfo ri : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(cat), 0)) {
                if (ri.activityInfo != null) seen.add(ri.activityInfo.packageName);
            }
        }
        seen.remove(c.getPackageName());
        List<String> out = new ArrayList<>(seen);
        final Map<String, String> names = new HashMap<>();
        for (String p : out) names.put(p, label(c, p).toString());
        java.util.Collections.sort(out, new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) { return names.get(a).compareToIgnoreCase(names.get(b)); }
        });
        return out;
    }
}
