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
    private static final float LOOK_PER_SECOND = 1200f;

    private final PhoneGamepadLogic.KeyboardMouse out;
    private final boolean[] held = new boolean[TrackpadLogic.BTN_MIDDLE + 1];
    private int modifiers;
    private boolean prevSlot, nextSlot, changed;
    private float lookX, lookY;
    private long lastFrame;

    MinecraftGamepadLogic(PhoneGamepadLogic.KeyboardMouse out) { this.out = out; }

    static boolean matches(String title) {
        return title != null && TITLE.matcher(title).find();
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
        press(winId, KEY_F, pad.pad(Control.X).pressed());
        press(winId, KEY_E, pad.pad(Control.Y).pressed());
        press(winId, KeybindingLogic.EVDEV_TAB, pad.pad(Control.SELECT).pressed());
        press(winId, KeybindingLogic.EVDEV_ESC, pad.pad(Control.START).pressed());
        press(winId, TrackpadLogic.BTN_LEFT, pad.pad(Control.RT).pressed());
        press(winId, TrackpadLogic.BTN_RIGHT, pad.pad(Control.LT).pressed());
        press(winId, TrackpadLogic.BTN_MIDDLE, pad.pad(Control.R3).pressed());

        boolean lb = pad.pad(Control.LB).pressed(), rb = pad.pad(Control.RB).pressed();
        if (lb && !prevSlot) out.wheel(winId, -1);
        if (rb && !nextSlot) out.wheel(winId, 1);
        changed |= lb != prevSlot || rb != nextSlot;
        prevSlot = lb;
        nextSlot = rb;

        Pad right = pad.pad(Control.RIGHT_STICK);
        if (right.dx() != lookX || right.dy() != lookY) {
            changed = true;
            boolean wasMoving = moving();
            lookX = right.dx();
            lookY = right.dy();
            if (moving() != wasMoving) {
                lastFrame = 0;
                out.setAiming(moving());
            }
        }
        return changed;
    }

    private boolean moving() { return lookX != 0f || lookY != 0f; }

    /** Integrate held deflection, not the number of touch samples. Bound jumps after a stalled frame. */
    void aimFrame(int winId, long nanos) {
        if (!moving() || nanos <= lastFrame) return;
        long elapsed = lastFrame == 0 ? 0 : Math.min(nanos - lastFrame, 50_000_000L);
        lastFrame = nanos;
        if (elapsed == 0) return;
        float speed = LOOK_PER_SECOND * (0.2f + 0.8f * (float) Math.hypot(lookX, lookY));
        float step = speed * elapsed / 1_000_000_000f;
        out.move(winId, lookX * step, lookY * step);
    }
}
