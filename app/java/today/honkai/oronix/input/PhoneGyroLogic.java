package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.GyroInput;

/** Both modes drive velocity: turn the phone for a swipe, or keep one edge low to keep moving. */
final class PhoneGyroLogic {
    private static final long TIMEOUT_NS = 80_000_000L;
    private static final float RATE_DEAD = .015f; // rad/s
    private static final float FULL_STICK = 1.5f; // rad/s
    private static final float PIXELS_PER_RADIAN = 900f;
    // The in-plane component of a unit gravity vector is sin(tilt). Level is always physical.
    private static final float LEVEL = (float) Math.sin(Math.toRadians(2.5));
    private static final float FULL_TILT = (float) Math.sin(Math.toRadians(25));
    private final PhoneGamepadLogic.KeyboardMouse out;
    private GyroInput source;
    private float gain, stickX, stickY;
    private float filteredX, filteredY;
    private boolean invertY;
    private long lastSample;
    private int rotation;

    PhoneGyroLogic(PhoneGamepadLogic.KeyboardMouse out) { this.out = out; }

    boolean configure(float sensitivity, boolean inverted) {
        gain = Float.isFinite(sensitivity) && sensitivity > 0 ? sensitivity : 0;
        invertY = inverted;
        return reset();
    }

    float stickX() { return stickX; }
    float stickY() { return stickY; }

    boolean reset() {
        lastSample = 0;
        return stick(0, 0);
    }

    private boolean stick(float x, float y) {
        if (x == stickX && y == stickY) return false;
        stickX = x;
        stickY = y;
        return true;
    }

    /** A sensor can stop without a final zero sample. Only a deflected stick needs a wakeup. */
    boolean deflected() { return stickX != 0 || stickY != 0; }
    long remainingNanos(long now) { return TIMEOUT_NS - (now - lastSample); }

    /** Returns true only when the evdev axes need a new frame. Input arrays are borrowed. */
    boolean sample(int winId, boolean gamepad, long nanos, long now, int turns,
                   GyroInput input, float[] values) {
        if (gain == 0 || nanos <= 0 || turns < 0 || turns > 3) return reset();
        // A stalled event queue can deliver a whole burst of otherwise well-spaced samples.
        if (nanos <= lastSample || now - nanos >= TIMEOUT_NS || nanos - now >= TIMEOUT_NS) return false;
        long elapsed = nanos - lastSample;
        boolean first = input != source || rotation != turns || lastSample == 0 || elapsed >= TIMEOUT_NS;
        lastSample = nanos;
        rotation = turns;
        source = input;
        float x, y, rate, magnitude;
        if (input == GyroInput.RELATIVE_RATE) {
            if (values.length < 2 || !Float.isFinite(values[0]) || !Float.isFinite(values[1])) return reset();
            if (first) return stick(0, 0);
            x = -values[1];
            y = -values[0];
            magnitude = (float) Math.hypot(x, y);
            if (!Float.isFinite(magnitude) || magnitude <= RATE_DEAD) return stick(0, 0);
            rate = (magnitude - RATE_DEAD) * gain;
        } else {
            if (values.length < 3) return reset();
            // At rest Android reports world up in device axes (+Y is the top).
            // Point downhill in screen coordinates (+Y is down), not back toward the start pose.
            x = -values[0];
            y = values[1];
            float z = values[2];
            float gravity = (float) Math.sqrt(x * x + y * y + z * z);
            if (!(gravity >= 6 && gravity <= 14)) return reset(); // free fall, shocks or invalid data
            x /= gravity;
            y /= gravity;
            if (input == GyroInput.ACCELEROMETER) {
                // Only the unfused fallback needs smoothing. Stop at level without a filter tail.
                if (first || x * x + y * y <= LEVEL * LEVEL) {
                    filteredX = filteredY = 0;
                    return stick(0, 0);
                }
                if (x * filteredX + y * filteredY <= 0) filteredX = filteredY = 0;
                float alpha = (float) elapsed / (elapsed + 50_000_000L);
                filteredX += alpha * (x - filteredX);
                filteredY += alpha * (y - filteredY);
                x = filteredX;
                y = filteredY;
            }
            magnitude = (float) Math.hypot(x, y);
            if (magnitude <= LEVEL) return stick(0, 0);
            rate = Math.min(1f, (magnitude - LEVEL) / (FULL_TILT - LEVEL)) * FULL_STICK * gain;
        }
        // Sensor axes are fixed to the phone, not the current display orientation.
        if ((turns & 1) != 0) { float oldX = x; x = y; y = -oldX; }
        if (turns >= 2) { x = -x; y = -y; }
        if (invertY) y = -y;
        if (gamepad) {
            float scale = Math.min(1f, rate / FULL_STICK) / magnitude;
            return stick(x * scale, y * scale);
        }
        // Every fresh sample contributes travel, even at constant tilt. Never replay a gap.
        if (first) return false;
        float seconds = Math.min(elapsed, 34_000_000L) * 1e-9f;
        float scale = Math.min(rate, 8f) * PIXELS_PER_RADIAN * seconds / magnitude;
        out.move(winId, x * scale, y * scale);
        return false;
    }
}
