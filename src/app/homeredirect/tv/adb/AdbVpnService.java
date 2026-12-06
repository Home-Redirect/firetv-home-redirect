// Based on Stickman's BridgeService and BridgeWorker by Mohamed Nofal (https://github.com/MohamedNofal/stickman,
// v1.10.3), by way of Glass Pro Launcher's AdbVpnService (github.com/kennethlo321/glass-pro-launcher).
// MIT licence: see LICENSE-stickman.txt in this folder. Changes for Home Redirect: Java 8 without lambdas,
// API checks for older Fire OS, names. One job at a time; the VPN is up only while the job runs.
package app.homeredirect.tv.adb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs shell commands on this TV as the shell user, like a computer's adb does. Fire OS's adbd
 * hangs up on connections that come from the TV itself, so the commands go through a VPN that
 * routes only one made-up address (10.99.0.2): to adbd they look like they come from another
 * device. No other traffic enters the VPN, and it closes as soon as the job is done.
 * <p>
 * Needs the TV's VPN request accepted first (VpnService.prepare), and the first time,
 * "Allow USB debugging?" accepted on the TV.
 */
public class AdbVpnService extends VpnService {

    public interface Callback {
        /** On the main thread. outputs: one per command that ran; error: null when all ran. */
        void done(List<String> outputs, String error);
    }

    private static final String TAG = "HomeRedirect";
    private static final String CHANNEL = "setup";
    /** How long to wait for "Allow USB debugging?" to be accepted on the TV. */
    private static final long AUTH_WAIT_MS = 90000;
    private static final long COMMAND_TIMEOUT_MS = 30000;
    public static final String OTHER_VPN = "another VPN took over";

    private static final Object lock = new Object();
    private static List<String> jobCommands;
    private static Callback jobCallback;
    private static String jobLabel;
    private static boolean busy;

    static volatile boolean revoked;
    static volatile MiniTcp activeTcp;

    /** Starts a job. False when one is still running, or the VPN request hasn't been accepted. */
    public static boolean run(Context context, List<String> commands, Callback callback) {
        return run(context, commands, "Setting up", callback);
    }

    /** label: what the (silent) notification says while the job runs. */
    public static boolean run(Context context, List<String> commands, String label, Callback callback) {
        if (VpnService.prepare(context) != null) return false;
        synchronized (lock) {
            if (busy) return false;
            busy = true;
            jobCommands = new ArrayList<String>(commands);
            jobCallback = callback;
            jobLabel = label;
        }
        Intent i = new Intent(context, AdbVpnService.class);
        try {
            try {
                context.startService(i);
            } catch (IllegalStateException e) {
                // Started from the background (the fast Home button at boot): allowed as a
                // foreground service, which it becomes straight away.
                if (Build.VERSION.SDK_INT < 26) throw e;
                context.startForegroundService(i);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "couldn't start the connection", e);
            synchronized (lock) { busy = false; jobCommands = null; jobCallback = null; }
            return false;
        }
        return true;
    }

    @Override
    public void onRevoke() {          // another VPN app took over: fail now rather than after a timeout
        revoked = true;
        MiniTcp t = activeTcp;
        if (t != null) t.abort();
        super.onRevoke();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, notification().setContentTitle("Home Redirect").setContentText(jobLabel == null ? "Setting up" : jobLabel)
                .setSmallIcon(android.R.drawable.ic_menu_manage).build());
        final List<String> commands;
        final Callback callback;
        synchronized (lock) {
            commands = jobCommands;
            callback = jobCallback;
            jobCommands = null;
            jobCallback = null;
        }
        if (commands == null) {       // restarted without a job
            synchronized (lock) { busy = false; }
            finish();
            return START_NOT_STICKY;
        }
        new Thread(new Runnable() { @Override public void run() { work(commands, callback); } },
                "HomeRedirectAdb").start();
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private Notification.Builder notification() {
        if (Build.VERSION.SDK_INT < 26) return new Notification.Builder(this);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Setup", NotificationManager.IMPORTANCE_MIN));
        return new Notification.Builder(this, CHANNEL);
    }

