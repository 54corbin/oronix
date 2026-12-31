package today.honkai.oronix;

import android.app.Activity;
import android.os.Bundle;

/** Shell-only entry for the isolated APK. The service owns the real session lease. */
public final class PilotActivity extends Activity {

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        String instance = getIntent().getStringExtra("instance");
        if (instance == null) instance = "pilot";
        if (getIntent().getBooleanExtra("stop", false)) {
            LinuxService.stopInstance(this, instance);
            finish();
            return;
        }
        String app = getIntent().getStringExtra("app");
        if (app == null) LinuxService.startInstance(this, instance);
        else LinuxService.launchApp(this, instance, app, 0);
    }

    @Override protected void onResume() {
        super.onResume();
        WaylandServer.setForeground(this, true);
    }

    @Override protected void onPause() {
        WaylandServer.setForeground(this, false);
        super.onPause();
    }
}
