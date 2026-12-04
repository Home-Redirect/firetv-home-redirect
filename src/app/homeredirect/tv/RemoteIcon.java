package app.homeredirect.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** A Fire TV remote button icon (Play/Pause or Back), drawn so it looks the same everywhere. */
final class RemoteIcon extends View {
    static final int PLAY_PAUSE = 0, BACK = 1;
    private final int kind;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    RemoteIcon(Context c, int kind, int colour) {
        super(c);
        this.kind = kind;
        fill.setColor(colour);
        line.setColor(colour);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), s = Math.min(w, h);
        float ox = (w - s) / 2, oy = (h - s) / 2;
        path.reset();
        if (kind == PLAY_PAUSE) {
            // Triangle, then two bars.
            path.moveTo(ox + s * 0.04f, oy + s * 0.18f);
            path.lineTo(ox + s * 0.46f, oy + s * 0.50f);
            path.lineTo(ox + s * 0.04f, oy + s * 0.82f);
            path.close();
            c.drawPath(path, fill);
            c.drawRect(ox + s * 0.58f, oy + s * 0.20f, ox + s * 0.70f, oy + s * 0.80f, fill);
            c.drawRect(ox + s * 0.84f, oy + s * 0.20f, ox + s * 0.96f, oy + s * 0.80f, fill);
        } else {
            // Curved arrow pointing back (left), like the remote's Back button.
            line.setStrokeWidth(s * 0.11f);
            float r = s * 0.27f, cx = ox + s * 0.62f, cy = oy + s * 0.52f;
            path.moveTo(ox + s * 0.20f, cy - r);
            path.lineTo(cx, cy - r);
            path.arcTo(new RectF(cx - r, cy - r, cx + r, cy + r), -90, 180, false);
            path.lineTo(ox + s * 0.42f, cy + r);
            c.drawPath(path, line);
            path.reset();
            float a = s * 0.17f;
            path.moveTo(ox + s * 0.20f + a, cy - r - a);
            path.lineTo(ox + s * 0.20f, cy - r);
            path.lineTo(ox + s * 0.20f + a, cy - r + a);
            c.drawPath(path, line);
        }
    }
}
