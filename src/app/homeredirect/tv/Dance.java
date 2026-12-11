package app.homeredirect.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewOutlineProvider;

/**
 * The Easter egg: the old cheat code on the settings screen (up up down down left right left right,
 * then Select, as Fire TV remotes have no B and A) and the two houses in the logo do a little dance.
 * Sits over the app icon, drawn to match it. The tune is our own, made here, not a recording.
 */
final class Dance extends View {
    private static final int[] CODE = { KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT };

    // The tune, one number per half beat: MIDI notes, 0 = carry on with the last one.
    private static final int[] LEAD = { 76, 79, 84, 79, 81, 77, 81, 84, 83, 79, 74, 79, 84, 88, 91, 96, 0, 0 };
    private static final int[] BASS = { 48, 55, 48, 55, 53, 60, 53, 60, 55, 62, 55, 62, 48, 55, 60, 48, 0, 0 };
    private static final int RATE = 22050;
    private static final int STEP = 180;                                // ms per half beat
    private static final float LENGTH = STEP * LEAD.length;

    private final Paint back = new Paint(), line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path top = new Path(), bottom = new Path();
    private final int[] pressed = new int[CODE.length];                 // the latest presses, oldest first
    private boolean swallowUp;
    private AudioTrack track;
    private AudioTrack quiet;                                           // see wake()
    private long quietAt;
    private boolean playing;
    private long start;                                                 // uptime; 0 while the tune is being made

