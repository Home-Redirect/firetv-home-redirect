package app.homeredirect.tv;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.Resources;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.SoundPool;
import android.util.Log;

/**
 * Home sound (off unless switched on): Amazon's home screen plays a short sound when Home is pressed,
 * which goes missing with instant Home, because that screen never opens. This plays the same one,
 * read from Amazon's own app on the TV (it isn't part of Home Redirect), or Fire OS's standard
 * click if it isn't there. Loaded ahead, so it doesn't hold Home up. Main thread only.
 */
final class HomeSound {
    private static final String AMAZON = "com.amazon.tv.launcher", NAME = "ftv_system_nav_home_01";

    private static SoundPool pool;
    private static int sound;               // 0 until loaded, or when Amazon's sound can't be used
    private static boolean on;

    private HomeSound() {}

    /** From the redirect service, whenever a setting changes: get ready, or let go of the sound. */
    static void set(Context c, boolean wanted) {
        if (wanted == on) return;
        on = wanted;
        if (!wanted) {
            if (pool != null) pool.release();
            pool = null;
            sound = 0;
            return;
        }
        try {
            Resources r = c.createPackageContext(AMAZON, 0).getResources();
            int id = r.getIdentifier(NAME, "raw", AMAZON);
            if (id == 0) throw new Resources.NotFoundException(NAME);
            AssetFileDescriptor f = r.openRawResourceFd(id);
            final SoundPool p = new SoundPool.Builder().setMaxStreams(2).setAudioAttributes(
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
            pool = p;
            p.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
                @Override public void onLoadComplete(SoundPool from, int id, int status) {
                    if (from != pool) return;       // switched off meanwhile
                    if (status == 0) sound = id;
                    Log.i(RedirectService.TAG, "Home sound: " + (status == 0 ? "ready" : "couldn't load, " + status));
                }
            });
            p.load(f, 1);
            f.close();
        } catch (Exception e) {
            Log.i(RedirectService.TAG, "Home sound: using the standard click (" + e + ")");
        }
    }

    static void play(Context c) {
        if (!on) return;
        if (pool != null && sound != 0) {
            pool.play(sound, 1f, 1f, 1, 0, 1f);
            return;
        }
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) am.playSoundEffect(AudioManager.FX_KEY_CLICK, 0.5f);
    }
}
