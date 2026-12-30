package today.honkai.oronix.input;

import java.util.HashMap;
import java.util.Map;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

public final class PhoneGamepadLogicTest implements PhoneGamepadLogic.Sink {
    private final PhoneGamepadLogic pad = new PhoneGamepadLogic(this);
    private final Map<Integer, Integer> events = new HashMap<>();
    private int frames, window;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    @Override public void send(int target, int[] types, int[] codes, int[] values, int count) {
        int last = count - 1;
        check(last > 0 && types[last] == GamepadLogic.GP_EV_SYN
            && codes[last] == GamepadLogic.GP_SYN_REPORT && values[last] == 0, "missing SYN_REPORT");
        events.clear();
        for (int i = 0; i < last; i++) {
            check(types[i] == GamepadLogic.GP_EV_KEY || types[i] == GamepadLogic.GP_EV_ABS, "event type");
            check(events.put((types[i] << 16) | codes[i], values[i]) == null, "duplicate channel");
        }
        window = target;
        frames++;
    }

    private void expect(int type, int code, int value) {
        check(Integer.valueOf(value).equals(events.get((type << 16) | code)),
            "expected " + type + ":" + code + "=" + value + " in " + events);
    }

    private void press(Control c, int id) {
        Pad p = pad.pad(c);
        check(pad.down(id, p.x(), p.y()) && p.pressed(), "press " + c);
    }

    private void layouts() {
        pad.setTarget(7);
        int[][] sizes = {{360,430,1}, {630,252,1}, {1080,2200,3}, {2200,1080,3},
            {2560,720,2}, {800,800,2}, {1349,1000,3}, {1350,1000,3}, {320,160,2}};
        for (int[] size : sizes) {
            int w = size[0], h = size[1];
            pad.layout(w, h, size[2]);
            for (Control c : Control.values()) {
                Pad p = pad.pad(c);
                String label = w + "x" + h + " " + c;
                check(p.halfW() > 0 && p.halfH() > 0 && p.x() >= p.halfW() && p.y() >= p.halfH()
                    && p.x() + p.halfW() <= w && p.y() + p.halfH() <= h, label);
                press(c, 3);
                pad.up(3);
                for (int sign : new int[]{-1, 1}) {
                    check(pad.down(3, p.x() + sign * .99f * p.halfW(), p.y()) && p.pressed(), label + " horizontal");
                    pad.up(3);
                    check(pad.down(3, p.x(), p.y() + sign * .99f * p.halfH()) && p.pressed(), label + " vertical");
                    pad.up(3);
                }
            }
            Pad left = pad.pad(Control.LEFT_STICK), hat = pad.pad(Control.DPAD);
            check(!pad.down(1, left.x() + .8f * left.halfW(), left.y() + .8f * left.halfH()), "stick corner");
            check(pad.down(1, hat.x() + .9f * hat.halfW(), hat.y() + .9f * hat.halfH()) && hat.pressed(), "hat corner");
            pad.up(1);
        }
        pad.layout(0, 0, 1);
        check(!pad.down(1, 0, 0) && frames == 0, "empty layout or phantom events");
    }

