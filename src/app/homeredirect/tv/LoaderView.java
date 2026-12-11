package app.homeredirect.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.View;

/**
 * The loading animation shown on the black cover: the app logo (two houses, back to back)
 * gently breathing, with the gap between the houses opening and closing.
 */
final class LoaderView extends View {

    // Logo geometry in units of its drawing scale (matches the app icon).
    private static final float K = 0.33f;        // half-width of a house
    private static final float ROOF = 0.44f;     // roof height, in half-widths
    private static final float WALL = 0.70f;     // wall position, in half-widths
    private static final float FLOOR = 0.60f;    // floor depth below the eaves, in half-widths
    private static final float GAP = 0.10f;      // gap between the two floors
    static final float STROKE = 0.046f;
    private static final float OPEN = 0.06f;     // how far each house moves out at full breath
    private static final long BREATH_MS = 1600;

    static final int TOP = Color.rgb(200, 206, 222);
    static final int BOTTOM = Color.rgb(10, 132, 255);

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path top = new Path();
    private final Path bottom = new Path();
    private long start;

    LoaderView(Context c) {
        super(c);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    /** Start the breath from the beginning (houses together) each time it's shown. */
    void restart() {
        start = SystemClock.uptimeMillis();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        float u = Math.min(w, h);                  // logo + breath + stroke fit in 1 unit
        float cx = w / 2f, cy = h / 2f;
        paint.setStrokeWidth(STROKE * u);
        houses(top, bottom, cx, cy, u);
    }

    /** Both houses as in the logo, around (cx, cy), in a square with sides of u. */
    static void houses(Path top, Path bottom, float cx, float cy, float u) {
        house(top, cx, cy + (-GAP / 2 - FLOOR * K) * u, 1, u);
        house(bottom, cx, cy + (GAP / 2 + FLOOR * K) * u, -1, u);
    }

    /** One house outline, eaves at (cx, eaveY); dir 1 points up, -1 points down. */
    private static void house(Path p, float cx, float eaveY, int dir, float u) {
        float k = K * u, wallTop = -ROOF * k * (1 - WALL);
        p.reset();
        p.moveTo(cx - k, eaveY);                                  // roof
        p.lineTo(cx, eaveY - dir * ROOF * k);
        p.lineTo(cx + k, eaveY);
        p.moveTo(cx - WALL * k, eaveY + dir * wallTop);           // walls and floor
        p.lineTo(cx - WALL * k, eaveY + dir * FLOOR * k);
        p.lineTo(cx + WALL * k, eaveY + dir * FLOOR * k);
        p.lineTo(cx + WALL * k, eaveY + dir * wallTop);
    }

    @Override
    protected void onDraw(Canvas c) {
        long t = (SystemClock.uptimeMillis() - start) % BREATH_MS;
        float b = 0.5f - 0.5f * (float) Math.cos(2 * Math.PI * t / BREATH_MS);   // 0 -> 1 -> 0
        float shift = OPEN * b * Math.min(getWidth(), getHeight());
        int alpha = Math.round(255 * (0.65f + 0.35f * b));

        c.save();
        c.translate(0, -shift);
        paint.setColor(TOP);
        paint.setAlpha(alpha);
        c.drawPath(top, paint);
        c.translate(0, 2 * shift);
        paint.setColor(BOTTOM);
        paint.setAlpha(alpha);
        c.drawPath(bottom, paint);
        c.restore();

        if (getVisibility() == VISIBLE && isAttachedToWindow()) postInvalidateOnAnimation();
    }
}
