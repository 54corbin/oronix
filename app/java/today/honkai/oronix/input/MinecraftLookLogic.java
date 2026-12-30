package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** The look surface owns one finger. Swipe measures travel, stick measures displacement from landing. */
final class MinecraftLookLogic {
    private static final float[] SPEEDS = {1f, 1.5f, 0.6f};
    private static final float PIXELS_PER_DP = 3.5f;
    private static final float STICK_PER_SECOND = 900f;
    private static final float FILTER_SECONDS = 0.035f;

    private final PhoneGamepadLogic.KeyboardMouse out;
    private boolean swipe = true;
    private int speed;
    private float originX, originY, targetX, targetY, filteredX, filteredY;
    private long lastFrame;

    MinecraftLookLogic(PhoneGamepadLogic.KeyboardMouse out) { this.out = out; }

    boolean isSwipe() { return swipe; }
    float speed() { return SPEEDS[speed]; }
    float stickX() { return targetX; }
    float stickY() { return targetY; }
    float originX() { return originX; }
    float originY() { return originY; }
    void cycleSpeed() { speed = (speed + 1) % SPEEDS.length; }
    void toggleMode() { stop(); swipe = !swipe; }

    void begin(Pad area) {
        originX = area.dx();
        originY = area.dy();
    }

    private boolean moving() { return targetX != 0 || targetY != 0; }

    private boolean stop() {
        if (!moving()) return false;
        targetX = targetY = filteredX = filteredY = 0;
        lastFrame = 0;
        out.setAiming(false);
        return true;
    }

    boolean update(int winId, Pad area, float density) {
        if (!area.pressed()) return stop();
        float x = area.dx() - originX, y = area.dy() - originY;
        if (swipe) {
            if (x == 0 && y == 0) return false;
            begin(area);
            float gain = PIXELS_PER_DP * speed() / density;
            out.move(winId, x * gain, y * gain);
            return true;
        }

        // Fixed physical throw on phones, also usable in a small split-screen window.
        float radius = Math.min(60f * density, Math.min(area.halfW(), area.halfH()) * 0.9f);
        float dead = radius * 0.08f;
        float length = (float) Math.hypot(x, y);
        if (length <= dead) return stop();
        float scale = Math.min(1f, (length - dead) / (radius - dead)) / length;
        x *= scale;
        y *= scale;
        if (targetX == x && targetY == y) return false;
        boolean start = !moving();
        // Don't coast in the old direction after a fast reversal across the center.
        if (x * filteredX + y * filteredY < 0) filteredX = filteredY = 0;
        targetX = x;
        targetY = y;
        if (start) out.setAiming(true);
        return true;
    }

    /** Integrate a first-order filter exactly so 30 and 120 Hz travel the same distance.
     * Never catch up more than one 30 Hz frame after a stall. Release bypasses the filter. */
    void frame(int winId, long nanos) {
        if (!moving() || nanos <= lastFrame) return;
        long elapsed = lastFrame == 0 ? 0 : Math.min(nanos - lastFrame, 34_000_000L);
        lastFrame = nanos;
        if (elapsed == 0) return;
        float dt = elapsed * 1e-9f;
        float alpha = (float) -Math.expm1(-dt / FILTER_SECONDS);
        float changeX = (targetX - filteredX) * alpha;
        float changeY = (targetY - filteredY) * alpha;
        filteredX += changeX;
        filteredY += changeY;
        float gain = STICK_PER_SECOND * speed();
        out.move(winId, (targetX * dt - changeX * FILTER_SECONDS) * gain,
            (targetY * dt - changeY * FILTER_SECONDS) * gain);
    }
}
