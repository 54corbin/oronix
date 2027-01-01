package today.honkai.oronix.input;

import static today.honkai.oronix.input.PhoneGamepadTarget.unidentified;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

public final class PhoneGamepadLogicTest implements PhoneGamepadLogic.Sink, PhoneGamepadLogic.KeyboardMouse {
    private final PhoneGamepadLogic pad = new PhoneGamepadLogic(this, this, new PhoneProfiles(), (snapshot, done) -> {
        throw new AssertionError("unexpected save");
    });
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

    private static boolean visible(Control c, boolean mapped) {
        return mapped ? c != Control.LB && c != Control.RB : !c.isMinecraftOnly();
    }

    private void layouts(boolean mapped) {
        pad.setTarget(unidentified(7, mapped ? "Minecraft" : "Game"), true);
        int[][] sizes = {{360,430,1}, {630,252,1}, {1080,2200,3}, {2200,1080,3},
            {660,310,1}, {360,572,1}, {400,401,2}, {1920,1080,3}, {1024,768,1},
            {2560,720,2}, {800,800,2}, {1349,1000,3}, {1350,1000,3}, {320,160,2}};
        for (int[] size : sizes) {
            int w = size[0], h = size[1];
            pad.layout(w, h, size[2]);
            float handleW = PhoneGamepadLogic.handleWidth(w, h, size[2]);
            float handleH = PhoneGamepadLogic.handleHeight(h, size[2]);
            for (Control c : Control.values()) {
                Pad p = pad.pad(c);
                String label = w + "x" + h + " " + c;
                if (!visible(c, mapped)) {
                    check(p.halfW() == 0 && p.halfH() == 0, label);
                    continue;
                }
                if (mapped && c == Control.RIGHT_STICK) {
                    check(p.halfW() * 2 == w && p.halfH() * 2 == h && p.x() == w / 2f && p.y() == h / 2f,
                        label + " look does not cover screen");
                    continue;
                }
                check(p.halfW() > 0 && p.halfH() > 0 && p.x() >= p.halfW() && p.y() >= p.halfH()
                    && p.x() + p.halfW() <= w && p.y() + p.halfH() <= h, label);
                check(p.y() - p.halfH() >= handleH || Math.abs(p.x() - w / 2f) >= p.halfW() + handleW / 2,
                    label + " behind toolbar handle");
                if (mapped) for (Control other : Control.values()) {
                    if (other == c) break;
                    if (other == Control.RIGHT_STICK || !visible(other, true)) continue;
                    Pad q = pad.pad(other);
                    check(Math.abs(p.x() - q.x()) >= p.halfW() + q.halfW()
                        || Math.abs(p.y() - q.y()) >= p.halfH() + q.halfH(), label + " overlaps " + other);
                }
                if (c != Control.DPAD && c != Control.HOTBAR) {
                    float r = p.halfW();
                    check(r == p.halfH(), label + " unequal radii");
                    check(p.contains(p.x() + .70f * r, p.y() + .70f * r), label + " inside circle");
                    check(!p.contains(p.x() + .72f * r, p.y() + .72f * r), label + " outside circle");
                }
                press(c, 3);
                pad.release(3);
                for (int sign : new int[]{-1, 1}) {
                    check(pad.down(3, p.x() + sign * .99f * p.halfW(), p.y()) && p.pressed(), label + " horizontal");
                    pad.release(3);
                    check(pad.down(3, p.x(), p.y() + sign * .99f * p.halfH()) && p.pressed(), label + " vertical");
                    pad.release(3);
                }
            }
            Pad left = pad.pad(Control.LEFT_STICK), hat = pad.pad(Control.DPAD);
            check(pad.down(1, left.x() + .8f * left.halfW(), left.y() + .8f * left.halfH()) == mapped
                && pad.isLookPointer(1) == mapped && !left.pressed(), "stick corner");
            pad.release(1);
            check(pad.down(1, hat.x() + .9f * hat.halfW(), hat.y() + .9f * hat.halfH()) && hat.pressed(), "hat corner");
            pad.release(1);
        }
        for (int[] size : new int[][]{{0,0}, {500,0}, {0,500}}) {
            pad.layout(size[0], size[1], 1);
            check(!pad.down(1, size[0] / 2f, 0) && frames == 0 && input.isEmpty(), "empty layout or phantom events");
        }
    }

