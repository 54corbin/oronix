package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;
import today.honkai.oronix.input.PhoneGamepadLogic.GyroInput;

/** Drive the live phone pad, including both output sinks, with timestamped gyro samples. */
public final class PhoneGyroLogicTest implements PhoneGamepadLogic.KeyboardMouse, PhoneGamepadLogic.Sink {
    private final PhoneGamepadLogic pad = new PhoneGamepadLogic(this, this, new PhoneProfiles(),
        (profiles, done) -> done.accept(true));
    private long time = 1_000_000_000L;
    private int frames, moves, rx, ry, window;
    private float dx, dy;
    private boolean aHeld;

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void close(float actual, float expected) {
        check(Math.abs(actual - expected) < .002f, actual + " != " + expected);
    }

    @Override public void send(int win, int[] types, int[] codes, int[] values, int n) {
        check(win > 0 && n >= 2 && types[n - 1] == GamepadLogic.GP_EV_SYN, "stick frame");
        for (int i = 0; i < n - 1; ++i) {
            if (types[i] == GamepadLogic.GP_EV_KEY && codes[i] == GamepadLogic.GP_BTN_SOUTH) {
                check(aHeld != (values[i] == 1), "repeated A");
                aHeld = values[i] == 1;
            } else if (types[i] != GamepadLogic.GP_EV_ABS) throw new AssertionError("unexpected key");
            else if (codes[i] == GamepadLogic.GP_ABS_RX) rx = values[i];
            else if (codes[i] == GamepadLogic.GP_ABS_RY) ry = values[i];
            else throw new AssertionError("unrelated axis");
        }
        frames++;
        window = win;
    }

    @Override public void move(int win, float x, float y) {
        check(win > 0 && Float.isFinite(x) && Float.isFinite(y) && (x != 0 || y != 0), "bad motion");
        window = win;
        moves++;
        dx += x;
        dy += y;
    }
    @Override public void key(int win, int code, boolean down) { throw new AssertionError(); }
    @Override public void modifiers(int win, int mask) { throw new AssertionError(); }
    @Override public void button(int win, int code, boolean down) { throw new AssertionError(); }
    @Override public void wheel(int win, int steps) { throw new AssertionError(); }
    @Override public void setAiming(boolean active) { throw new AssertionError(); }
    @Override public void setMinePending(boolean pending) {}

    private void rate(long at, long now, int turns, float wx, float wy) {
        pad.gyroSample(at, now, turns, GyroInput.RELATIVE_RATE, new float[] {wx, wy});
    }

    private void sample(float wx, float wy) { sample(0, wx, wy); }

    private void sample(int turns, float wx, float wy) {
        time += 10_000_000L;
        rate(time, time, turns, wx, wy);
    }

    private void start(String title) {
        pad.setTarget(7, title, true);
        check(!pad.acceptsGyro(), "no layout");
        pad.layout(1920, 900, 3);
        check(pad.acceptsGyro(), "ready");
        sample(1, 1);
        sample(1, 1);
        check(moves == 0 && frames == 0, "off by default");
        pad.configureGyro(1, false);
    }

    private void orientation() {
        start("Minecraft");
        float[][] rates = {{1,-2}, {-2,-1}, {-1,2}, {2,1}};
        float unit = 0;
        for (int turns = 0; turns < 4; ++turns) {
            dx = dy = 0;
            float[] w = rates[turns];
            sample(turns, w[0], w[1]);
            check(moves == turns, "no jump on orientation change");
            sample(turns, w[0], w[1]);
            check(window == 7 && moves == turns + 1 && dx > 0 && dy < 0, "aim right and up");
            if (turns == 0) unit = dx;
            close(dx, unit);
            close(dy, -.5f * unit);
        }
        dx = dy = 0;
        pad.configureGyro(.5f, true);
        sample(1, -2);
        sample(1, -2);
        close(dx, unit * .5f);
        close(dy, unit * .25f);
        check(frames == 0, "mouse profile leaked to evdev");
    }