    private void work(List<String> commands, final Callback callback) {
        final List<String> outputs = new ArrayList<String>();
        String error = null;
        ParcelFileDescriptor tun = null;
        TunReader reader = null;
        Thread readerThread = null;
        MiniTcp tcp = null;
        try {
            // Narrow first (only this app and the shell user in the VPN). Where adbd isn't the shell
            // user its replies never come back that way: then once more with every app in it (still
            // only the made-up address routed).
            boolean wide = wideVpn();
            boolean first = true;
            for (;;) {
                if (!first && revoked) throw new IOException(OTHER_VPN);
                tun = establishTun(wide, first);
                first = false;
                if (tun == null) throw new IOException(revoked ? OTHER_VPN : "VPN not allowed");
                tcp = new MiniTcp(new FileInputStream(tun.getFileDescriptor()),
                        new FileOutputStream(tun.getFileDescriptor()), 5555);
                activeTcp = tcp;
                if (revoked) tcp.abort();
                reader = new TunReader(tcp, tun.getFileDescriptor());
                readerThread = new Thread(reader, "HomeRedirectTun");
                readerThread.setDaemon(true);
                readerThread.start();
                try {
                    tcp.connect();
                    if (wide) setWideVpn();
                    break;
                } catch (IOException e) {
                    if (wide || revoked || !String.valueOf(e.getMessage()).startsWith("no SYN-ACK")) throw e;
                    Log.i(TAG, "setup: no answer through the narrow VPN, trying the wide one");
                    reader.stop = true;
                    try { readerThread.join(1000); } catch (InterruptedException ignored) { }
                    try { tun.close(); } catch (Exception ignored) { }
                    tun = null; tcp = null; reader = null; readerThread = null;
                    activeTcp = null;
                    wide = true;
                }
            }
            AdbClient adb = new AdbClient(tcp);
            adb.connect(AdbKey.loadOrCreate(getFilesDir()), AUTH_WAIT_MS);
            for (String cmd : commands) outputs.add(adb.exec(cmd, COMMAND_TIMEOUT_MS).trim());
        } catch (Throwable e) {
            error = revoked ? OTHER_VPN : String.valueOf(e.getMessage());
            Log.w(TAG, "setup: adb job failed", e);
        } finally {
            activeTcp = null;
            if (tcp != null) tcp.close();
            if (reader != null) reader.stop = true;
            // let the reader leave read() first, or the tun interface outlives the close
            if (readerThread != null) try { readerThread.join(1000); } catch (InterruptedException ignored) { }
            try { if (tun != null) tun.close(); } catch (Exception ignored) { }
        }
        final String err = error;
        synchronized (lock) { busy = false; }
        finish();
        if (callback != null) new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() { callback.done(outputs, err); }
        });
    }

    private ParcelFileDescriptor establishTun(boolean wide, boolean prepare) throws Exception {
        if (prepare) {
            revoked = false;
            if (VpnService.prepare(this) != null) throw new IOException("VPN not allowed");
        }
        Builder b = new Builder();
        b.setSession("Home Redirect setup");
        b.addAddress("10.99.0.1", 32);
        b.addRoute("10.99.0.2", 32);
        b.setMtu(1500);
        b.setBlocking(true);
        if (!wide) {
            b.addAllowedApplication(getPackageName());
            b.addAllowedApplication("com.android.shell");
        } else {
            // every app is "in" this VPN for a few seconds: keep it harmless for them
            b.allowFamily(android.system.OsConstants.AF_INET6);
            b.allowBypass();
            if (Build.VERSION.SDK_INT >= 29) b.setMetered(false);
        }
        return b.establish();
    }

    private boolean wideVpn() {
        return getSharedPreferences("adb", MODE_PRIVATE).getBoolean("wide", false);
    }

    private void setWideVpn() {
        getSharedPreferences("adb", MODE_PRIVATE).edit().putBoolean("wide", true).apply();
    }

    private void finish() {
        stopForeground(true);
        stopSelf();
    }
}
