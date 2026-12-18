package app.homeredirect.tv;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Fire OS 6 only (see FireOs6): an invisible screen in its own task. FireOs6 brings it to the
 * front after Home, and from the front it may open the launcher straight away, where an app in
 * the background would be held for 5 seconds. Otherwise it just goes back behind everything.
 */
public class Bounce extends Activity {

    private boolean launched;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        launched = FireOs6.openLauncher(this);
        if (!launched) moveTaskToBack(true);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (launched) {
            launched = false;
            FireOs6.launcherShown();
        }
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);              // never closes: the task is what FireOs6 brings forward
    }
}
