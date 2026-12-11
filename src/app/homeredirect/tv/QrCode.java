package app.homeredirect.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/** A QR code for a phone to scan: most Fire TVs have no handy web browser. Drawn here, no web request. */
final class QrCode extends View {
    /** What the codes below say, without the https:// in front. If one changes, its code has to as well. */
    static final String TIP = "ko-fi.com/homeredirect";
    static final String ISSUES = "github.com/Home-Redirect/firetv-home-redirect/issues";
    private static final int MARGIN = 4;               // the white edge scanners need, in squares
    /** One number per line of the code, leftmost square in the highest bit. As many lines as squares along. */
    private static final long[] TIP_LINES = {
            0x1fdbe37f, 0x10579041, 0x1749135d, 0x175a685d, 0x17495a5d, 0x1040b741,
            0x1fd5557f, 0x00163c00, 0x16e0ac4b, 0x14b8e7f1, 0x074d9c76, 0x138a11e1,
            0x045e6a8c, 0x1a2b5247, 0x0bdcb2a7, 0x089350e2, 0x17ce77ba, 0x0c8c550e,
            0x12eafda4, 0x0625cad4, 0x0946ddfc, 0x001a351f, 0x1fd56f5a, 0x1051e718,
            0x174c09f5, 0x17500bba, 0x17541925, 0x104e716a, 0x1fd057f2};
    private static final long[] ISSUES_LINES = {
            0x1fc85727fL, 0x105bb1941L, 0x174e71c5dL, 0x175a2e55dL, 0x17459fe5dL, 0x1054f1041L,
            0x1fd55557fL, 0x0001b3800L, 0x1f7d7a5aaL, 0x1b3813a47L, 0x0c7b3cd3aL, 0x1f2e44fd4L,
            0x0dda3a4b8L, 0x0815d7863L, 0x0a50f10f2L, 0x1e9981ce4L, 0x0b757a7b2L, 0x05b416f4bL,
            0x156330ccaL, 0x183267884L, 0x18f209112L, 0x1121df24bL, 0x14c4f44eaL, 0x123191cfcL,
            0x177d497f1L, 0x00140391dL, 0x1fd72d75aL, 0x104e75b1cL, 0x175a385f3L, 0x1755d72b3L,
            0x1750f0a0cL, 0x105182c6cL, 0x1fd96970aL};
    private final Paint dark = new Paint();
    private final long[] lines;

    private QrCode(Context c, String address, long[] lines) {
        super(c);
        this.lines = lines;
        dark.setColor(Color.BLACK);
        setContentDescription("QR code for " + address);
    }

    static QrCode tip(Context c) { return new QrCode(c, TIP, TIP_LINES); }
    static QrCode issues(Context c) { return new QrCode(c, ISSUES, ISSUES_LINES); }

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(Color.WHITE);
        // Whole pixels per square, so there are no blurred edges or gaps.
        int size = lines.length;
        int s = Math.min(getWidth(), getHeight()) / (size + 2 * MARGIN);
        int left = (getWidth() - s * size) / 2, top = (getHeight() - s * size) / 2;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if ((lines[y] >> (size - 1 - x) & 1) == 0) continue;
                c.drawRect(left + x * s, top + y * s, left + (x + 1) * s, top + (y + 1) * s, dark);
            }
        }
    }
}