    Dance(Context c, final float radius) {
        super(c);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius); }
        });
        setClipToOutline(true);
        setVisibility(INVISIBLE);
    }

    /** Every key on the main list comes by here first. True if it was the end of the code: nothing else gets it. */
    boolean key(KeyEvent e) {
        int code = e.getKeyCode();
        boolean select = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
        if (e.getAction() == KeyEvent.ACTION_UP) {
            boolean ours = select && swallowUp;
            if (select) swallowUp = false;
            return ours;
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (e.getRepeatCount() > 0) return select && swallowUp;
        if (select && java.util.Arrays.equals(pressed, CODE)) {
            java.util.Arrays.fill(pressed, 0);
            swallowUp = true;
            play();
            return true;
        }
        System.arraycopy(pressed, 1, pressed, 0, pressed.length - 1);
        pressed[pressed.length - 1] = code;
        // Up twice could be the start of it: have the sound ready by the end.
        if (code == CODE[1] && pressed[pressed.length - 2] == CODE[0]) wake();
        return false;
    }

    private static final long WAKE_MS = 3000, GIVE_UP_MS = 10000;

    /**
     * After a silence, the TV or soundbar takes a couple of seconds to notice there's sound again, and
     * most of the tune was lost. So play something far too quiet to hear for that long first.
     */
    private void wake() {
        removeCallbacks(hush);
        postDelayed(hush, GIVE_UP_MS);
        if (quiet != null) return;
        short[] pcm = new short[RATE / 2];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (i / 32 % 2);   // not quite nothing
        quiet = sound(pcm, true);
        quietAt = SystemClock.uptimeMillis();
    }

    private final Runnable hush = new Runnable() { @Override public void run() {
        if (quiet != null) quiet.release();
        quiet = null;
    }};

    private void play() {
        if (playing) return;
        playing = true;
        start = 0;
        wake();
        Log.i(RedirectService.TAG, "the houses are dancing");
        new Thread(new Runnable() { @Override public void run() {
            final AudioTrack t = tune();
            long ready = quiet == null ? 0 : quietAt + WAKE_MS - SystemClock.uptimeMillis();
            postDelayed(new Runnable() { @Override public void run() {
                if (!playing || track != null) {                        // stopped meanwhile
                    if (t != null) t.release();
                    return;
                }
                track = t;
                if (t != null) t.play();                                // no sound: dance anyway
                start = SystemClock.uptimeMillis();
                setVisibility(VISIBLE);
                invalidate();
            }}, Math.max(0, ready));
        }}, "HomeRedirectDance").start();
    }

    /** Stop and let go of the sound: the dance is over, or the screen is closing. */
    void stop() {
        playing = false;
        setVisibility(INVISIBLE);
        if (track != null) track.release();
        track = null;
        removeCallbacks(hush);
        hush.run();
    }

    // ------------------------------------------------------------------ the tune

    private static AudioTrack tune() {
        int step = RATE * STEP / 1000;
        short[] pcm = new short[step * LEAD.length];
        voice(pcm, step, LEAD, true, 0.13);
        voice(pcm, step, BASS, false, 0.22);
        return sound(pcm, false);
    }

    /** A sound ready to play, or already playing round and round; null if this TV won't have it. */
    private static AudioTrack sound(short[] pcm, boolean loop) {
        try {
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.length * 2).build();
            t.write(pcm, 0, pcm.length);
            if (loop) {
                t.setLoopPoints(0, pcm.length, -1);
                t.play();
            }
            return t;
        } catch (Exception e) {
            Log.i(RedirectService.TAG, "no tune: " + e);
            return null;
        }
    }

    /** Adds one voice, as an old games console would play it: square for the tune, triangle for the bass. */
    private static void voice(short[] pcm, int step, int[] notes, boolean square, double volume) {
        double phase = 0, hz = 0;
        int since = 0;
        for (int i = 0; i < pcm.length; i++) {
            if (i % step == 0 && notes[i / step] != 0) {
                hz = 440 * Math.pow(2, (notes[i / step] - 69) / 12.0);
                since = 0;
            }
            phase = (phase + hz / RATE) % 1;
            double wave = square ? (phase < 0.5 ? 1 : -1) : 4 * Math.abs(phase - 0.5) - 1;
            double seconds = since++ / (double) RATE;
            double loud = Math.min(1, seconds / 0.004) * Math.exp(-seconds * 4)       // a soft start, then fades
                    * Math.min(1, (pcm.length - i) / (RATE * 0.02));                  // no click at the end
            pcm[i] += (short) (32767 * volume * wave * loud);
        }
    }

    // ------------------------------------------------------------------ the dance

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        // The icon's own background: lit from the top left.
        back.setShader(new RadialGradient(w * 0.25f, h * 0.02f, w * 1.2f,
                new int[] { Color.rgb(118, 121, 137), Color.rgb(90, 94, 108), Color.rgb(58, 60, 71), Color.rgb(30, 31, 40) },
                new float[] { 0, 0.21f, 0.45f, 1 }, Shader.TileMode.CLAMP));
        line.setStrokeWidth(LoaderView.STROKE * w);
        LoaderView.houses(top, bottom, 0, 0, w);                        // around 0,0, so turning is easy
    }

    @Override
    protected void onDraw(Canvas c) {
        float t = SystemClock.uptimeMillis() - start;
        if (!playing || start == 0) return;
        if (t >= LENGTH) {
            post(new Runnable() { @Override public void run() { stop(); } });
            t = LENGTH;                                                 // the last frame looks like the icon
        }
        float w = getWidth(), beat = t / (2 * STEP), beats = LENGTH / (2 * STEP);
        // Eases in and out, so it starts and ends exactly as the icon.
        float in = smooth(Math.min(1, Math.min(beat, beats - beat) / 0.6f));
        float sway = (float) Math.sin(Math.PI * beat) * in;             // left on one beat, right on the next
        float hop = (float) Math.abs(Math.sin(Math.PI * beat)) * in;
        float turn = 360 * smooth(Math.max(0, Math.min(1, (beat - 5.8f) / 2)));   // one spin to finish

        c.drawRect(0, 0, w, getHeight(), back);
        c.save();
        c.translate(w / 2, getHeight() / 2f);
        c.rotate(turn);
        c.scale(1 - 0.24f * in, 1 - 0.24f * in);
        house(c, top, LoaderView.TOP, sway, -hop, w);
        house(c, bottom, LoaderView.BOTTOM, -sway, hop, w);             // its opposite
        c.restore();
        if (t < LENGTH) postInvalidateOnAnimation();
    }

    private void house(Canvas c, Path house, int colour, float sway, float hop, float w) {
        c.save();
        c.translate(sway * 0.09f * w, hop * 0.08f * w);
        c.rotate(sway * 13, 0, (hop <= 0 ? -1 : 1) * 0.05f * w);        // leans from its floor
        line.setColor(colour);
        c.drawPath(house, line);
        c.restore();
    }

    private static float smooth(float x) { return x * x * (3 - 2 * x); }
}
