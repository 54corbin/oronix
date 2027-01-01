package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.GyroInput;

/** Relative aim follows angular velocity. Absolute aim maps the phone's tilt from a neutral pose. */
final class PhoneGyroLogic {
    private static final long TIMEOUT_NS = 80_000_000L;
    private static final float DEAD_ZONE = .015f; // rad/s, reject stationary sensor noise
    private static final float FULL_STICK = 1.5f; // rad/s
    private static final float PIXELS_PER_RADIAN = 900f;
    private static final float FULL_TILT = (float) Math.toRadians(25);
    private final PhoneGamepadLogic.KeyboardMouse out;
    private final float[] neutral = new float[9];
    private GyroInput source;
    private float gain, stickX, stickY;
    private float tiltX, tiltY, cursorX, cursorY;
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
        source = null;
        return pause();
    }

    /** Never bank a swipe during scrolling or an outage. Keep the user's chosen center. */
    boolean pause() {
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
        int count = input == GyroInput.ABSOLUTE_POSE ? 9 : 2;
        if (values.length < count) return reset();
        for (int i = 0; i < count; i++) if (!Float.isFinite(values[i])) return reset();
        long elapsed = nanos - lastSample;
        boolean calibrate = source != input || rotation != turns;
        boolean rebase = calibrate || lastSample == 0 || elapsed >= TIMEOUT_NS;
        lastSample = nanos;
        rotation = turns;
        source = input;
        // Integrate event timestamps, not callback arrival times. Bound catch-up after stalls.
        float seconds = rebase ? 0 : Math.min(elapsed, 34_000_000L) * 1e-9f;
        float x = -values[1], y = -values[0];
        if (input == GyroInput.RELATIVE_RATE) {
            if (rebase) return stick(0, 0);
        } else {
            if (input == GyroInput.ABSOLUTE_POSE) {
                if (calibrate) System.arraycopy(values, 0, neutral, 0, 9);
                project(values);
            } else if (calibrate) {
                tiltX = tiltY = 0;
            } else if (Math.hypot(x, y) > DEAD_ZONE) {
                // Gyro-only devices lack a fused orientation. Integrate before clipping, so
                // overshooting the edge and returning to the initial angle still recenters.
                tiltX += x * seconds;
                tiltY += y * seconds;
            }
            x = tiltX;
            y = tiltY;
        }
        // The sensor axes are fixed to the phone, not the current display orientation.
        if ((turns & 1) != 0) { float oldX = x; x = y; y = -oldX; }
        if (turns >= 2) { x = -x; y = -y; }
        if (invertY) y = -y;
        return input == GyroInput.RELATIVE_RATE ? relative(winId, gamepad, x, y, seconds)
            : absolute(winId, gamepad, x, y, rebase);
    }

    /** Express the back camera's direction in the neutral phone frame. Roll alone has no effect. */
    private void project(float[] m) {
        float x = -(neutral[0] * m[2] + neutral[3] * m[5] + neutral[6] * m[8]);
        float y =   neutral[1] * m[2] + neutral[4] * m[5] + neutral[7] * m[8];
        float z =   neutral[2] * m[2] + neutral[5] * m[5] + neutral[8] * m[8];
        double radius = Math.hypot(x, y);
        float scale = radius == 0 ? 0 : (float) (Math.atan2(radius, z) / radius);
        tiltX = x * scale;
        tiltY = y * scale;
    }

    private boolean relative(int winId, boolean gamepad, float x, float y, float seconds) {
        float speed = (float) Math.hypot(x, y);
        if (!Float.isFinite(speed) || speed <= DEAD_ZONE) return stick(0, 0);
        float rate = (speed - DEAD_ZONE) * gain;
        if (gamepad) {
            float scale = Math.min(1f, rate / FULL_STICK) / speed;
            return stick(x * scale, y * scale);
        }
        float pixels = Math.min(rate, 8f) * PIXELS_PER_RADIAN * seconds / speed;
        out.move(winId, x * pixels, y * pixels);
        return false;
    }

    private boolean absolute(int winId, boolean gamepad, float x, float y, boolean rebase) {
        float angle = (float) Math.hypot(x, y);
        float dead = gamepad ? .02f : .004f;
        float scale = angle <= dead ? 0 : (angle - dead) * gain / ((FULL_TILT - dead) * angle);
        if (gamepad) {
            if (scale * angle > 1) scale = 1 / angle;
            return stick(x * scale, y * scale);
        }
        // Each axis reaches the viewport edge independently, including the four corners.
        float u = Math.max(0, Math.min(1, .5f + .5f * x * scale));
        float v = Math.max(0, Math.min(1, .5f + .5f * y * scale));
        if (rebase || Math.abs(u - cursorX) >= .0005f || Math.abs(v - cursorY) >= .0005f) {
            out.moveTo(winId, u, v, rebase);
            cursorX = u;
            cursorY = v;
        }
        return false;
    }
}
