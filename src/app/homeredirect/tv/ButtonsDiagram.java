package app.homeredirect.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/**
 * The bottom of a Fire TV remote with its four preset app buttons numbered 1 to 4, for the
 * Preset app buttons page. The button whose row is highlighted lights up, as on Apple TV.
 */
final class ButtonsDiagram extends View {
    private final Paint body = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint key = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint num = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private int lit;                                    // 1 to 4, or 0 for none

    ButtonsDiagram(Context c) {
        super(c);
        num.setTextAlign(Paint.Align.CENTER);
        num.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    }

    /** Light up button n (1 to 4), or none with 0. */
    void highlight(int n) {
        if (n == lit) return;
        lit = n;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float bw = Math.min(w, h * 0.62f);              // the remote's width
        float left = (w - bw) / 2;
        // The remote's lower half: it fades in from the top, with a rounded bottom.
        body.setShader(new LinearGradient(0, 0, 0, h * 0.35f,
                Color.argb(0, 58, 58, 64), Color.rgb(58, 58, 64), Shader.TileMode.CLAMP));
        r.set(left, -bw, left + bw, h);
        c.drawRoundRect(r, bw * 0.42f, bw * 0.42f, body);

        // Four pill-shaped buttons in two rows, numbered left to right, top to bottom.
        float kw = bw * 0.34f, kh = bw * 0.17f, gapX = bw * 0.08f, gapY = bw * 0.10f;
        float top = h * 0.40f;
        num.setTextSize(kh * 0.62f);
        for (int i = 0; i < 4; i++) {
            float x = w / 2 + (i % 2 == 0 ? -gapX / 2 - kw : gapX / 2);
            float y = top + (i / 2) * (kh + gapY);
            r.set(x, y, x + kw, y + kh);
            boolean on = lit == i + 1;
            key.setColor(on ? Color.WHITE : Color.rgb(24, 24, 28));
            c.drawRoundRect(r, kh / 2, kh / 2, key);
            num.setColor(on ? Color.rgb(20, 20, 24) : Color.WHITE);
            c.drawText(String.valueOf(i + 1), r.centerX(), r.centerY() - (num.descent() + num.ascent()) / 2, num);
        }
    }
}
