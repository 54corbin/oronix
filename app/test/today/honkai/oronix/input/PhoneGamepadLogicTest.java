package today.honkai.oronix.input;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

public final class PhoneGamepadLogicTest implements PhoneGamepadLogic.Sink, PhoneGamepadLogic.KeyboardMouse {
    private final PhoneGamepadLogic pad = new PhoneGamepadLogic(this, this);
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
        pad.setTarget(7, "Game", true);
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
        pad.setTarget(7, "Game", true);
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
        pad.setTarget(7, "Game", true);
        press(Control.A, 23);
        check(!pad.down(23, b.x(), b.y()) && !pad.down(1, a.x(), a.y()), "exclusive ownership");
        press(Control.B, 0);
        check(pad.flush() && frames == 1 && events.size() == 2, "one sample");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 1);
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_EAST, 1);
        pad.setTarget(7, "Game", true);
        pad.move(23, b.x(), b.y());
        pad.up(1);
        check(!pad.flush() && a.pressed() && b.pressed(), "retain owners");
        pad.up(0);
        check(pad.flush() && events.size() == 1 && a.pressed(), "independent release");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_EAST, 0);
        pad.setTarget(8, "Game", true);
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
        pad.setTarget(42, "Game", true);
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

    private final List<String> input = new ArrayList<>();
    private boolean aiming;
    private float travelX, travelY;

    @Override public void key(int win, int code, boolean down) {
        input.add(win + ":k" + code + (down ? "+" : "-"));
    }
    @Override public void button(int win, int code, boolean down) {
        input.add(win + ":b" + code + (down ? "+" : "-"));
    }
    @Override public void modifiers(int win, int mask) { input.add(win + ":mod" + mask); }
    @Override public void wheel(int win, int steps) { input.add(win + ":wheel" + steps); }
    @Override public void setAiming(boolean active) { aiming = active; }
    @Override public void move(int win, float dx, float dy) {
        check(win == 7 && aiming, "unexpected motion to " + win);
        travelX += dx;
        travelY += dy;
    }

    private void expectInput(String... expected) {
        List<String> wanted = List.of(expected);
        check(input.size() == wanted.size() && input.containsAll(wanted), wanted + " vs " + input);
        input.clear();
    }

    private void drag(Control c, int id, int x, int y) {
        Pad p = pad.pad(c);
        pad.move(id, p.x() + x * p.halfW(), p.y() + y * p.halfH());
        pad.flush();
    }

    private void hold(Control c, String event) {
        press(c, 1);
        pad.flush();
        expectInput("7:" + event + "+");
        pad.flush();
        expectInput();
        pad.up(1);
        pad.flush();
        expectInput("7:" + event + "-");
    }

    private void mappedControls() {
        pad.layout(1920, 900, 3);
        pad.setTarget(7, "Minecraft 26.4.1", true);
        hold(Control.A, "k" + KeybindingLogic.EVDEV_SPACE);
        hold(Control.X, "k33"); // F
        hold(Control.Y, "k18"); // E
        hold(Control.SELECT, "k" + KeybindingLogic.EVDEV_TAB);
        hold(Control.START, "k" + KeybindingLogic.EVDEV_ESC);
        hold(Control.R3, "b" + TrackpadLogic.BTN_MIDDLE);
        hold(Control.RT, "b" + TrackpadLogic.BTN_LEFT);
        hold(Control.LT, "b" + TrackpadLogic.BTN_RIGHT);
        for (Control c : new Control[]{Control.LB, Control.RB}) {
            for (int i = 0; i < 2; i++) {
                press(c, 1);
                pad.flush();
                expectInput(c == Control.LB ? "7:wheel-1" : "7:wheel1");
                pad.flush();
                pad.up(1);
                pad.flush();
                expectInput();
            }
        }
        press(Control.LEFT_STICK, 1);
        drag(Control.LEFT_STICK, 1, 1, -1);
        expectInput("7:k17+", "7:k32+"); // W+D
        press(Control.B, 2);
        pad.flush();
        expectInput("7:mod" + ModifierRailLogic.MOD_SHIFT);
        press(Control.L3, 3);
        pad.flush();
        expectInput("7:mod" + (ModifierRailLogic.MOD_SHIFT | ModifierRailLogic.MOD_CTRL));
        pad.up(2);
        pad.flush();
        expectInput("7:mod" + ModifierRailLogic.MOD_CTRL);
        drag(Control.LEFT_STICK, 1, -1, 1);
        check(input.indexOf("7:k32-") < input.indexOf("7:k30+")
            && input.indexOf("7:k17-") < input.indexOf("7:k31+"), "release before reversing");
        expectInput("7:k32-", "7:k17-", "7:k30+", "7:k31+"); // A+S
        pad.up(1);
        pad.up(3);
        pad.flush();
        expectInput("7:k30-", "7:k31-", "7:mod0");
        press(Control.DPAD, 1);
        drag(Control.DPAD, 1, -1, -1);
        expectInput("7:k105+", "7:k103+");
        drag(Control.DPAD, 1, 1, 1);
        expectInput("7:k105-", "7:k103-", "7:k106+", "7:k108+");
        pad.up(1);
        pad.flush();
        expectInput("7:k106-", "7:k108-");
        check(frames == 0, "mapped controls leaked into evdev");
    }

    private void routing() {
        pad.layout(1920, 900, 3);
        for (String title : new String[]{"Minecraft 26.4.1", "Minecraft 26.4.1 - 单人游戏", "Minecraft* 1.21.4",
                                        "Minecraft 24w14a", "Minecraft: Java Edition", "Minecraft"}) {
            pad.setTarget(7, title, true);
            check(pad.isMinecraft(), title);
        }
        for (String title : new String[]{"Minecraft Launcher", "Minecraft 1.21 Guide", "Minecraft Dungeons", "HMCL", "Terminal"}) {
            pad.setTarget(7, title, true);
            check(!pad.isMinecraft(), title);
        }
        press(Control.A, 1);
        pad.flush();
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 1);
        pad.toggleMinecraft();
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 0);
        pad.setTarget(7, "Custom title", false);
        pad.setTarget(7, "Custom title", true);
        check(pad.isMinecraft() && !pad.flush(), "manual mapping lost on modal");
        expectInput();
        hold(Control.Y, "k18");
        pad.setTarget(8, "Terminal", true);
        check(!pad.isMinecraft() && frames == 2, "manual mapping crossed windows");
    }

    private void walkThresholds() {
        pad.layout(1920, 900, 3);
        pad.setTarget(7, "Minecraft", true);
        press(Control.LEFT_STICK, 1);
        Pad left = pad.pad(Control.LEFT_STICK);
        for (float offset : new float[]{.22f, .30f, .22f, .18f}) {
            pad.move(1, left.x() + offset * left.halfW(), left.y());
            pad.flush();
            if (offset == .30f) expectInput("7:k32+");
            else if (offset == .18f) expectInput("7:k32-");
            else expectInput(); // Same small deflection must not start or interrupt a walk.
        }
    }

    private void interrupted(Runnable interrupt) {
        pad.layout(1920, 900, 3);
        pad.setTarget(7, "Minecraft", true);
        press(Control.Y, 1);
        press(Control.RT, 2);
        press(Control.B, 3);
        press(Control.RIGHT_STICK, 4);
        drag(Control.RIGHT_STICK, 4, 1, 0);
        expectInput("7:k18+", "7:b" + TrackpadLogic.BTN_LEFT + "+", "7:mod" + ModifierRailLogic.MOD_SHIFT);
        pad.setTarget(7, "Minecraft* 1.21.4", true);
        check(aiming && input.isEmpty(), "same route title update");
        interrupt.run();
        for (Control c : Control.values()) check(!pad.pad(c).pressed(), "still pressed: " + c);
        expectInput("7:k18-", "7:b" + TrackpadLogic.BTN_LEFT + "-", "7:mod0");
        drag(Control.RIGHT_STICK, 4, -1, 0);
        for (int id = 1; id <= 4; id++) pad.up(id);
        pad.flush();
        pad.aimFrame(100_000_000L);
        pad.aimFrame(120_000_000L);
        check(!aiming && travelX == 0 && frames == 0, "stale input after interruption");
        expectInput();
    }

    private void interruptions() {
        interrupted(() -> pad.layout(900, 1920, 3));
        interrupted(() -> pad.setTarget(8, "Minecraft", true));
        interrupted(() -> pad.setTarget(7, "Minecraft Launcher", true));
        interrupted(() -> {
            pad.setTarget(7, "Minecraft", false);
            Pad a = pad.pad(Control.A);
            check(!pad.down(5, a.x(), a.y()), "modal accepted input");
            pad.setTarget(7, "Minecraft", true);
        });
        interrupted(pad::toggleMinecraft);
        pad.setTarget(7, "Minecraft", true);
        check(!pad.isMinecraft(), "manual evdev override lost");
        press(Control.A, 1);
        pad.flush();
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 1);
        expectInput();
    }

    private float aim(int hz) {
        pad.layout(1920, 900, 3);
        pad.setTarget(7, "Minecraft", true);
        press(Control.RIGHT_STICK, 1);
        drag(Control.RIGHT_STICK, 1, 1, -1);
        check(aiming, "aim not started");
        pad.aimFrame(1_000_000_000L);
        for (int i = 1; i <= hz; i++) {
            float x = travelX, y = travelY;
            pad.aimFrame(1_000_000_000L + i * 1_000_000_000L / hz);
            check(travelX > x && travelY < y, "held stick stopped");
        }
        float distance = travelX;
        pad.aimFrame(3_000_000_000L);
        check(travelX - distance < distance / 2, "unbounded stalled frame");
        pad.up(1);
        pad.flush();
        float stopped = travelX;
        pad.aimFrame(3_020_000_000L);
        check(!aiming && travelX == stopped && frames == 0, "aim after release");
        return distance;
    }

    public static void main(String[] args) {
        new PhoneGamepadLogicTest().layouts();
        new PhoneGamepadLogicTest().directions();
        new PhoneGamepadLogicTest().ownership();
        new PhoneGamepadLogicTest().fullFrame();
        new PhoneGamepadLogicTest().mappedControls();
        new PhoneGamepadLogicTest().walkThresholds();
        new PhoneGamepadLogicTest().routing();
        new PhoneGamepadLogicTest().interruptions();
        float slow = new PhoneGamepadLogicTest().aim(30);
        float fast = new PhoneGamepadLogicTest().aim(120);
        check(Math.abs(slow - fast) < slow * .01f, "frame-dependent aim");
        System.out.println("PhoneGamepadLogicTest passed");
    }
}