    private float travel(int hz) {
        start("Game");
        check(pad.selectProfile(PhoneProfiles.KEYBOARD) && !pad.hasLook(), "no touch look required");
        for (int i = 0; i <= hz; ++i) {
            long t = time + i * 1_000_000_000L / hz;
            rate(t, t + (i % 2) * 9_000_000L, 0, 0, -1);
            check(pad.expireGyro(t) == 0, "mouse must not schedule stick timer");
        }
        check(moves == hz && dx > 0 && dy == 0 && frames == 0, "mouse motion");
        return dx;
    }

    private void mouseSafety() {
        start("Minecraft");
        sample(1, 1);
        sample(.005f, .005f);
        rate(time, time, 0, 3, 3);
        rate(time - 1, time, 0, 3, 3);
        rate(time + 100_000_000L, time, 0, 3, 3);
        sample(Float.NaN, 1);
        sample(1, 1);
        rate(time + 10_000_000L, time + 500_000_000L, 0, 1, 1);
        rate(time + 20_000_000L, time + 500_000_000L, 0, 1, 1);
        time += 500_000_000L;
        sample(1, 1);
        check(moves == 0, "stationary jitter, invalid, duplicate or stale samples");
        sample(1, 1);
        check(moves == 1, "fresh sample after gap");
        check(pad.down(1, 900, 450) && pad.down(2, 1000, 450) && pad.isScrolling(), "scroll");
        sample(1, 1);
        pad.release(1);
        sample(1, 1);
        check(moves == 1, "scroll neither aims nor banks motion");
        sample(1, 1);
        check(moves == 2, "resume aim with one finger");
        pad.setTarget(7, "Minecraft", false);
        sample(1, 1);
        sample(1, 1);
        check(!pad.acceptsGyro() && moves == 2, "blur");
        pad.setTarget(8, "Minecraft", true);
        sample(1, 1);
        check(moves == 2, "no motion carried across windows");
        sample(1, 1);
        check(moves == 3 && window == 8, "new target");
        pad.editor().begin();
        sample(1, 1);
        sample(1, 1);
        check(!pad.acceptsGyro() && moves == 3, "editor");
        pad.editor().cancel();
        sample(1, 1);
        pad.configureGyro(0, false);
        sample(1, 1);
        sample(1, 1);
        check(moves == 3, "disable");
    }

    private void stick() {
        start("Game");
        sample(0, -3);
        check(frames == 0 && pad.expireGyro(time) == 0, "first sample");
        sample(0, -3);
        check(frames == 1 && rx == 32767 && ry == 0, "saturate right");
        pad.cancelTouches();
        check(frames == 1, "finger stream must not interrupt gyro");
        Pad a = pad.pad(Control.A), right = pad.pad(Control.RIGHT_STICK);
        check(pad.down(1, a.x(), a.y()) && pad.down(2, right.x(), right.y()), "buttons");
        pad.move(2, right.x(), right.y() + right.halfH());
        pad.flush();
        check(rx == 23170 && ry == 23170 && aHeld, "combined circular stick");
        sample(0, -3);
        check(frames == 2 && pad.expireGyro(time + 70_000_000L) > 0, "renew without duplicate frame");
        check(pad.expireGyro(time + 90_000_000L) == 0 && rx == 0 && ry == 32767 && aHeld,
            "sensor loss restores thumb only");
        time += 90_000_000L;
        sample(0, 1);
        sample(0, 1);
        check(rx < 0 && ry > 0 && aHeld, "gyro resumes");
        pad.configureGyro(0, false);
        check(rx == 0 && ry == 32767 && aHeld, "disabled gyro leaves touch active");
        pad.cancelTouches();
        pad.configureGyro(1, false);
        sample(0, 3);
        sample(0, 3);
        check(rx == -32768 && ry == 0 && !aHeld, "left");
        sample(0, 0);
        check(rx == 0 && ry == 0, "stop without coasting");
        sample(2, 0);
        check(ry == -32768, "up");
        pad.setTarget(8, "Minecraft", true);
        check(window == 7 && ry == 0 && moves == 0, "center on old route");
        sample(1, 0);
        check(moves == 0, "route rebase");
        sample(1, 0);
        check(window == 8 && moves == 1, "switched to mouse");
    }

