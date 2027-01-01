package today.honkai.oronix.input;

import java.util.ArrayList;
import java.util.List;

public final class PhoneGamepadOutputTest implements PhoneGamepadLogic.KeyboardMouse, PhoneGamepadLogic.Sink {
    private final PhoneGamepadOutput output = new PhoneGamepadOutput(this, this);
    private final List<String> events = new ArrayList<>();

    @Override public void key(int win, int code, boolean down) { record(win, "k" + code + (down ? "+" : "-")); }
    @Override public void button(int win, int code, boolean down) { record(win, "b" + code + (down ? "+" : "-")); }
    @Override public void modifiers(int win, int mask) { record(win, "m" + mask); }
    @Override public void wheel(int win, int steps) { record(win, "w" + steps); }
    @Override public void move(int win, float x, float y) { throw new AssertionError(); }
    @Override public void moveTo(int win, float x, float y, boolean rebase) { throw new AssertionError(); }
    @Override public void setAiming(boolean active) { throw new AssertionError(); }
    @Override public void setMinePending(boolean pending) { throw new AssertionError(); }
    @Override public void send(int win, int[] type, int[] code, int[] value, int count) {
        if (count > 32 || count < 2) throw new AssertionError(count);
        StringBuilder frame = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (type[i] == GamepadLogic.GP_EV_SYN) {
                if (i != count - 1 || code[i] != GamepadLogic.GP_SYN_REPORT || value[i] != 0)
                    throw new AssertionError("bad sync");
                frame.append("syn");
            } else {
                frame.append(type[i]).append(':').append(code[i]).append('=').append(value[i]).append(' ');
            }
        }
        record(win, frame.toString());
    }

    private void record(int win, String event) {
        if (win != 7) throw new AssertionError(win);
        events.add(event);
    }

    private void expect(String... expected) {
        if (!events.equals(List.of(expected))) throw new AssertionError(events + " vs " + List.of(expected));
        events.clear();
    }

    private void sample(boolean pad, boolean mining, PhoneBinding... bindings) {
        output.begin();
        for (PhoneBinding b : bindings) output.hold(b);
        int before = events.size();
        boolean changed = output.flush(7, pad, null, 0, 0, null, mining);
        if (changed != (before != events.size())) throw new AssertionError("wrong flush result");
    }

    private void keyboard() {
        PhoneBinding w = PhoneBinding.key(17, 0), sprint = PhoneBinding.key(17, ModifierRailLogic.MOD_SHIFT);
        PhoneBinding ctrl = PhoneBinding.modifier(ModifierRailLogic.MOD_CTRL);
        sample(false, false, sprint, w, sprint);
        expect("m1", "k17+");
        output.tap(7, PhoneBinding.key(17, ModifierRailLogic.MOD_ALT));
        sample(false, false, w);
        expect("m0");
        sample(false, false, w, sprint);
        sample(false, false, sprint);
        expect("m1");
        sample(false, false, ctrl, PhoneBinding.key(31, 0));
        expect("k17-", "m4", "k31+");
        output.tap(7, ctrl);
        output.tap(7, sprint);
        expect("m5", "k17+", "k17-", "m4");
        sample(false, false);
        expect("k31-", "m0");
        output.tap(7, ctrl);
        expect("m4", "m0"); // Ctrl mask 4 must not collide with the '3' key.
        sample(false, false, PhoneBinding.key(4, 0));
        output.tap(7, ctrl);
        sample(false, false);
        expect("k4+", "m4", "m0", "k4-");
    }

    private void mouse() {
        PhoneBinding attack = PhoneBinding.mouse(TrackpadLogic.BTN_LEFT);
        sample(false, true);
        sample(false, true, attack, attack);
        sample(false, false, attack);
        output.tap(7, attack);
        output.tap(7, PhoneBinding.wheel(-1));
        sample(false, false);
        output.tap(7, attack);
        expect("b272+", "w-1", "b272-", "b272+", "b272-");
    }

    private void gamepad() {
        PhoneBinding a = PhoneBinding.pad(GamepadLogic.GP_BTN_SOUTH);
        PhoneBinding rt = PhoneBinding.pad(GamepadLogic.GP_BTN_TR2);
        sample(true, false, a, a);
        sample(true, false, a);
        output.tap(7, a);
        output.tap(7, rt);
        sample(true, false, a);
        expect("1:304=1 syn", "3:5=1023 1:313=1 syn", "3:5=0 1:313=0 syn");
        sample(true, false, rt, rt);
        output.tap(7, rt);
        sample(true, false, rt);
        sample(true, false);
        expect("1:304=0 3:5=1023 1:313=1 syn", "3:5=0 1:313=0 syn");
        output.tap(7, a);
        expect("1:304=1 syn", "1:304=0 syn");
    }

    public static void main(String[] args) {
        PhoneGamepadOutputTest test = new PhoneGamepadOutputTest();
        test.keyboard();
        test.mouse();
        test.gamepad();
    }
}
