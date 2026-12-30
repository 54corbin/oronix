package today.honkai.oronix.display;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import today.honkai.oronix.core.PrefsStore;

/** Common lifecycle for app windows, excluding translucent dispatchers and presentations. */
public abstract class SystemBarsActivity extends Activity {
    // Include imports and other visible app windows on secondary displays.
    private final SharedPreferences.OnSharedPreferenceChangeListener barsListener = (prefs, key) -> {
        if (key == null || PrefsStore.KEY_STATUS_BAR_MODE.equals(key)) SystemBars.apply(this);
    };

    @Override protected void onStart() {
        super.onStart();
        PrefsStore.prefs(this).registerOnSharedPreferenceChangeListener(barsListener);
    }

    @Override protected void onStop() {
        PrefsStore.prefs(this).unregisterOnSharedPreferenceChangeListener(barsListener);
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        SystemBars.apply(this);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) SystemBars.apply(this);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        SystemBars.apply(this, config, isInMultiWindowMode());
    }

    @Override public void onMultiWindowModeChanged(boolean multiWindow, Configuration config) {
        super.onMultiWindowModeChanged(multiWindow, config);
        SystemBars.apply(this, config, multiWindow);
    }
}
