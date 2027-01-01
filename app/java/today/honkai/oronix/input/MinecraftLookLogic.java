package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** One background finger aims or holds to mine. A second takes over for scrolling. */
final class MinecraftLookLogic {
    private enum Mine { IDLE, PENDING, HELD }
    private static final float[] SPEEDS = {1f, 1.5f, 0.6f};
    private static final float PIXELS_PER_DP = 3.5f;
    private static final float DP_PER_NOTCH = 24f;
    private static final float STICK_PER_SECOND = 900f;
    private static final float FILTER_SECONDS = 0.035f;

    private final PhoneGamepadLogic.KeyboardMouse out;
    private final Pad area;
    private Mine mine = Mine.IDLE;
    private int second = -1;
    private float secondX, secondY, scrollY;
    private boolean swipe = true;
    private int speed;
    private float originX, originY, targetX, targetY, filteredX, filteredY;
    private long lastFrame;

    MinecraftLookLogic(PhoneGamepadLogic.KeyboardMouse out, Pad area) {
        this.out = out;
        this.area = area;
    }

    /** A profile without a mode or speed button must not inherit an inaccessible setting. */
    void configure(boolean hasMode, boolean hasSpeed) {
        if (!hasMode) swipe = true;
        if (!hasSpeed) speed = 0;
    }

    boolean isSwipe() { return swipe; }
    float speed() { return SPEEDS[speed]; }
    float stickX() { return targetX; }
    float stickY() { return targetY; }
    float originX() { return originX; }
    float originY() { return originY; }
    void cycleSpeed() { speed = (speed + 1) % SPEEDS.length; }
    void toggleMode() { cancel(); swipe = !swipe; }
    boolean scrolling() { return second >= 0; }
    boolean owns(int id) { return id >= 0 && (area.owns(id) || id == second); }
    boolean mining() { return mine == Mine.HELD; }

    private void setMine(Mine next) {
        if (next == mine) return;
        boolean pending = mine == Mine.PENDING;
        mine = next;
        if (pending || next == Mine.PENDING) out.setMinePending(next == Mine.PENDING);
    }

    void cancelPendingMine() {
        // Once held, sliding changes the aim without releasing the mouse button.
        if (mine == Mine.PENDING) setMine(Mine.IDLE);
    }

    boolean longPress() {
        if (mine != Mine.PENDING) return false;
        setMine(Mine.HELD);
        return true;
    }

    private void rebase() {
        originX = area.dx();
        originY = area.dy();
    }

    boolean down(int id, float x, float y, boolean fromBackground) {
        if (scrolling()) return false;
        if (!area.pressed()) {
            area.begin(id, x, y);
            rebase();
            if (fromBackground) setMine(Mine.PENDING);
        } else {
            setMine(Mine.IDLE);
            stop();
            second = id;
            secondX = x;
            secondY = y;
            scrollY = midpointY();
        }
        return true;
    }

    void move(int id, float x, float y) {
        if (area.owns(id)) area.update(x, y);
        else if (id == second) {
            secondX = x;
            secondY = y;
        }
    }

    void release(int id) {
        if (!owns(id)) return;
        if (!scrolling()) { cancel(); return; }
        // Either finger can lift first. Never turn the distance between fingers into aim.
        if (area.owns(id)) area.begin(second, secondX, secondY);
        second = -1;
        rebase();
    }

    void cancel() {
        setMine(Mine.IDLE);
        second = -1;
        area.release();
        stop();
    }

    private float midpointY() { return (area.y() + area.dy() + secondY) * .5f; }

    private boolean moving() { return targetX != 0 || targetY != 0; }

    private boolean stop() {
        if (!moving()) return false;
        targetX = targetY = filteredX = filteredY = 0;
        lastFrame = 0;
        out.setAiming(false);
        return true;
    }

    boolean update(int winId, float density) {
        if (!area.pressed()) return false;
        if (scrolling()) {
            // Sample both fingers together. Keep sub-notch travel and match natural touchpad scrolling.
            float notch = DP_PER_NOTCH * density;
            int steps = (int) ((scrollY - midpointY()) / notch);
            if (steps == 0) return false;
            scrollY -= steps * notch;
            out.wheel(winId, steps);
            return true;
        }
        float x = area.dx() - originX, y = area.dy() - originY;
        if (swipe) {
            if (x == 0 && y == 0) return false;
            rebase();
            float gain = PIXELS_PER_DP * speed() / density;
            out.move(winId, x * gain, y * gain);
            return true;
        }

        // Fixed physical throw on phones, also usable in a small split-screen window.
        float radius = Math.min(60f * density, Math.min(area.halfW(), area.halfH()) * 0.9f);
        float dead = Math.min(PhoneGamepadLogic.DRAG_SLOP_DP * density, radius * .25f);
        float length = (float) Math.hypot(x, y);
        if (length <= dead) return stop();
        cancelPendingMine(); // The floating stick's dead zone can be smaller than touch slop.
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