    private void input(int turns, GyroInput source, float... values) {
        time += 10_000_000L;
        pad.gyroSample(time, time, turns, source, values);
    }

    private void gravity(float gx, float gy) {
        input(0, GyroInput.GRAVITY, gx, gy, (float) Math.sqrt(9.81f * 9.81f - gx * gx - gy * gy));
    }

    private float holdTilt(int hz) {
        start("Game");
        check(pad.selectProfile(PhoneProfiles.KEYBOARD) && !pad.hasLook(), "standalone mouse");
        // Start while already tilted. The first pose must never become the center.
        for (int i = 0; i <= hz; ++i) {
            long t = time + i * 1_000_000_000L / hz;
            pad.gyroSample(t, t, 0, GyroInput.GRAVITY, new float[] {-5, 0, 8.5f});
            check(moves == i && dy == 0, "constant right tilt yields a delta each sample");
            check(pad.expireGyro(t) == 0, "mouse needs no stick timer");
        }
        check(dx > 1000 && frames == 0 && window == 7, "held tilt must not stop at an absolute position");
        time += 1_000_000_000L;
        float end = dx;
        for (int i = 0; i < 30; ++i) gravity(0, 0);
        check(moves == hz && dx == end && dy == 0, "level stops in place without warping back");
        return dx;
    }

    private void tiltMouse() {
        start("Minecraft");
        gravity(0, 0);
        gravity(.2f, -.2f);
        check(moves == 0, "flat phone and minor hand shake");
        gravity(-1, 0);
        float slow = dx;
        gravity(-3, 0);
        float fast = dx - slow;
        check(slow > 0 && fast > slow && dy == 0, "lower right edge moves right, steeper is faster");
        pad.cancelTouches();
        gravity(-3, 0);
        close(dx, slow + 2 * fast);
        gravity(-1, 0);
        close(dx, 2 * (fast + slow));
        gravity(0, 0);
        check(moves == 4, "approaching level does not reverse aim");
        gravity(3, 0);
        close(dx, fast + 2 * slow);
        gravity(0, -3);
        close(dy, -fast);
        gravity(0, 3);
        close(dy, 0);
        dx = dy = 0;
        gravity(-2, -2);
        check(dx > 0 && dy < 0, "diagonal");
        close(dx, -dy);
        pad.configureGyro(.5f, true);
        dx = dy = 0;
        gravity(0, 0);
        gravity(0, -3);
        close(dy, fast * .5f);
        int count = moves;
        check(pad.down(1, 900, 450) && pad.down(2, 1000, 450) && pad.isScrolling(), "scroll");
        gravity(0, -3);
        pad.release(2);
        pad.release(1);
        gravity(0, -3);
        check(moves == count, "scroll pauses without banking motion");
        gravity(0, -3);
        close(dy, fast);
        time += 150_000_000L;
        gravity(0, -3);
        check(moves == count + 1, "gap never adds travel");
        sample(1, 1);
        sample(0, 0);
        check(moves == count + 1, "relative mode drops tilt immediately");
        pad.setTarget(7, "Minecraft", false);
        gravity(0, 3);
        gravity(0, 3);
        check(moves == count + 1, "no tilt motion on blur");
        pad.setTarget(9, "Minecraft", true);
        gravity(0, 3);
        gravity(0, 3);
        check(moves == count + 2 && window == 9, "new route uses current tilt");
        pad.configureGyro(0, false);
        gravity(0, 3);
        gravity(0, 3);
        check(moves == count + 2, "disabled");
    }

