package dev.snapmaker.artisanpanel.machine;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.NativeActivity;
import android.content.Intent;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.lang.reflect.Method;

/** Keep the native UART worker behind the foreground handover. */
public final class LaunchActivity extends Activity {
    private static final String STOCK = "com.snapmaker.fabscreena400";
    private static final String RELOADED = "dev.snapmaker.reloaded";

    // Both activities run on the main thread in the same process.
    public static final class Panel extends NativeActivity {
        private static Panel current;

        @Override protected void onCreate(Bundle state) {
            super.onCreate(state);
            current = this;
        }

        @Override protected void onDestroy() {
            if (current == this) current = null;
            super.onDestroy();
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Panel.current != null && !Panel.current.isFinishing()) {
            showPanel();
        } else if (controllerInUse()) {
            new AlertDialog.Builder(this)
                .setTitle("Take over printer controls?")
                .setMessage("This closes the other printer app. Continue only if the printer is idle and no update is running.")
                .setNegativeButton("Go back", (dialog, which) -> finish())
                .setPositiveButton("Printer is idle", (dialog, which) -> launch())
                .setOnCancelListener(dialog -> finish())
                .show();
        } else {
            launch();
        }
    }

    private boolean controllerInUse() {
        // Reloaded claims the UART with TIOCEXCL. Stock may not use exclusive mode.
        ActivityManager manager = getSystemService(ActivityManager.class);
        var processes = manager.getRunningAppProcesses();
        if (processes != null) {
            for (var process : processes) {
                if (STOCK.equals(process.processName) || RELOADED.equals(process.processName)) return true;
            }
        }
        try {
            Os.close(Os.open("/dev/ttyMSM2", OsConstants.O_RDONLY | OsConstants.O_NOCTTY | OsConstants.O_NONBLOCK, 0));
            return false;
        } catch (ErrnoException e) {
            return e.errno != OsConstants.ENOENT;
        }
    }

    private void showPanel() {
        startActivity(new Intent(this, Panel.class));
        finish();
    }

    private void launch() {
        try {
            ActivityManager manager = getSystemService(ActivityManager.class);
            Method stop = ActivityManager.class.getMethod("forceStopPackage", String.class);
            stop.invoke(manager, STOCK);
            stop.invoke(manager, RELOADED);
            showPanel();
        } catch (ReflectiveOperationException | RuntimeException e) {
            android.util.Log.e("ArtisanPanel", "Handover failed", e);
            new AlertDialog.Builder(this).setMessage("Unable to take over printer controls.")
                .setPositiveButton("Close", (dialog, which) -> finish())
                .setOnCancelListener(dialog -> finish()).show();
        }
    }
}
