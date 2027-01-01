package today.honkai.oronix.input;

/** Calibrated angular velocity drives a stick directly, but a mouse by angular travel. */
final class PhoneGyroLogic {
    private static final long TIMEOUT_NS = 80_000_000L;
    private static final float DEAD_ZONE = .015f; // rad/s, reject stationary sensor noise
    private static final float FULL_STICK = 1.5f; // rad/s
    private static final float PIXELS_PER_RADIAN = 900f;
    private final PhoneGamepadLogic.KeyboardMouse out;
    private float gain, stickX, stickY;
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

    /** Returns true only when the evdev axes need a new frame. Rotation is in display quarter turns. */
    boolean sample(int winId, boolean gamepad, long nanos, long now, int turns, float wx, float wy) {
        if (gain == 0 || nanos <= 0 || !Float.isFinite(wx) || !Float.isFinite(wy)) return reset();
        // A stalled event queue can deliver a whole burst of otherwise well-spaced samples.
        if (nanos <= lastSample || now - nanos >= TIMEOUT_NS || nanos - now >= TIMEOUT_NS) return false;
        long elapsed = nanos - lastSample;
        boolean rebase = lastSample == 0 || elapsed > TIMEOUT_NS || rotation != turns;
        lastSample = nanos;
        rotation = turns;
        if (rebase) return stick(0, 0);

        // Sensors stay in the device's natural orientation. Aim along the back camera's
        // direction: positive yaw looks left, positive pitch looks up. Ignore roll.
        float x, y;
        switch (turns) {
            case 0: x = -wy; y = -wx; break;
            case 1: x = -wx; y =  wy; break;
            case 2: x =  wy; y =  wx; break;
            case 3: x =  wx; y = -wy; break;
            default: return reset();
        }
        if (invertY) y = -y;
        float speed = (float) Math.hypot(x, y);
        if (!Float.isFinite(speed) || speed <= DEAD_ZONE) return stick(0, 0);
        float rate = (speed - DEAD_ZONE) * gain;
        if (gamepad) {
            float scale = Math.min(1f, rate / FULL_STICK) / speed;
            return stick(x * scale, y * scale);
        }
        // Integrate event timestamps, not callback arrival times. Bound catch-up after stalls.
        float seconds = Math.min(elapsed, 34_000_000L) * 1e-9f;
        float pixels = Math.min(rate, 8f) * PIXELS_PER_RADIAN * seconds / speed;
        out.move(winId, x * pixels, y * pixels);
        return false;
    }
}
