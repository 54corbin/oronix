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
    private final PhoneGamepadLogic.KeyboardMouse out;

    MinecraftGamepadLogic(PhoneGamepadLogic.KeyboardMouse out) { this.out = out; }

    static boolean matches(String title) {
        return title != null && TITLE.matcher(title).find();
    }

    /** Vanilla defaults are ordinary editable bindings. Only gesture controls have no output. */
    static PhoneBinding binding(Control c) {
        switch (c) {
            case A: return PhoneBinding.key(KeybindingLogic.EVDEV_SPACE, 0);
            case B: return PhoneBinding.modifier(ModifierRailLogic.MOD_SHIFT);
            case X: return PhoneBinding.key(33, 0); // F
            case Y: return PhoneBinding.key(18, 0); // E
            case SELECT: return PhoneBinding.key(KeybindingLogic.EVDEV_TAB, 0);
            case START: return PhoneBinding.key(KeybindingLogic.EVDEV_ESC, 0);
            case L3: return PhoneBinding.modifier(ModifierRailLogic.MOD_CTRL);
            case R3: return PhoneBinding.mouse(TrackpadLogic.BTN_MIDDLE);
            case CONFIRM:
            case RT: return PhoneBinding.mouse(TrackpadLogic.BTN_LEFT);
            case LT: return PhoneBinding.mouse(TrackpadLogic.BTN_RIGHT);
            default: return null;
        }
    }

    boolean scrollHotbar(int winId, Pad stick) {
        int steps = stick.takeHotbarSteps();
        if (steps == 0) return false;
        // Keep fast swipes discrete even for clients that use just the sign of each wheel event.
        int direction = Integer.signum(steps);
        for (int i = 0; i < Math.abs(steps); i++) out.wheel(winId, direction);
        return true;
    }
}
