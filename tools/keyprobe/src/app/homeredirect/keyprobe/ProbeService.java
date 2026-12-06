package app.homeredirect.keyprobe;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

/**
 * Test tool, not part of Home Redirect. Answers one question: on this Fire TV, does the
 * remote's Home button reach an accessibility service's onKeyEvent at all?
 *
 * Every key press that reaches the service is logged (tag HomeKeyProbe) and passed on
 * unchanged. Home also shows a toast, so the answer is visible without a computer.
 *
 * Second test, off by default: with "eat Home" on, the service returns true for Home,
 * which should stop Fire OS acting on it. Switch with
 *   adb shell am broadcast -p app.homeredirect.keyprobe -a app.homeredirect.keyprobe.EAT_HOME --ez on true
 */
public class ProbeService extends AccessibilityService {

    static final String TAG = "HomeKeyProbe";
    static final String ACTION_EAT_HOME = "app.homeredirect.keyprobe.EAT_HOME";

    private boolean eatHome;
    private long lastHomeDown;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            eatHome = i.getBooleanExtra("on", false);
            Log.i(TAG, "eat Home is now " + (eatHome ? "ON (Home will be swallowed)" : "OFF"));
            toast("Eat Home: " + (eatHome ? "on" : "off"));
        }
    };

    @Override
    protected void onServiceConnected() {
        registerReceiver(receiver, new IntentFilter(ACTION_EAT_HOME));
        int flags = getServiceInfo() == null ? -1 : getServiceInfo().flags;
        Log.i(TAG, "probe connected, service flags=0x" + Integer.toHexString(flags)
                + " (0x20 = key filtering on)");
        toast("Home key probe is on");
    }

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        String action = e.getAction() == KeyEvent.ACTION_DOWN ? "DOWN"
                : e.getAction() == KeyEvent.ACTION_UP ? "UP" : String.valueOf(e.getAction());
        Log.i(TAG, "key " + KeyEvent.keyCodeToString(e.getKeyCode()) + " (" + e.getKeyCode() + ") "
                + action + " repeat=" + e.getRepeatCount()
                + " scan=" + e.getScanCode()
                + " device=" + e.getDeviceId()
                + " source=0x" + Integer.toHexString(e.getSource())
                + " flags=0x" + Integer.toHexString(e.getFlags())
                + " age=" + (SystemClock.uptimeMillis() - e.getEventTime()) + "ms");

        if (e.getKeyCode() == KeyEvent.KEYCODE_HOME) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                lastHomeDown = SystemClock.uptimeMillis();
                Log.i(TAG, "HOME REACHED onKeyEvent" + (eatHome ? " (swallowed)" : ""));
                toast(eatHome ? "Home caught and swallowed" : "Home reached the probe");
            }
            return eatHome;
        }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        String since = lastHomeDown == 0 ? ""
                : " (" + (SystemClock.uptimeMillis() - lastHomeDown) + " ms after last Home key)";
        Log.i(TAG, "window " + e.getPackageName() + "/" + e.getClassName() + since);
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        try {
            unregisterReceiver(receiver);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