    private void directions() {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Game"), true);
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
            pad.release(31);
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
        pad.setTarget(unidentified(7, "Game"), true);
        press(Control.RIGHT_STICK, 2);
        check(!minePending && !pad.longPress(), "standard stick armed mining");
        pad.release(2);
        press(Control.A, 23);
        check(!pad.down(23, b.x(), b.y()) && !pad.down(1, a.x(), a.y()), "exclusive ownership");
        press(Control.B, 0);
        check(pad.flush() && frames == 1 && events.size() == 2, "one sample");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 1);
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_EAST, 1);
        pad.setTarget(unidentified(7, "Game"), true);
        pad.move(23, b.x(), b.y());
        pad.release(1);
        check(!pad.flush() && a.pressed() && b.pressed(), "retain owners");
        pad.release(0);
        check(pad.flush() && events.size() == 1 && a.pressed(), "independent release");
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_EAST, 0);
        pad.setTarget(unidentified(8, "Game"), true);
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

    private void overlayGestures() {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Game"), true);
        check(!pad.down(1, 960, 450), "empty space must leave the gesture to the underlying app");
        press(Control.A, 2);
        pad.move(2, 960, 450);
        check(pad.pad(Control.A).pressed() && pad.flush(), "a drag out of a button stays on the pad");
        pad.setTarget(unidentified(7, "Minecraft"), true);
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 0);
        check(pad.down(1, 960, 450) && pad.isLookPointer(1), "a late recognized title enables the look plane");
        pad.setTarget(unidentified(7, "Minecraft"), false);
        check(!minePending && !pad.down(1, 960, 450), "an inactive window cannot intercept a new gesture");
    }

    private void fullFrame() {
        pad.layout(1080, 2200, 3);
        pad.setTarget(unidentified(42, "Game"), true);
        for (Control c : Control.values()) {
            if (c.isMinecraftOnly()) continue;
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
    private boolean aiming, minePending;
    private int motions, aimChanges;
    private float travelX, travelY;

    @Override public void key(int win, int code, boolean down) {
        input.add(win + ":k" + code + (down ? "+" : "-"));
    }
    @Override public void button(int win, int code, boolean down) {
        input.add(win + ":b" + code + (down ? "+" : "-"));
    }
    @Override public void modifiers(int win, int mask) { input.add(win + ":mod" + mask); }
    @Override public void wheel(int win, int steps) { input.add(win + ":wheel" + steps); }
    @Override public void setMinePending(boolean pending) { minePending = pending; }
    @Override public void setAiming(boolean active) { aimChanges++; aiming = active; }
    @Override public void move(int win, float dx, float dy) {
        check(win == 7 && (pad.isSwipeLook() || aiming), "unexpected motion to " + win);
        motions++;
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
        pad.release(1);
        pad.flush();
        expectInput("7:" + event + "-");
    }

    private void click(Control c, String event) {
        Pad p = pad.pad(c);
        press(c, 1);
        pad.flush();
        expectInput();
        pad.lift(1, p.x() + 1, p.y());
        pad.flush();
        check(input.equals(List.of("7:" + event + "+", "7:" + event + "-")), "tap order: " + input);
        input.clear();
    }

    private void mappedControls() {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Minecraft 26.4.1"), true);
        hold(Control.A, "k" + KeybindingLogic.EVDEV_SPACE);
        click(Control.X, "k33"); // F
        click(Control.Y, "k18"); // E
        hold(Control.SELECT, "k" + KeybindingLogic.EVDEV_TAB);
        click(Control.CONFIRM, "b" + TrackpadLogic.BTN_LEFT);
        click(Control.START, "k" + KeybindingLogic.EVDEV_ESC);
        hold(Control.R3, "b" + TrackpadLogic.BTN_MIDDLE);
        hold(Control.RT, "b" + TrackpadLogic.BTN_LEFT);
        hold(Control.LT, "b" + TrackpadLogic.BTN_RIGHT);
        press(Control.LEFT_STICK, 1);
        drag(Control.LEFT_STICK, 1, 1, -1);
        expectInput("7:k17+", "7:k32+"); // W+D
        press(Control.B, 2);
        pad.flush();
        expectInput("7:mod" + ModifierRailLogic.MOD_SHIFT);
        press(Control.L3, 3);
        pad.flush();
        expectInput("7:mod" + (ModifierRailLogic.MOD_SHIFT | ModifierRailLogic.MOD_CTRL));
        pad.release(2);
        pad.flush();
        expectInput("7:mod" + ModifierRailLogic.MOD_CTRL);
        drag(Control.LEFT_STICK, 1, -1, 1);
        check(input.indexOf("7:k32-") < input.indexOf("7:k30+")
            && input.indexOf("7:k17-") < input.indexOf("7:k31+"), "release before reversing");
        expectInput("7:k32-", "7:k17-", "7:k30+", "7:k31+"); // A+S
        pad.release(1);
        pad.release(3);
        pad.flush();
        expectInput("7:k30-", "7:k31-", "7:mod0");
        press(Control.DPAD, 1);
        drag(Control.DPAD, 1, -1, -1);
        expectInput("7:k105+", "7:k103+");
        drag(Control.DPAD, 1, 1, 1);
        expectInput("7:k105-", "7:k103-", "7:k106+", "7:k108+");
        pad.release(1);
        pad.flush();
        expectInput("7:k106-", "7:k108-");
        check(frames == 0, "mapped controls leaked into evdev");
    }

    private void geometry(boolean mapped) {
        for (Control c : Control.values()) {
            boolean special = c == Control.HOTBAR || c == Control.LOOK_MODE || c == Control.LOOK_SPEED || c == Control.CONFIRM;
            check(c.isMinecraftOnly() == special, "classification " + c);
            Pad p = pad.pad(c);
            check(visible(c, mapped) ? p.halfW() > 0 && p.halfH() > 0
                : p.halfW() == 0 && p.halfH() == 0, "route geometry " + c);
        }
    }

    private void hotbar(boolean portrait) {
        if (portrait) pad.layout(1080, 2160, 3);
        else pad.layout(660, 310, 1);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        geometry(true);
        Pad bar = pad.pad(Control.HOTBAR);
        float step = (bar.halfW() - bar.halfH()) / 4;
        float x = bar.x() - step, y = bar.y();
        check(step > 0 && !bar.contains(bar.x() + bar.halfW(), y + bar.halfH()), "rounded track ends");
        check(pad.down(1, x, y) && bar.pressed() && !pad.down(2, bar.x(), y), "one hotbar owner");
        check(bar.dx() == 0 && !pad.flush(), "off-center touch switched slots");
        pad.move(1, x, y - 5*step);
        pad.move(1, x + .9f*step, y);
        check(!pad.flush() && bar.dy() == 0 && !pad.longPress(), "vertical travel or jitter");
        pad.move(1, x + 1.1f*step, y);
        check(pad.flush() && !pad.flush(), "one change, no repeat");
        expectInput("7:wheel1");
        pad.move(1, x + .9f*step, y);
        check(!pad.flush(), "jitter reversed a step");
        pad.move(1, x + 3.2f*step, y);
        pad.flush();
        expectInput("7:wheel1", "7:wheel1");
        pad.move(1, x + 2*bar.halfW(), y);
        pad.flush();
        expectInput("7:wheel1");
        check(bar.dx() == 1 && !pad.flush(), "travel limit");
        pad.lift(1, x + 2.8f*step, y);
        expectInput("7:wheel-1");
        check(!bar.pressed() && bar.dx() == 0 && !pad.flush(), "release scrolled back");
        press(Control.HOTBAR, 1);
        pad.lift(1, bar.x() - 2.1f*step, y); // Quick swipe without MOVE.
        expectInput("7:wheel-1", "7:wheel-1");
        press(Control.HOTBAR, 1);
        pad.move(1, x - step, y);
        pad.cancel();
        pad.lift(1, x - step, y);
        check(!bar.pressed() && bar.dx() == 0 && motions == 0 && !aiming && frames == 0,
            "canceled hotbar or leaked look/evdev");
        expectInput();
    }

    private void routing() {
        pad.layout(1920, 900, 3);
        for (String title : new String[]{"Minecraft 26.4.1", "Minecraft 26.4.1 - 单人游戏", "Minecraft* 1.21.4",
                                        "Minecraft 24w14a", "Minecraft: Java Edition", "Minecraft"}) {
            pad.setTarget(unidentified(7, title), true);
            check(pad.isMinecraft(), title);
        }
        for (String title : new String[]{"Minecraft Launcher", "Minecraft 1.21 Guide", "Minecraft Dungeons", "HMCL", "Terminal"}) {
            pad.setTarget(unidentified(7, title), true);
            check(!pad.isMinecraft(), title);
        }
        press(Control.A, 1);
        pad.flush();
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 1);
        pad.selectProfile(PhoneProfiles.MINECRAFT);
        geometry(true);
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 0);
        pad.setTarget(unidentified(7, "Custom title"), false);
        pad.setTarget(unidentified(7, "Custom title"), true);
        check(pad.isMinecraft() && !pad.flush(), "manual mapping lost on modal");
        expectInput();
        click(Control.Y, "k18");
        pad.setTarget(unidentified(8, "Terminal"), true);
        geometry(false);
        check(!pad.isMinecraft() && frames == 2, "manual mapping crossed windows");
    }

    private void walkThresholds() {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Minecraft"), true);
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

    private void tap(Control c) {
        Pad p = pad.pad(c);
        check(pad.down(9, p.x(), p.y()), "tap " + c);
        pad.flush();
        pad.lift(9, p.x(), p.y());
        pad.flush();
        expectInput();
    }

    private static void close(float actual, float expected) {
        check(Math.abs(actual - expected) < Math.abs(expected) * .01f, actual + " vs " + expected);
    }

    private float swipe(int density, int samples) {
        pad.layout(640 * density, 300 * density, density);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        check(pad.isSwipeLook(), "default swipe");
        Pad p = pad.pad(Control.RIGHT_STICK);
        press(Control.RIGHT_STICK, 1);
        pad.flush();
        check(motions == 0, "jump on down");
        for (int i = 1; i <= samples; i++) {
            float d = 16f * density * i / samples;
            pad.move(1, p.x() + 2 * d, p.y() - d);
            pad.flush();
        }
        float distance = travelX;
        check(distance > 0, "swipe direction");
        close(travelY, -distance / 2);
        int before = motions;
        pad.move(1, p.x() + 32 * density, p.y() - 16 * density);
        pad.flush();
        pad.aimFrame(100_000_000L);
        pad.release(1);
        pad.flush();
        press(Control.RIGHT_STICK, 1);
        pad.flush();
        check(motions == before, "stationary or re-touch jump");
        Pad a = pad.pad(Control.A);
        pad.move(1, a.x(), a.y());
        pad.flush();
        pad.release(1);
        pad.flush();
        check(motions > before && aimChanges == 0 && frames == 0, "swipe capture");
        expectInput();
        return distance;
    }

    private void fullscreen() {
        pad.layout(660, 310, 1);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        check(!pad.down(1, -1, 0) && !pad.down(1, Float.NaN, 2), "invalid look contact");
        for (int[] xy : new int[][] {{1,1}, {1,308}, {658,1}, {658,308}, {6,145}, {317,131}}) {
            check(pad.down(3, xy[0], xy[1]) && pad.isLookPointer(3), "missing background");
            check(!pad.down(3, 4, 140) && !pad.down(3, 35, 24), "duplicate look owner");
            int before = motions;
            pad.move(3, 96, 110); // Cross movement stick, hotbar and attack without activating them.
            pad.flush();
            pad.move(3, 330, 280);
            pad.flush();
            pad.lift(3, 78, 30);
            pad.flush();
            check(motions == before + 3 && !pad.isLookPointer(3), "drag lost at button");
            expectInput();
        }
        for (Control c : new Control[] { Control.CONFIRM, Control.Y, Control.X, Control.START,
                Control.LOOK_MODE, Control.LOOK_SPEED }) {
            Pad p = pad.pad(c);
            int before = motions;
            press(c, 2);
            pad.flush();
            pad.move(2, p.x() + 2, p.y());
            pad.flush();
            check(motions == before, "tap jitter moved pointer");
            pad.lift(2, p.x() - 14, p.y() + 7);
            pad.flush();
            check(motions == before + 1 && pad.lookSpeed() == 1 && pad.isSwipeLook(), "button swipe " + c);
            expectInput();
            press(c, 1);
            pad.flush();
            pad.release(1);
            pad.flush();
            check(pad.lookSpeed() == 1 && pad.isSwipeLook(), "canceled mode change");
            expectInput();
        }
        press(Control.RT, 4);
        pad.flush();
        expectInput("7:b272+");
        pad.move(4, 120, 100);
        pad.flush();
        check(pad.isLookPointer(4), "cannot aim while mining");
        check(!minePending && !pad.longPress() && !pad.isMining(), "RT drag armed mining");
        check(!pad.down(5, 330, 150) && !pad.isScrolling(), "mining drag became a scroll");
        tap(Control.CONFIRM); // Shared left mouse button stays down until mining ends.
        pad.cancel();
        expectInput("7:b272-");
        check(pad.down(3, 6, 145), "aim beside left stick");
        press(Control.LEFT_STICK, 4);
        drag(Control.LEFT_STICK, 4, 0, -1);
        expectInput("7:k17+");
        click(Control.CONFIRM, "b272");
        check(pad.isLookPointer(3) && pad.pad(Control.LEFT_STICK).pressed(), "confirm stole another finger");
        pad.cancel();
        expectInput("7:k17-");
        press(Control.CONFIRM, 2);
        pad.setTarget(unidentified(7, "Minecraft"), false);
        pad.lift(2, 492, 219);
        expectInput();
        check(frames == 0, "fullscreen leaked evdev");
    }

    private void mining(boolean stick) {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        if (stick) tap(Control.LOOK_MODE);
        press(Control.RIGHT_STICK, 1);
        pad.move(1, 969, 462); // 15 px = 5 dp from the initial contact.
        pad.flush();
        check(minePending && !pad.isMining(), "threshold disarmed early");
        pad.move(1, 970, 462);
        pad.move(1, 960, 450);
        pad.flush();
        check(!minePending && !pad.longPress(), "return to origin rearmed mining");
        pad.release(1);
        expectInput();

        press(Control.RIGHT_STICK, 1);
        pad.flush();
        check(minePending && pad.longPress() && pad.isMining() && !pad.longPress(), "mine once");
        expectInput("7:b272+");
        int before = motions;
        pad.move(1, 1080, 450);
        pad.flush();
        pad.aimFrame(100_000_000L);
        pad.aimFrame(120_000_000L);
        check(motions > before && pad.isMining(), "turn while mining");
        tap(Control.CONFIRM);
        pad.lift(1, 1080, 450);
        pad.flush();
        check(!pad.isMining() && !minePending && !aiming, "lift ended mining");
        expectInput("7:b272-");
    }

    private void mineOwnership() {
        pad.layout(660, 310, 1);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        for (Runnable interrupt : new Runnable[]{() -> pad.lift(4, 330, 160), pad::cancel,
                () -> pad.setTarget(unidentified(7, "Minecraft"), false), () -> tap(Control.LOOK_MODE),
                () -> pad.selectProfile(PhoneProfiles.STANDARD), () -> pad.editor().begin()}) {
            check(pad.down(4, 330, 160) && minePending, "arm before interruption");
            interrupt.run();
            check(!minePending && !pad.longPress() && !pad.isMining(), "late timer after interruption");
            if (pad.editor().active()) pad.editor().cancel();
            if (!pad.isMinecraft()) pad.selectProfile(PhoneProfiles.MINECRAFT);
            pad.setTarget(unidentified(7, "Minecraft"), true);
            expectInput();
        }
        for (boolean active : new boolean[]{false, true}) {
            check(pad.down(4, 330, 160) && minePending, "arm before scroll");
            if (active) {
                check(pad.longPress(), "mine before scroll");
                expectInput("7:b272+");
            }
            check(pad.down(5, 410, 160) && pad.isScrolling(), "scroll takeover");
            pad.flush();
            if (active) expectInput("7:b272-");
            check(!minePending && !pad.isMining() && !pad.longPress(), "scroll retained mining");
            pad.lift(5, 410, 160);
            pad.flush();
            check(!minePending && !pad.longPress(), "survivor rearmed mining");
            pad.cancel();
            expectInput();
        }
        for (boolean releaseRT : new boolean[]{true, false}) {
            press(Control.LT, 2);
            press(Control.RT, 3);
            pad.flush();
            expectInput("7:b273+", "7:b272+");
            press(Control.RIGHT_STICK, 4);
            check(pad.longPress() && pad.isMining(), "mine alongside RT");
            pad.release(releaseRT ? 3 : 4);
            pad.flush();
            check(pad.isMining() == releaseRT, "shared left button ownership");
            expectInput();
            pad.release(releaseRT ? 4 : 3);
            pad.flush();
            expectInput("7:b272-");
            pad.cancel();
            expectInput("7:b273-");
        }
        for (Runnable stop : new Runnable[]{pad::cancel, () -> pad.layout(310, 660, 1),
                () -> pad.setTarget(unidentified(7, "Minecraft"), false)}) {
            pad.layout(660, 310, 1);
            press(Control.RIGHT_STICK, 4);
            check(pad.longPress(), "mine before interrupt");
            expectInput("7:b272+");
            stop.run();
            check(!minePending && !pad.isMining() && !pad.longPress(), "stale mine after interrupt");
            expectInput("7:b272-");
        }
    }

    private void quickSwipe() {
        pad.layout(660, 310, 1);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        Pad p = pad.pad(Control.RIGHT_STICK);
        press(Control.RIGHT_STICK, 1);
        pad.lift(2, p.x() + 30, p.y());
        check(motions == 0, "another pointer finished swipe");
        pad.lift(1, p.x() + 8, p.y() - 4);
        pad.flush();
        pad.lift(1, p.x() + 16, p.y());
        check(motions == 1 && travelX > 0 && travelY < 0, "missing or repeated lift delta");
        float x = travelX;
        press(Control.RIGHT_STICK, 1);
        pad.move(1, p.x() + 4, p.y());
        pad.flush();
        pad.lift(1, p.x() + 8, p.y());
        pad.cancel();
        close(travelX, 2 * x);
    }

    private void twoFingerScroll(int d, boolean stick, boolean liftFirst) {
        pad.layout(660 * d, 310 * d, d);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        if (stick) tap(Control.LOOK_MODE);
        tap(Control.LOOK_SPEED); // Look sensitivity must not change the wheel threshold.
        check(pad.down(23, 310*d, 160*d), "first background finger");
        pad.move(23, 340*d, 160*d);
        pad.flush();
        check(aiming == stick, "initial aim");
        int before = motions;
        check(pad.down(0, 420*d, 120*d) && pad.isScrolling() && !aiming, "second finger takes over");
        check(pad.isLookPointer(23) && pad.isLookPointer(0) && !pad.down(0, 1, 1)
            && !pad.down(17, 1, 1), "scroll pointer ownership");
        pad.flush();
        pad.aimFrame(100_000_000L);
        pad.aimFrame(120_000_000L);
        // Horizontal travel and opposite vertical movement leave the midpoint unchanged.
        pad.move(0, 620*d, 80*d);
        pad.move(23, 100*d, 200*d);
        pad.flush();
        pad.move(0, Float.NaN, 0);
        pad.move(23, 0, Float.POSITIVE_INFINITY);
        pad.flush();
        expectInput();
        for (int travel : new int[] {4, 12, 23, 28, 48, 0}) {
            pad.move(23, 340*d, (160 - travel)*d);
            pad.move(0, 420*d, (120 - travel)*d);
            pad.flush();
            if (travel == 0) expectInput("7:wheel-2");
            else if (travel >= 24) expectInput("7:wheel1");
            else expectInput();
            check(!pad.flush(), "stationary fingers repeated a notch");
        }
        // The last 24 dp arrive only in POINTER_UP, including a fresh survivor coordinate.
        int remaining = liftFirst ? 0 : 23;
        pad.move(remaining, 370*d, 116*d);
        pad.lift(liftFirst ? 23 : 0, 450*d, 116*d);
        pad.flush();
        expectInput("7:wheel1");
        check(!pad.isScrolling() && pad.isLookPointer(remaining) && !aiming && motions == before,
            "aim leaked during scroll or jumped on handoff");
        pad.move(remaining, 390*d, 116*d);
        pad.flush();
        pad.aimFrame(200_000_000L);
        pad.aimFrame(220_000_000L);
        check(motions == before + 1 && travelX > 0 && travelY == 0, "single finger did not resume aim");
        pad.lift(remaining, 390*d, 116*d);
        pad.flush();
        check(!aiming && !pad.pad(Control.RIGHT_STICK).pressed() && frames == 0, "scroll release");
        expectInput();
    }

    private void scrollOwnership() {
        pad.layout(660, 310, 1);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        press(Control.LEFT_STICK, 1);
        drag(Control.LEFT_STICK, 1, 0, -1);
        press(Control.RT, 2);
        press(Control.HOTBAR, 3);
        pad.flush();
        expectInput("7:k17+", "7:b272+");
        check(pad.down(4, 330, 160) && !pad.isScrolling() && pad.down(5, 410, 160), "independent contacts");
        pad.move(4, 330, 130);
        pad.move(5, 410, 130);
        pad.move(3, 305, 280);
        pad.flush();
        expectInput("7:wheel1", "7:wheel-1");
        pad.move(5, 410, 50);
        pad.release(4); // A canceled pointer does not commit a final step.
        pad.flush();
        check(!pad.isScrolling() && pad.isLookPointer(5) && motions == 0, "canceled finger handoff");
        check(pad.down(4, 330, 160), "rejoin after cancel");
        pad.move(4, 330, 141);
        pad.move(5, 410, 31);
        pad.flush();
        expectInput(); // No remainder from the previous scroll.
        tap(Control.LOOK_MODE);
        check(!pad.isScrolling() && !pad.isLookPointer(4) && !pad.isLookPointer(5), "mode change");
        pad.cancel();
        expectInput("7:k17-", "7:b272-");
        for (Runnable interrupt : new Runnable[] {pad::cancel, () -> pad.layout(310, 660, 1),
                () -> pad.setTarget(unidentified(7, "Minecraft"), false), () -> pad.editor().begin(), () -> pad.selectProfile(PhoneProfiles.STANDARD)}) {
            pad.layout(660, 310, 1);
            pad.setTarget(unidentified(7, "Minecraft"), true);
            check(pad.down(4, 330, 160) && pad.down(5, 410, 160), "scroll before interrupt");
            pad.move(4, 330, 60);
            pad.move(5, 410, 60);
            interrupt.run();
            if (pad.editor().active()) pad.editor().cancel();
            pad.lift(4, 330, 60);
            pad.lift(5, 410, 60);
            pad.flush();
            check(!pad.isScrolling() && !pad.pad(Control.RIGHT_STICK).pressed()
                && !aiming && motions == 0 && frames == 0, "stale scroll after interrupt");
            expectInput();
        }
    }

    private void lookSettings() {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        check(pad.lookSpeed() == 1f && pad.isSwipeLook(), "look defaults");
        for (boolean swipe : new boolean[]{true, false}) {
            float base = 0;
            for (float speed : new float[]{1f, 1.5f, .6f}) {
                check(pad.lookSpeed() == speed, "speed " + speed);
                travelX = 0;
                press(Control.RIGHT_STICK, 1);
                drag(Control.RIGHT_STICK, 1, 1, 0);
                pad.aimFrame(100_000_000L);
                pad.aimFrame(120_000_000L);
                pad.release(1);
                pad.flush();
                if (speed == 1f) base = travelX;
                check(base > 0, "no look motion");
                close(travelX, base * speed);
                tap(Control.LOOK_SPEED);
            }
            check(pad.lookSpeed() == 1f, "speed wrap");
            press(Control.A, 2);
            press(Control.RIGHT_STICK, 1);
            drag(Control.RIGHT_STICK, 1, 1, 0);
            expectInput("7:k57+");
            int before = motions;
            tap(Control.LOOK_MODE);
            check(!pad.pad(Control.RIGHT_STICK).pressed() && !aiming, "look owner retained");
            drag(Control.RIGHT_STICK, 1, -1, 0);
            pad.release(1);
            pad.aimFrame(200_000_000L);
            pad.aimFrame(220_000_000L);
            check(pad.isSwipeLook() != swipe && !aiming && motions == before && pad.pad(Control.A).pressed(),
                "mode switch disturbed ownership");
            pad.release(2);
            pad.flush();
            expectInput("7:k57-");
        }
        tap(Control.LOOK_MODE);
        tap(Control.LOOK_SPEED);
        pad.setTarget(unidentified(8, "Terminal"), true);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        check(!pad.isSwipeLook() && pad.lookSpeed() == 1.5f && frames == 0, "session settings");
    }

    private void interrupted(Runnable interrupt) {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        boolean swipe = pad.isSwipeLook();
        press(Control.A, 1);
        press(Control.RT, 2);
        press(Control.B, 3);
        press(Control.RIGHT_STICK, 4);
        drag(Control.RIGHT_STICK, 4, 1, 0);
        expectInput("7:k57+", "7:b" + TrackpadLogic.BTN_LEFT + "+", "7:mod" + ModifierRailLogic.MOD_SHIFT);
        pad.setTarget(unidentified(7, "Minecraft* 1.21.4"), true);
        check(aiming != swipe && input.isEmpty(), "same route title update");
        int before = motions;
        interrupt.run();
        for (Control c : Control.values()) check(!pad.pad(c).pressed(), "still pressed: " + c);
        expectInput("7:k57-", "7:b" + TrackpadLogic.BTN_LEFT + "-", "7:mod0");
        drag(Control.RIGHT_STICK, 4, -1, 0);
        for (int id = 1; id <= 4; id++) pad.release(id);
        pad.flush();
        pad.aimFrame(100_000_000L);
        pad.aimFrame(120_000_000L);
        check(!aiming && motions == before && frames == 0, "stale input after interruption");
        expectInput();
    }

    private void interruptions(boolean swipe) {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        if (!swipe) tap(Control.LOOK_MODE);
        interrupted(pad::cancel);
        interrupted(() -> pad.layout(900, 1920, 3));
        interrupted(() -> pad.setTarget(unidentified(8, "Minecraft"), true));
        interrupted(() -> pad.setTarget(unidentified(7, "Minecraft Launcher"), true));
        interrupted(() -> {
            pad.setTarget(unidentified(7, "Minecraft"), false);
            Pad a = pad.pad(Control.A);
            check(!pad.down(5, a.x(), a.y()), "modal accepted input");
            pad.setTarget(unidentified(7, "Minecraft"), true);
        });
        check(pad.isSwipeLook() == swipe, "mode lost on interruption");
        interrupted(() -> pad.selectProfile(PhoneProfiles.STANDARD));
        pad.setTarget(unidentified(7, "Minecraft"), true);
        check(!pad.isMinecraft(), "manual evdev override lost");
        press(Control.A, 1);
        pad.flush();
        expect(GamepadLogic.GP_EV_KEY, GamepadLogic.GP_BTN_SOUTH, 1);
        expectInput();
    }

    private float aim(int hz) {
        pad.layout(1920, 900, 3);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        tap(Control.LOOK_MODE);
        Pad p = pad.pad(Control.RIGHT_STICK);
        float x0 = p.x() + p.halfW() / 3, y0 = p.y() - p.halfH() / 4;
        check(pad.down(1, x0, y0), "off-center origin");
        pad.flush();
        pad.aimFrame(900_000_000L);
        pad.aimFrame(920_000_000L);
        check(!aiming && motions == 0, "jump at stick origin");
        drag(Control.RIGHT_STICK, 1, 1, -1);
        check(aiming, "aim not started");
        pad.aimFrame(1_000_000_000L);
        float first = 0;
        for (int i = 1; i <= hz; i++) {
            float x = travelX, y = travelY;
            pad.aimFrame(1_000_000_000L + i * 1_000_000_000L / hz);
            check(travelX > x && travelY < y, "held stick stopped");
            if (i == 1) first = travelX - x;
            if (i == hz) check(travelX - x > first, "no smooth acceleration");
        }
        float distance = travelX;
        pad.aimFrame(3_000_000_000L);
        check(travelX - distance < distance / 2, "unbounded stalled frame");
        int before = motions;
        pad.move(1, x0, y0);
        pad.flush();
        pad.aimFrame(3_010_000_000L);
        check(!aiming && motions == before, "aim after recenter");
        drag(Control.RIGHT_STICK, 1, 1, -1);
        check(aiming, "aim did not resume");
        pad.release(1);
        pad.flush();
        float stopped = travelX;
        pad.aimFrame(3_020_000_000L);
        check(!aiming && travelX == stopped && frames == 0, "aim after release");
        return distance;
    }

    private void steadyStick() {
        pad.layout(660, 310, 1);
        pad.setTarget(unidentified(7, "Minecraft"), true);
        tap(Control.LOOK_MODE);
        Pad p = pad.pad(Control.RIGHT_STICK);
        press(Control.RIGHT_STICK, 1);
        pad.move(1, p.x() + 2, p.y());
        pad.flush();
        check(!aiming, "thumb jitter started a turn");
        long t = 1_000_000_000L;
        pad.move(1, p.x() + 30, p.y());
        pad.flush();
        for (int i = 0; i < 32; i++) pad.aimFrame(t += 10_000_000L);
        float before = travelX;
        pad.aimFrame(t += 10_000_000L);
        float steady = travelX - before;
        check(steady > 0, "held stick stalled");
        for (int dt : new int[]{8, 17, 33, 12, 20}) {
            before = travelX;
            pad.aimFrame(t += dt * 1_000_000L);
            close(travelX - before, steady * dt / 10);
        }
        for (int i = 0; i < 10; i++) {
            pad.move(1, p.x() + (i % 2 == 0 ? 34 : 26), p.y());
            pad.flush();
            before = travelX;
            pad.aimFrame(t += 10_000_000L);
            check(Math.abs(travelX - before - steady) < steady * .04f, "finger jitter changed turn speed abruptly");
        }
        pad.move(1, p.x() - 30, p.y());
        pad.flush();
        before = travelX;
        pad.aimFrame(t + 10_000_000L);
        check(travelX < before, "turn coasted in old direction");
        pad.cancel();
    }

    public static void main(String[] args) {
        new PhoneGamepadLogicTest().layouts(false);
        new PhoneGamepadLogicTest().layouts(true);
        new PhoneGamepadLogicTest().directions();
        new PhoneGamepadLogicTest().ownership();
        new PhoneGamepadLogicTest().overlayGestures();
        new PhoneGamepadLogicTest().fullFrame();
        new PhoneGamepadLogicTest().mappedControls();
        new PhoneGamepadLogicTest().walkThresholds();
        new PhoneGamepadLogicTest().routing();
        new PhoneGamepadLogicTest().hotbar(false);
        new PhoneGamepadLogicTest().hotbar(true);
        float swipe = new PhoneGamepadLogicTest().swipe(1, 1);
        close(new PhoneGamepadLogicTest().swipe(1, 32), swipe);
        close(new PhoneGamepadLogicTest().swipe(3, 32), swipe);
        new PhoneGamepadLogicTest().quickSwipe();
        for (boolean stick : new boolean[] {false, true}) {
            new PhoneGamepadLogicTest().mining(stick);
            new PhoneGamepadLogicTest().twoFingerScroll(1, stick, true);
            new PhoneGamepadLogicTest().twoFingerScroll(3, stick, false);
        }
        new PhoneGamepadLogicTest().mineOwnership();
        new PhoneGamepadLogicTest().scrollOwnership();
        new PhoneGamepadLogicTest().fullscreen();
        new PhoneGamepadLogicTest().steadyStick();
        new PhoneGamepadLogicTest().lookSettings();
        new PhoneGamepadLogicTest().interruptions(true);
        new PhoneGamepadLogicTest().interruptions(false);
        float slow = new PhoneGamepadLogicTest().aim(30);
        float fast = new PhoneGamepadLogicTest().aim(120);
        check(Math.abs(slow - fast) < slow * .01f, "frame-dependent aim");
        System.out.println("PhoneGamepadLogicTest passed");
    }
}
