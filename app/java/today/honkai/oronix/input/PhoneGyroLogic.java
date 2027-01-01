package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.GyroInput;

/** Swipe follows angular velocity. Tilt holds a velocity outside the activation pose's safe zone. */
final class PhoneGyroLogic {
    private static final long TIMEOUT_NS = 80_000_000L;
    private static final float RATE_DEAD = .015f; // rad/s
    private static final float FULL_STICK = 1.5f; // rad/s
    private static final float PIXELS_PER_RADIAN = 900f;
    private static final double SAFE_TILT = Math.toRadians(5);
    private static final double FULL_TILT = Math.toRadians(30);
    static final float SAFE_FRACTION = (float) (SAFE_TILT / FULL_TILT);
    private final PhoneGamepadLogic.KeyboardMouse out;
    private GyroInput source;
    private float gain, stickX, stickY;
    private double centerX, centerY, centerZ;
    private float tiltX, tiltY, tiltPower;
    private float filteredX, filteredY;
    private boolean invertY;
    private long lastSample;
    private int rotation;

    PhoneGyroLogic(PhoneGamepadLogic.KeyboardMouse out) { this.out = out; }

    boolean configure(float sensitivity, boolean inverted) {
        gain = Float.isFinite(sensitivity) && sensitivity > 0 ? sensitivity : 0;
        invertY = inverted;
        // Changing speed or direction is not a request to choose a new center.
        return gain == 0 ? reset() : pause();
    }

    float stickX() { return stickX; }
    float stickY() { return stickY; }
    boolean tiltVisible() { return lastSample != 0 && source != GyroInput.RELATIVE_RATE; }
    float tiltX() { return tiltX; }
    float tiltY() { return tiltY; }
    float tiltPower() { return tiltPower; }

    boolean reset() {
        source = null;
        return pause();
    }

    /** Scrolls and sensor gaps cancel travel but must not teach a held tilt as neutral. */
    boolean pause() {
        lastSample = 0;
        tiltX = tiltY = 0;
        return stop();
    }

    private boolean stop() {
        filteredX = filteredY = tiltPower = 0;
        return stick(0, 0);
    }

    private boolean stick(float x, float y) {
        if (x == stickX && y == stickY) return false;
        stickX = x;
        stickY = y;
        return true;
    }

    /** A sensor can stop without a final zero sample. Don't leave a stuck axis or a stale level. */
    boolean needsExpiry() { return stickX != 0 || stickY != 0 || tiltVisible(); }
    long remainingNanos(long now) { return TIMEOUT_NS - (now - lastSample); }

    /** Returns true only when the evdev axes need a new frame. Input arrays are borrowed. */
    boolean sample(int winId, boolean gamepad, long nanos, long now, int turns,
                   GyroInput input, float[] values) {
        if (gain == 0 || nanos <= 0 || turns < 0 || turns > 3) return pause();
        // A stalled event queue can deliver a whole burst of otherwise well-spaced samples.
        if (nanos <= lastSample || now - nanos >= TIMEOUT_NS || nanos - now >= TIMEOUT_NS) return false;
        long elapsed = nanos - lastSample;
        boolean calibrate = input != source || rotation != turns;
        if (lastSample == 0 || elapsed >= TIMEOUT_NS || calibrate) elapsed = 0;
        lastSample = nanos;
        if (values.length < 2 || !Float.isFinite(values[0]) || !Float.isFinite(values[1])) return pause();
        // Both the level and the output use display axes. Do not bake Y inversion into the center.
        boolean relative = input == GyroInput.RELATIVE_RATE;
        float x = relative ? -values[1] : -values[0];
        float y = relative ? -values[0] : values[1];
        if ((turns & 1) != 0) { float oldX = x; x = y; y = -oldX; }
        if (turns >= 2) { x = -x; y = -y; }
        if (relative) {
            source = input;
            rotation = turns;
            tiltX = tiltY = 0;
            if (elapsed == 0) return stop();
            float speed = (float) Math.hypot(x, y);
            if (!Float.isFinite(speed) || speed <= RATE_DEAD) return stop();
            float scale = (speed - RATE_DEAD) * gain / speed;
            return drive(winId, gamepad, x * scale, (invertY ? -y : y) * scale, elapsed);
        }

        if (values.length < 3) return pause();
        // Android reports world up in device axes. Use screen signs so lowering the right
        // or bottom edge produces a positive velocity along the corresponding axis.
        double z = values[2];
        double gravity = Math.sqrt((double) x * x + (double) y * y + z * z);
        if (!(gravity >= 6 && gravity <= 14)) return pause(); // free fall, shocks or invalid data
        if (calibrate) {
            source = input;
            rotation = turns;
            centerX = x / gravity;
            centerY = y / gravity;
            centerZ = z / gravity;
            tiltX = tiltY = 0;
            return stop();
        }
        return tilt(winId, gamepad, x / gravity, y / gravity, z / gravity, elapsed);
    }

    private boolean tilt(int winId, boolean gamepad, double x, double y, double z, long elapsed) {
        // Rotate the saved unit gravity vector onto +Z by the shortest arc. Unlike simply
        // subtracting X/Y, this preserves a circular dead zone even when held upright.
        double dot = centerX * x + centerY * y + centerZ * z;
        double shift = centerZ > -1 + 1e-10 ? (dot + z) / (1 + centerZ) : 0;
        x -= centerX * shift;
        y -= centerY * shift;
        if (invertY) y = -y;
        double radius = Math.hypot(x, y);
        if (radius < 1e-7) {
            tiltX = tiltY = 0;
            return stop();
        }
        double angle = Math.atan2(radius, dot);
        // The dot tracks the hand even while the stick and pointer are completely still.
        double position = Math.min(1, angle / FULL_TILT) / radius;
        tiltX = (float) (x * position);
        tiltY = (float) (y * position);
        if (angle <= SAFE_TILT + 1e-7) return stop();

        // Measure from the boundary, not the center. A gentle start allows fine aiming.
        double travel = Math.min(1, (angle - SAFE_TILT) / (FULL_TILT - SAFE_TILT));
        double rate = FULL_STICK * gain * travel * (.25 + .75 * travel);
        float vx = (float) (x * rate / radius), vy = (float) (y * rate / radius);
        if (source == GyroInput.ACCELEROMETER) {
            // Smooth only unfused samples. Entering the safe zone clears the filter immediately.
            if (elapsed == 0) return stop();
            if (vx * filteredX + vy * filteredY <= 0) filteredX = filteredY = 0;
            float alpha = (float) elapsed / (elapsed + 50_000_000L);
            filteredX += alpha * (vx - filteredX);
            filteredY += alpha * (vy - filteredY);
            vx = filteredX;
            vy = filteredY;
        }
        return drive(winId, gamepad, vx, vy, elapsed);
    }

    private boolean drive(int winId, boolean gamepad, float x, float y, long elapsed) {
        float speed = (float) Math.hypot(x, y);
        if (source != GyroInput.RELATIVE_RATE) {
            tiltPower = Math.min(1f, speed / (FULL_STICK * (gamepad ? 1f : gain)));
        }
        if (gamepad) {
            float limit = Math.max(FULL_STICK, speed);
            return stick(x / limit, y / limit);
        }
        // Every fresh sample contributes travel, even at constant tilt. Never replay a gap.
        if (elapsed == 0) return false;
        float seconds = Math.min(elapsed, 34_000_000L) * 1e-9f;
        float scale = PIXELS_PER_RADIAN * seconds * (speed > 8f ? 8f / speed : 1f);
        out.move(winId, x * scale, y * scale);
        return false;
    }
}
