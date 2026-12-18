package app.homeredirect.tv;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;

/**
 * Hands the setup script to ADB, so the command to type stays short:
 * adb shell "content read --uri content://app.homeredirect.tv/setup | sh"
 * The script only contains the setup commands shown in the README; nothing private.
 * /instant starts instant Home the same way (for TVs with an always-on VPN, see FastHome), and
 * /undo takes setup back (see UndoSetup).
 */
public class SetupScript extends ContentProvider {
    static final String COMMAND = "adb shell \"content read --uri content://app.homeredirect.tv/setup | sh\"";

    /** The setup commands, as adb shell runs them. */
    static String[] steps(String pkg) {
        return new String[]{
                "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS",   // Auto-repair
                "pm grant " + pkg + " android.permission.READ_LOGS",               // fast Home detection
                "appops set " + pkg + " SYSTEM_ALERT_WINDOW allow",                // open in background
                "dumpsys deviceidle whitelist +" + pkg,                            // keep running
                // Fire OS 6 only (FireOs6): see which screen is in front; 7.1 forgets app-op changes
                // on a power cut unless they're written out
                "{ [ \"$(getprop ro.build.version.sdk)\" -gt 25 ] || { appops set " + pkg
                        + " GET_USAGE_STATS allow; appops write-settings; }; }",
                "appops set " + pkg + " REQUEST_INSTALL_PACKAGES allow",           // install updates
        };
    }

    static String script(String pkg) {
        StringBuilder sh = new StringBuilder();
        for (String step : steps(pkg)) sh.append(step).append(" >/dev/null\n");
        sh.append("am force-stop ").append(pkg).append('\n');   // so the new permissions apply
        // Reopen it on the TV: Auto-repair then switches the redirect on straight away.
        sh.append("am start -n ").append(pkg).append("/.SettingsActivity >/dev/null 2>&1\n");
        sh.append("echo 'Done. Home Redirect is opening on your TV.'\n");
        return sh.toString();
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String path = uri.getPath();
        boolean instant = "/instant".equals(path);   // instant Home, started from another device
        boolean undo = "/undo".equals(path);
        if (!(instant || undo || "/setup".equals(path)) || !"r".equals(mode)) throw new FileNotFoundException();
        try {
            File f = new File(getContext().getCacheDir(), instant ? "instant.sh" : undo ? "undo.sh" : "setup.sh");
            FileOutputStream out = new FileOutputStream(f);
            String sh = instant ? FastHome.externalScript(getContext())
                    : undo ? UndoSetup.script(getContext()) : script(getContext().getPackageName());
            out.write(sh.getBytes("UTF-8"));
            out.close();
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return "text/plain"; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
