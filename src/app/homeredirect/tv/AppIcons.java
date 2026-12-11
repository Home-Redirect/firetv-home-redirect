package app.homeredirect.tv;

import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ReplacementSpan;

/**
 * App icons beside the names in a list to choose from. Each is part of the name's text, so the list
 * keeps Fire TV's own look. They're loaded in the background and appear as they're ready: there can be
 * dozens, and loading them first would hold up the list. Choices that aren't apps get icons drawn here,
 * and so do apps without one of their own (some of Amazon's).
 */
final class AppIcons {
    private final Context c;
    private final String[] pkgs;                        // an app, one of Buttons' choices, or null for Default
    private final Icon[] icons;
    private final int size, gap;

    AppIcons(Context c, String[] pkgs) {
        this.c = c;
        this.pkgs = pkgs;
        float d = c.getResources().getDisplayMetrics().density;
        size = Math.round(26 * d);
        gap = Math.round(12 * d);
        icons = new Icon[pkgs.length];
        for (int i = 0; i < icons.length; i++) icons[i] = new Icon();
    }

    /** The name with room for its icon in front. */
    CharSequence beside(int i, String name) {
        SpannableString s = new SpannableString(" " + name);
        s.setSpan(icons[i], 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    /** Fill them in, from the top of the list down, for as long as it's open. */
    void load(final AlertDialog list) {
        new Thread(new Runnable() { @Override public void run() {
            for (int i = 0; i < pkgs.length && list.isShowing(); i++) {
                icons[i].bitmap = pkgs[i] == null || Buttons.special(pkgs[i]) ? drawn(pkgs[i]) : bitmap(pkgs[i]);
                if (i % 8 != 7 && i != pkgs.length - 1) continue;       // a screenful or so at a time
                list.getListView().post(new Runnable() { @Override public void run() {
                    list.getListView().invalidateViews();
                }});
            }
        }}, "HomeRedirectIcons").start();
    }

    private Bitmap bitmap(String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            ApplicationInfo app = pm.getApplicationInfo(pkg, 0);
            if (app.icon == 0 && (app.banner == 0 || known(pkg))) return drawn(pkg);
            Drawable d = app.icon != 0 ? app.loadIcon(pm) : app.loadBanner(pm);
            Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            int w = d.getIntrinsicWidth(), h = d.getIntrinsicHeight(), most = Math.max(w, h);
            if (w <= 0 || h <= 0) w = h = most = 1;
            w = size * w / most;                        // some apps' icons are wide: keep their shape
            h = size * h / most;
            d.setBounds((size - w) / 2, (size - h) / 2, (size + w) / 2, (size + h) / 2);
            d.draw(new Canvas(b));
            return b;
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ our own, on a grid of 100 by 100

    /** A rounded tile to draw on. */
    private Canvas tile(Bitmap b, int colour) {
        Canvas k = new Canvas(b);
        k.scale(size / 100f, size / 100f);
        k.drawRoundRect(0, 0, 100, 100, 24, 24, fill(colour));
        return k;
    }

    private static Paint fill(int colour) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(colour);
        return p;
    }

    // Amazon's apps that come without an icon.
    private static final String PHOTOS = "com.amazon.bueller.photos", AMBIENT = "com.amazon.tv.ftvambient",
            PROFILES = "com.amazon.ftv.profilepicker", SETTINGS = "com.amazon.whasettings";

    private static boolean known(String pkg) {
        return PHOTOS.equals(pkg) || AMBIENT.equals(pkg) || PROFILES.equals(pkg) || SETTINGS.equals(pkg);
    }

    /** The picture for one of Buttons' choices, an app's package, or null: Default. */
    private Bitmap drawn(String choice) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Paint white = fill(Color.WHITE);
        if (Buttons.SCREENSAVER.equals(choice)) {               // a moon and two stars
            Canvas k = tile(b, Color.rgb(88, 86, 214));
            Path moon = new Path(), bite = new Path();
            moon.addCircle(46, 54, 28, Path.Direction.CW);
            bite.addCircle(60, 43, 24, Path.Direction.CW);
            moon.op(bite, Path.Op.DIFFERENCE);
            k.drawPath(moon, white);
            k.drawCircle(64, 36, 6, white);
            k.drawCircle(78, 54, 4, white);
        } else if (Buttons.AMAZON_HOME.equals(choice)) {        // a house with a door
            Canvas k = tile(b, Color.rgb(255, 149, 0));
            Path house = new Path();
            house.moveTo(50, 20);
            house.lineTo(82, 48);
            house.lineTo(73, 48);
            house.lineTo(73, 78);
            house.lineTo(58, 78);
            house.lineTo(58, 58);
            house.lineTo(42, 58);
            house.lineTo(42, 78);
            house.lineTo(27, 78);
            house.lineTo(27, 48);
            house.lineTo(18, 48);
            house.close();
            k.drawPath(house, white);
        } else if (PHOTOS.equals(choice)) {                     // a picture: hills and the sun
            Canvas k = tile(b, Color.rgb(48, 176, 100));
            k.drawRoundRect(18, 24, 82, 76, 9, 9, white);
            Paint green = fill(Color.rgb(48, 176, 100));
            k.drawCircle(66, 39, 6, green);
            Path hills = new Path();
            hills.moveTo(25, 69);
            hills.lineTo(43, 43);
            hills.lineTo(54, 59);
            hills.lineTo(61, 51);
            hills.lineTo(75, 69);
            hills.close();
            k.drawPath(hills, green);
        } else if (AMBIENT.equals(choice)) {                    // the sun coming up over water
            Canvas k = tile(b, Color.rgb(0, 137, 160));
            k.drawArc(28, 30, 72, 74, 180, 180, true, white);
            for (int ray = -60; ray <= 60; ray += 40) {
                k.save();
                k.rotate(ray, 50, 52);
                k.drawRoundRect(47, 14, 53, 25, 3, 3, white);
                k.restore();
            }
            k.drawRoundRect(18, 59, 82, 65, 3, 3, white);
            k.drawRoundRect(30, 72, 70, 78, 3, 3, white);
        } else if (PROFILES.equals(choice)) {                   // a person
            Canvas k = tile(b, Color.rgb(175, 82, 222));
            k.drawCircle(50, 36, 16, white);
            k.drawArc(22, 57, 78, 109, 180, 180, true, white);
        } else if (SETTINGS.equals(choice)) {                   // sliders
            int blue = Color.rgb(10, 110, 220);
            Canvas k = tile(b, blue);
            int[] knobs = { 64, 36, 58 };
            for (int i = 0; i < knobs.length; i++) {
                int y = 30 + 20 * i;
                k.drawRoundRect(20, y - 3, 80, y + 3, 3, 3, white);
                k.drawCircle(knobs[i], y, 11, fill(blue));
                k.drawCircle(knobs[i], y, 8, white);
            }
        } else if (choice != null) {                            // any other app: four squares, in its own colour
            int[] colours = { Color.rgb(200, 60, 80), Color.rgb(60, 130, 90), Color.rgb(150, 100, 60),
                    Color.rgb(70, 100, 180), Color.rgb(140, 70, 150), Color.rgb(50, 130, 140) };
            Canvas k = tile(b, colours[(choice.hashCode() & 0x7fffffff) % colours.length]);
            for (int x = 24; x <= 54; x += 30) {
                for (int y = 24; y <= 54; y += 30) k.drawRoundRect(x, y, x + 22, y + 22, 6, 6, white);
            }
        } else {                                                // Default: the remote
            int grey = Color.rgb(99, 99, 110);
            Canvas k = tile(b, grey);
            k.drawRoundRect(34, 14, 66, 86, 13, 13, white);
            k.drawCircle(50, 34, 11, fill(grey));
            k.drawCircle(50, 34, 4.5f, white);
            for (int y = 56; y <= 70; y += 14) {
                k.drawCircle(43, y, 4.5f, fill(grey));
                k.drawCircle(57, y, 4.5f, fill(grey));
            }
        }
        return b;
    }

    private final class Icon extends ReplacementSpan {
        volatile Bitmap bitmap;

        @Override
        public int getSize(Paint p, CharSequence t, int start, int end, Paint.FontMetricsInt fm) {
            if (fm != null) p.getFontMetricsInt(fm);    // rows stay as high as without icons
            return size + gap;
        }

        @Override
        public void draw(Canvas canvas, CharSequence t, int start, int end, float x, int top, int y, int bottom, Paint p) {
            Bitmap b = bitmap;
            if (b != null) canvas.drawBitmap(b, x, (top + bottom - size) / 2f, null);
        }
    }
}
