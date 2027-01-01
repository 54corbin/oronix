package today.honkai.oronix.display;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.View;
import android.widget.Toast;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.input.PhoneGamepadLogic;
import today.honkai.oronix.input.PhoneGamepadLogic.GyroInput;

/** Main-thread input owner. Serialize sensor service calls off-thread, never the motion itself. */
final class PhoneGyroController implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final Executor SENSORS = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private final View view;
    private final Context app;
    private final GamepadServer.PhonePad slot;
    private final PhoneGamepadLogic pad;
    private SharedPreferences prefs;
    private volatile Stream stream;

    PhoneGyroController(View view, GamepadServer.PhonePad slot, PhoneGamepadLogic pad) {
        this.view = view;
        app = view.getContext().getApplicationContext();
        this.slot = slot;
        this.pad = pad;
    }

    void setActive(boolean active) {
        if (active) {
            if (prefs == null) {
                prefs = PrefsStore.prefs(app);
                prefs.registerOnSharedPreferenceChangeListener(this);
            } else {
                if (stream == null || stream.selection == pad.editor().selectionVersion()) return;
                stop();
            }
            syncSettings();
        } else if (prefs != null) {
            prefs.unregisterOnSharedPreferenceChangeListener(this);
            prefs = null;
            stop();
        }
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences changed, String key) {
        if (prefs == changed && PrefsStore.isGamepadGyroKey(key)) syncSettings();
    }

    private void syncSettings() {
        if (!PrefsStore.isGamepadGyroEnabled(app)) { stop(); return; }
        boolean tilt = PrefsStore.isGamepadGyroTilt(app);
        if (stream != null && stream.tilt != tilt) stop();
        if (pad.tiltVisible()) view.invalidate();
        pad.configureGyro(PrefsStore.getGamepadGyroSensitivity(app), PrefsStore.isGamepadGyroInvertY(app));
        if (stream == null) {
            stream = new Stream(tilt);
            SENSORS.execute(stream::register);
        }
    }

    private void stop() {
        Stream previous = stream;
        if (previous == null) return;
        stream = null;
        MAIN.removeCallbacks(previous);
        if (pad.tiltVisible()) view.invalidate();
        pad.configureGyro(0, false);
        SENSORS.execute(previous::unregister);
    }

    /** A fresh listener identity fences late samples, failed probes and timeouts from old windows. */
    private final class Stream implements SensorEventListener, Runnable {
        private static final int PERIOD_US = 10_000;
        private final long selection = pad.editor().selectionVersion();
        private final long since = SystemClock.elapsedRealtimeNanos();
        private final boolean tilt;
        private SensorManager manager; // Only touched on SENSORS.
        private boolean expiryPending;
        private float shownX, shownY, shownPower;

        Stream(boolean tilt) { this.tilt = tilt; }

        private boolean listen(int type) {
            if (stream != this) return false;
            try {
                Sensor sensor = manager.getDefaultSensor(type);
                return sensor != null && manager.registerListener(this, sensor, PERIOD_US, MAIN);
            } catch (RuntimeException restricted) {
                return false;
            }
        }

        void register() {
            if (stream != this) return;
            try {
                manager = app.getSystemService(SensorManager.class);
            } catch (RuntimeException unavailable) {
                // Missing hardware and OEM sensor restrictions must not close the touch controller.
            }
            if (manager != null) {
                // A gyro alone cannot tell whether a stationary phone is tilted or flat.
                if (tilt) {
                    if (listen(Sensor.TYPE_GRAVITY) || listen(Sensor.TYPE_ACCELEROMETER)) return;
                } else if (listen(Sensor.TYPE_GYROSCOPE)) return;
            }
            MAIN.post(() -> {
                if (stream != this) return;
                stop();
                PrefsStore.setGamepadGyroEnabled(app, false);
                Toast.makeText(app, I18n.t(S.ext_gamepad_gyro_unavailable), Toast.LENGTH_SHORT).show();
            });
        }

        void unregister() {
            if (manager == null) return;
            try { manager.unregisterListener(this); } catch (RuntimeException ignored) {}
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

        @Override public void onSensorChanged(SensorEvent event) {
            if (stream != this || event.timestamp < since || !slot.isFocused(pad.window())) return;
            Display display = view.getDisplay();
            if (display == null) return;
            GyroInput input;
            switch (event.sensor.getType()) {
                case Sensor.TYPE_GYROSCOPE: input = GyroInput.RELATIVE_RATE; break;
                case Sensor.TYPE_GRAVITY: input = GyroInput.GRAVITY; break;
                case Sensor.TYPE_ACCELEROMETER: input = GyroInput.ACCELEROMETER; break;
                default: return;
            }
            boolean visible = pad.tiltVisible();
            pad.gyroSample(event.timestamp, SystemClock.elapsedRealtimeNanos(), display.getRotation(),
                input, event.values);
            if (tilt) refreshLevel(visible);
            if (!expiryPending && (tilt || pad.gamepad())) run();
        }

        private void refreshLevel(boolean wasVisible) {
            // Don't repaint all controls at sensor frequency for subpixel jitter. Never skip a
            // transition between moving and stopped, even for the smallest boundary crossing.
            float x = pad.tiltX(), y = pad.tiltY(), power = pad.tiltPower();
            if (pad.tiltVisible() == wasVisible && (power > 0) == (shownPower > 0)
                    && Math.abs(x - shownX) < .01f && Math.abs(y - shownY) < .01f
                    && Math.abs(power - shownPower) < .01f) return;
            shownX = x;
            shownY = y;
            shownPower = power;
            view.invalidate();
        }

        @Override public void run() {
            if (stream != this) return;
            boolean visible = pad.tiltVisible();
            long delay = pad.expireGyro(SystemClock.elapsedRealtimeNanos());
            if (visible && !pad.tiltVisible()) view.invalidate();
            expiryPending = delay > 0;
            if (expiryPending) MAIN.postDelayed(this, (delay + 999_999L) / 1_000_000L);
        }
    }
}
