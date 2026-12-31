package today.honkai.oronix.input;

import java.util.regex.Pattern;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** Vanilla Java Edition consumes keyboard and mouse input, not joystick events. */
final class MinecraftGamepadLogic {
    // Match the client, not a launcher, browser tab, or another game in the franchise.
    private static final Pattern TITLE = Pattern.compile(
        "^Minecraft\\*?(?:$|: Java Edition$| [0-9]+(?:w[0-9]+[a-z]|(?:\\.[0-9]+)+(?:[-_][a-z0-9.]+)?)(?:$| - ))",
        Pattern.CASE_INSENSITIVE);
    private static final int KEY_W = 17, KEY_E = 18, KEY_A = 30, KEY_S = 31, KEY_D = 32, KEY_F = 33;
    private static final int KEY_UP = 103, KEY_LEFT = 105, KEY_RIGHT = 106, KEY_DOWN = 108;

    private final PhoneGamepadLogic.KeyboardMouse out;
    private final boolean[] held = new boolean[TrackpadLogic.BTN_MIDDLE + 1];
    private int modifiers;
    private boolean changed;

    MinecraftGamepadLogic(PhoneGamepadLogic.KeyboardMouse out) { this.out = out; }

    static boolean matches(String title) {
        return title != null && TITLE.matcher(title).find();
    }

    /** Defer one-shot actions until lift: a swipe starting on Menu should not pause the game. */
    void tap(int winId, Control c) {
        int code;
        switch (c) {
            case CONFIRM: code = TrackpadLogic.BTN_LEFT; break;
            case START: code = KeybindingLogic.EVDEV_ESC; break;
            case X: code = KEY_F; break;
            case Y: code = KEY_E; break;
            default: return;
        }
        if (held[code]) return; // Do not cancel a simultaneous attack/mine hold.
        press(winId, code, true);
        press(winId, code, false);
    }

    boolean scrollHotbar(int winId, Pad stick) {
        int steps = stick.takeHotbarSteps();
        if (steps == 0) return false;
        // Keep fast swipes discrete even for clients that use just the sign of each wheel event.
        int direction = Integer.signum(steps);
        for (int i = 0; i < Math.abs(steps); i++) out.wheel(winId, direction);
        return true;
    }

    private void press(int winId, int code, boolean down) {
        if (held[code] == down) return;
        changed = true;
        held[code] = down;
        if (code >= TrackpadLogic.BTN_LEFT) out.button(winId, code, down);
        else out.key(winId, code, down);
    }

    private void axis(int winId, float value, int negative, int positive) {
        // Hysteresis keeps a diagonal stable. Release the opposite key before reversing direction.
        if (value >= 0) {
            press(winId, negative, false);
            press(winId, positive, value >= (held[positive] ? 0.20f : 0.32f));
        } else {
            press(winId, positive, false);
            press(winId, negative, -value >= (held[negative] ? 0.20f : 0.32f));
        }
    }

    boolean update(int winId, PhoneGamepadLogic pad) {
        changed = false;
        // The hidden modifier rail is reset on entry. Use its virtual channel so a physical
        // keyboard can still change its depressed/locked state without cancelling sneak or sprint.
        int mask = (pad.pad(Control.B).pressed() ? ModifierRailLogic.MOD_SHIFT : 0)
            | (pad.pad(Control.L3).pressed() ? ModifierRailLogic.MOD_CTRL : 0);
        if (mask != modifiers) {
            changed = true;
            modifiers = mask;
            out.modifiers(winId, mask);
        }
        Pad left = pad.pad(Control.LEFT_STICK), hat = pad.pad(Control.DPAD);
        axis(winId, left.dx(), KEY_A, KEY_D);
        axis(winId, left.dy(), KEY_W, KEY_S);
        axis(winId, hat.dx(), KEY_LEFT, KEY_RIGHT);
        axis(winId, hat.dy(), KEY_UP, KEY_DOWN);
        press(winId, KeybindingLogic.EVDEV_SPACE, pad.pad(Control.A).pressed());
        press(winId, KeybindingLogic.EVDEV_TAB, pad.pad(Control.SELECT).pressed());
        press(winId, TrackpadLogic.BTN_LEFT, pad.pad(Control.RT).pressed() || pad.isMining());
        press(winId, TrackpadLogic.BTN_RIGHT, pad.pad(Control.LT).pressed());
        press(winId, TrackpadLogic.BTN_MIDDLE, pad.pad(Control.R3).pressed());

        return scrollHotbar(winId, pad.pad(Control.HOTBAR)) || changed;
    }
}
