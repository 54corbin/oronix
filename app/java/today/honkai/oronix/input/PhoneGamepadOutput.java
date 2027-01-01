package today.honkai.oronix.input;

import java.util.Arrays;
import java.util.List;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** Aggregate each sample before diffing. Key, mouse and pad evdev codes are disjoint. */
final class PhoneGamepadOutput {
    private final PhoneGamepadLogic.Sink sink;
    private final PhoneGamepadLogic.KeyboardMouse out;
    private boolean[] held = new boolean[GamepadLogic.GP_BTN_THUMBR + 1];
    private boolean[] next = new boolean[held.length];
    private int modifiers, nextModifiers;
    private final int[] directions = new int[4];
    private final int[] axes = new int[GamepadLogic.GP_ABS_HAT0Y + 1];
    // 12 keys, 2 triggers, 6 stick/hat axes and a single SYN_REPORT.
    private final int[] types = new int[21], codes = new int[21], values = new int[21];
    private int count;

    PhoneGamepadOutput(PhoneGamepadLogic.Sink sink, PhoneGamepadLogic.KeyboardMouse out) {
        this.sink = sink;
        this.out = out;
    }

    void begin() {
        Arrays.fill(next, false);
        nextModifiers = 0;
    }

    void hold(PhoneBinding b) {
        if (!b.allowsHold()) throw new IllegalArgumentException("Cannot hold wheel");
        if (b.kind == PhoneBinding.Kind.MODIFIER) nextModifiers |= b.code;
        else {
            next[b.code] = true;
            nextModifiers |= b.modifiers;
        }
    }

    boolean flush(int winId, boolean gamepad, Pad left, float rightX, float rightY, Pad hat, boolean mining) {
        boolean changed;
        if (gamepad) {
            List<PhoneBinding> buttons = PhoneBinding.options(true);
            for (int i = 0; i < buttons.size(); i++) {
                int code = buttons.get(i).code;
                if (held[code] != next[code]) button(code, next[code]);
            }
            axis(GamepadLogic.GP_ABS_X, GamepadLogic.normalizeStick(dx(left)));
            axis(GamepadLogic.GP_ABS_Y, GamepadLogic.normalizeStick(dy(left)));
            // The thumb and gyro share one circular stick. Preserve direction at full throw.
            float length = Math.max(1f, (float) Math.hypot(rightX, rightY));
            axis(GamepadLogic.GP_ABS_RX, GamepadLogic.normalizeStick(rightX / length));
            axis(GamepadLogic.GP_ABS_RY, GamepadLogic.normalizeStick(rightY / length));
            axis(GamepadLogic.GP_ABS_HAT0X, (int) dx(hat));
            axis(GamepadLogic.GP_ABS_HAT0Y, (int) dy(hat));
            changed = count != 0;
            if (changed) send(winId);
        } else {
            direction(0, dx(left), 30, 32); // A/D
            direction(1, dy(left), 17, 31); // W/S
            direction(2, dx(hat), 105, 106); // Left/Right
            direction(3, dy(hat), 103, 108); // Up/Down
            next[TrackpadLogic.BTN_LEFT] |= mining;
            changed = keys(winId, false);
            if (modifiers != nextModifiers) {
                modifiers = nextModifiers;
                out.modifiers(winId, modifiers);
                changed = true;
            }
            changed |= keys(winId, true);
        }
        boolean[] old = held;
        held = next;
        next = old;
        return changed;
    }

    private static float dx(Pad pad) { return pad == null ? 0 : pad.dx(); }
    private static float dy(Pad pad) { return pad == null ? 0 : pad.dy(); }

    // Hysteresis belongs to the stick, not a simultaneous button holding the same key.
    private void direction(int axis, float value, int negative, int positive) {
        int code = value < 0 ? negative : positive;
        float threshold = directions[axis] == code ? .20f : .32f;
        directions[axis] = Math.abs(value) >= threshold ? code : 0;
        if (directions[axis] != 0) next[code] = true;
    }

    private boolean keys(int winId, boolean down) {
        boolean changed = false;
        for (int code = 1; code <= TrackpadLogic.BTN_MIDDLE; code++) {
            if (next[code] == down && held[code] != down) {
                press(winId, code, down);
                changed = true;
            }
        }
        return changed;
    }

    private void press(int winId, int code, boolean down) {
        if (code >= TrackpadLogic.BTN_LEFT) out.button(winId, code, down);
        else out.key(winId, code, down);
    }

    /** A lift borrows committed modifiers without disturbing this or the pending sample. */
    void tap(int winId, PhoneBinding b) {
        if (b.kind == PhoneBinding.Kind.WHEEL) {
            out.wheel(winId, b.code);
            return;
        }
        boolean modifier = b.kind == PhoneBinding.Kind.MODIFIER;
        if (!modifier && held[b.code]) return;
        if (b.gamepad()) {
            button(b.code, true);
            send(winId);
            button(b.code, false);
            send(winId);
            return;
        }
        int mask = modifiers | (modifier ? b.code : b.modifiers);
        if (mask != modifiers) out.modifiers(winId, mask);
        if (!modifier) {
            press(winId, b.code, true);
            press(winId, b.code, false);
        }
        if (mask != modifiers) out.modifiers(winId, modifiers);
    }

    private void button(int code, boolean down) {
        if (code == GamepadLogic.GP_BTN_TL2 || code == GamepadLogic.GP_BTN_TR2) {
            axis(code == GamepadLogic.GP_BTN_TL2 ? GamepadLogic.GP_ABS_Z : GamepadLogic.GP_ABS_RZ,
                down ? GamepadLogic.TRIGGER_MAX : 0);
        }
        event(GamepadLogic.GP_EV_KEY, code, down ? 1 : 0);
    }

    private void axis(int code, int value) {
        if (axes[code] == value) return;
        axes[code] = value;
        event(GamepadLogic.GP_EV_ABS, code, value);
    }

    private void event(int type, int code, int value) {
        types[count] = type;
        codes[count] = code;
        values[count++] = value;
    }

    private void send(int winId) {
        event(GamepadLogic.GP_EV_SYN, GamepadLogic.GP_SYN_REPORT, 0);
        int length = count;
        count = 0;
        sink.send(winId, types, codes, values, length);
    }
}
