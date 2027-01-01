package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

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

    private void sample(float wx, float wy) { sample(0, wx, wy); }

    private void sample(int turns, float wx, float wy) {
        time += 10_000_000L;
        pad.gyroSample(time, time, turns, wx, wy);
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
            pad.gyroSample(t, t + (i % 2) * 9_000_000L, 0, 0, -1);
            check(pad.expireGyro(t) == 0, "mouse must not schedule stick timer");
        }
        check(moves == hz && dx > 0 && dy == 0 && frames == 0, "mouse motion");
        return dx;
    }

    private void mouseSafety() {
        start("Minecraft");
        sample(1, 1);
        sample(.005f, .005f);
        pad.gyroSample(time, time, 0, 3, 3);
        pad.gyroSample(time - 1, time, 0, 3, 3);
        pad.gyroSample(time + 100_000_000L, time, 0, 3, 3);
        sample(Float.NaN, 1);
        sample(1, 1);
        pad.gyroSample(time + 10_000_000L, time + 500_000_000L, 0, 1, 1);
        pad.gyroSample(time + 20_000_000L, time + 500_000_000L, 0, 1, 1);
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

    public static void main(String[] args) {
        new PhoneGyroLogicTest().orientation();
        close(new PhoneGyroLogicTest().travel(50), new PhoneGyroLogicTest().travel(100));
        new PhoneGyroLogicTest().mouseSafety();
        new PhoneGyroLogicTest().stick();
        System.out.println("PhoneGyroLogicTest passed");
    }
}