    private void directions() {
        pad.layout(1920, 900, 3);
        pad.setTarget(7);
        for (Control c : new Control[]{Control.LEFT_STICK, Control.RIGHT_STICK, Control.DPAD}) {
            Pad p = pad.pad(c);
            boolean hat = c == Control.DPAD;
            int ax = hat ? GamepadLogic.GP_ABS_HAT0X : c == Control.LEFT_STICK ? GamepadLogic.GP_ABS_X : GamepadLogic.GP_ABS_RX;
            int ay = hat ? GamepadLogic.GP_ABS_HAT0Y : c == Control.LEFT_STICK ? GamepadLogic.GP_ABS_Y : GamepadLogic.GP_ABS_RY;
            press(c, 31);
            pad.move(31, p.x() + p.halfW() * .15f, p.y());
            check(pad.flush() == !hat, "distinct dead zones " + c);
            pad.move(31, p.x(), p.y());
            pad.flush();
            for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) {
                if (x == 0 && y == 0) continue;
                pad.move(31, p.x() + 2 * x * p.halfW(), p.y() + 2 * y * p.halfH());
                check(pad.flush() && events.size() == Math.abs(x) + Math.abs(y), "direction " + c);
                if (x != 0) expect(GamepadLogic.GP_EV_ABS, ax, axis(x, y, hat));
                if (y != 0) expect(GamepadLogic.GP_EV_ABS, ay, axis(y, x, hat));
                pad.move(31, p.x() + .05f * p.halfW(), p.y());
                check(pad.flush() && events.values().stream().allMatch(v -> v == 0), "recenter " + c);
            }
            pad.up(31);
        }
    }

    private static int axis(int sign, int other, boolean hat) {
        if (hat) return sign;
        return (int) Math.round((sign < 0 ? -32768 : 32767) / Math.hypot(sign, other));
    }

    private void ownership() {
        pad.layout(1080, 2200, 3);
        Pad a = pad.pad(Control.A), b = pad.pad(Control.B);
        check(!pad.down(0, a.x(), a.y()), "no target");
        pad.setTarget(7);
        press(Control.A, 23);
        check(!pad.down(23, b.x(), b.y()) && !pad.down(1, a.x(), a.y()), "exclusive ownership");
        press(Control.B, 0);
        check(pad.flush() && frames == 1 && events.size() == 2, "one sample");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 1);
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_EAST, 1);
        pad.setTarget(7);
        pad.move(23, b.x(), b.y());
        pad.up(1);
        check(!pad.flush() && a.pressed() && b.pressed(), "retain owners");
        pad.up(0);
        check(pad.flush() && events.size() == 1 && a.pressed(), "independent release");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_EAST, 0);
        pad.setTarget(8);
        check(window == 7 && frames == 3 && !a.pressed(), "release old target");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 0);
        pad.move(23, a.x(), a.y());
        check(!pad.flush(), "stale pointer");
        press(Control.LT, 23);
        check(pad.flush() && window == 8 && events.size() == 2, "trigger press");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_TL2, 1);
        expect(GamepadLogic.GP_EV_ABS, GamepadLogic.GP_ABS_Z, GamepadLogic.TRIGGER_MAX);
        pad.layout(2200, 1080, 3);
        check(frames == 5 && window == 8 && !pad.pad(Control.LT).pressed(), "rotation");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_TL2, 0);
        expect(GamepadLogic.GP_EV_ABS, GamepadLogic.GP_ABS_Z, 0);
    }

    private void fullFrame() {
        pad.layout(1080, 2200, 3);
        pad.setTarget(42);
        for (Control c : Control.values()) {
            press(c, c.ordinal());
            Pad p = pad.pad(c);
            pad.move(c.ordinal(), p.x() + p.halfW(), p.y() + p.halfH());
        }
        check(pad.flush() && frames == 1 && events.size() == 20, "full press frame");
        int[] keys = {GamepadLogic.GP_BTN_SOUTH, GamepadLogic.GP_BTN_EAST, GamepadLogic.GP_BTN_NORTH,
            GamepadLogic.GP_BTN_WEST, GamepadLogic.GP_BTN_TL, GamepadLogic.GP_BTN_TR,
            GamepadLogic.GP_BTN_TL2, GamepadLogic.GP_BTN_TR2, GamepadLogic.GP_BTN_THUMBL,
            GamepadLogic.GP_BTN_THUMBR, GamepadLogic.GP_BTN_SELECT, GamepadLogic.GP_BTN_START};
        for (int key : keys) expect(GamepadLogic.GP_EV_KEY, key, 1);
        expect(GamepadLogic.GP_EV_ABS, GamepadLogic.GP_ABS_RZ, GamepadLogic.TRIGGER_MAX);
        Map<Integer, Integer> pressed = new HashMap<>(events);
        check(!pad.flush(), "unchanged sample");
        pad.cancel();
        check(frames == 2 && events.keySet().equals(pressed.keySet())
            && events.values().stream().allMatch(v -> v == 0), "full release frame");
        for (Control c : Control.values()) check(!pad.pad(c).pressed(), "cancel " + c);
        pad.cancel();
        check(!pad.flush() && frames == 2, "idempotent cancel");
    }

    public static void main(String[] args) {
        new PhoneGamepadLogicTest().layouts();
        new PhoneGamepadLogicTest().directions();
        new PhoneGamepadLogicTest().ownership();
        new PhoneGamepadLogicTest().fullFrame();
        System.out.println("PhoneGamepadLogicTest passed");
    }
}