    private void tiltOrientation() {
        start("Minecraft");
        float[][] right = {{-3,0}, {0,3}, {3,0}, {0,-3}};
        for (int turns = 0; turns < 4; ++turns) {
            dx = dy = 0;
            float[] g = right[turns];
            input(turns, GyroInput.GRAVITY, g[0], g[1], 9.3f);
            check(moves == turns, "don't integrate across display changes");
            input(turns, GyroInput.GRAVITY, g[0], g[1], 9.3f);
            check(dx > 0 && dy == 0 && moves == turns + 1, "right in each orientation");
        }
        input(3, GyroInput.GRAVITY, 0, -3);
        input(3, GyroInput.GRAVITY, 0, -3, Float.NaN);
        input(3, GyroInput.GRAVITY, 0, 0, 0);
        input(3, GyroInput.GRAVITY, 1, 20, 10);
        check(moves == 4, "incomplete, invalid or implausible gravity ignored");
    }

    private void tiltStick() {
        start("Game");
        gravity(0, -5);
        check(ry == -32768 && rx == 0, "tilted on entry already deflects the stick");
        gravity(0, 0);
        check(ry == 0, "flat stops");
        Pad right = pad.pad(Control.RIGHT_STICK);
        check(pad.down(2, right.x(), right.y()), "thumb down");
        pad.move(2, right.x() + right.halfW(), right.y());
        pad.flush();
        gravity(0, 5);
        check(rx == 23170 && ry == 23170, "thumb plus tilt");
        int count = frames;
        for (int i = 0; i < 100; i++) gravity(0, 5);
        check(frames == count && pad.expireGyro(time + 60_000_000L) > 0, "tilt keeps axis held");
        check(pad.expireGyro(time + 90_000_000L) == 0 && rx == 32767 && ry == 0, "loss restores thumb only");
        time += 90_000_000L;
        gravity(0, 5);
        check(rx == 23170 && ry == 23170, "no calibration on resume");
        gravity(0, 0);
        check(rx == 32767 && ry == 0, "level retains thumb");
        pad.cancelTouches();
        gravity(0, 2);
        check(ry > 0 && ry < 32767, "partial tilt");
        sample(1, 1);
        check(rx == 0 && ry == 0 && moves == 0, "switching modes releases the held tilt");
    }

    private void tiltFallback() {
        start("Minecraft");
        for (int i = 0; i < 25; ++i) input(0, GyroInput.ACCELEROMETER, -3, 0, 9.3f);
        check(dx > 0 && dy == 0 && moves >= 20, "raw accelerometer sustains motion");
        int count = moves;
        input(0, GyroInput.ACCELEROMETER, 0, 0, 9.81f);
        input(0, GyroInput.ACCELEROMETER, .1f, -.1f, 9.81f);
        check(moves == count, "no smoothing tail at level");
        dx = 0;
        for (int i = 0; i < 15; ++i) input(0, GyroInput.ACCELEROMETER, 3, 0, 9.3f);
        check(dx < 0 && dy == 0, "fallback reverses direction");
        dx = 0;
        input(0, GyroInput.ACCELEROMETER, -3, 0, 9.3f);
        check(dx >= 0, "never keep moving against a reversed tilt");
        input(0, GyroInput.ACCELEROMETER, 0, 0, 0);
        input(0, GyroInput.ACCELEROMETER, -3, 0, 9.3f);
        check(dx >= 0, "free fall clears the filter");
    }

    public static void main(String[] args) {
        new PhoneGyroLogicTest().orientation();
        close(new PhoneGyroLogicTest().travel(50), new PhoneGyroLogicTest().travel(100));
        new PhoneGyroLogicTest().mouseSafety();
        new PhoneGyroLogicTest().stick();
        close(new PhoneGyroLogicTest().holdTilt(50), new PhoneGyroLogicTest().holdTilt(100));
        new PhoneGyroLogicTest().tiltMouse();
        new PhoneGyroLogicTest().tiltOrientation();
        new PhoneGyroLogicTest().tiltStick();
        new PhoneGyroLogicTest().tiltFallback();
        System.out.println("PhoneGyroLogicTest passed");
    }
}
