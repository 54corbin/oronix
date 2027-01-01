package today.honkai.oronix.input;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The picker is also the persistence whitelist. */
public final class PhoneBinding {
    public enum Kind {
        KEY('k'), MODIFIER('m'), MOUSE('b'), WHEEL('w'), PAD('p');
        private final char tag;
        Kind(char tag) { this.tag = tag; }
    }

    public final Kind kind;
    public final int code, modifiers;
    private final String label;

    private PhoneBinding(Kind kind, int code, int modifiers, String label) {
        this.kind = kind;
        this.code = code;
        this.modifiers = modifiers;
        this.label = label;
    }

    private static final List<PhoneBinding> PADS = Collections.unmodifiableList(Arrays.asList(
        button(GamepadLogic.GP_BTN_SOUTH, "A"), button(GamepadLogic.GP_BTN_EAST, "B"),
        button(GamepadLogic.GP_BTN_NORTH, "X"), button(GamepadLogic.GP_BTN_WEST, "Y"),
        button(GamepadLogic.GP_BTN_TL, "LB"), button(GamepadLogic.GP_BTN_TR, "RB"),
        button(GamepadLogic.GP_BTN_TL2, "LT"), button(GamepadLogic.GP_BTN_TR2, "RT"),
        button(GamepadLogic.GP_BTN_THUMBL, "L3"), button(GamepadLogic.GP_BTN_THUMBR, "R3"),
        button(GamepadLogic.GP_BTN_SELECT, "Select"), button(GamepadLogic.GP_BTN_START, "Start")));

    private static PhoneBinding button(int code, String label) {
        return new PhoneBinding(Kind.PAD, code, 0, label);
    }

    private static final List<PhoneBinding> INPUTS = inputs();

    private static List<PhoneBinding> inputs() {
        List<PhoneBinding> list = new ArrayList<>();
        // PC keyboard excluding physical modifiers and reserved/international slots.
        int[][] ranges = {{1, 28}, {30, 41}, {43, 53}, {55, 55}, {57, 83}, {87, 88},
            {96, 96}, {98, 99}, {102, 111}, {117, 117}, {119, 119}, {121, 121}, {179, 180}};
        for (int[] range : ranges) {
            for (int code = range[0]; code <= range[1]; code++) {
                list.add(new PhoneBinding(Kind.KEY, code, 0, KeybindingLogic.evdevLabel(code)));
            }
        }
        list.add(new PhoneBinding(Kind.MODIFIER, ModifierRailLogic.MOD_CTRL, 0, "Ctrl"));
        list.add(new PhoneBinding(Kind.MODIFIER, ModifierRailLogic.MOD_ALT, 0, "Alt"));
        list.add(new PhoneBinding(Kind.MODIFIER, ModifierRailLogic.MOD_SHIFT, 0, "Shift"));
        list.add(new PhoneBinding(Kind.MODIFIER, ModifierRailLogic.MOD_SUPER, 0, "Super"));
        list.add(new PhoneBinding(Kind.MOUSE, TrackpadLogic.BTN_LEFT, 0, "LMB"));
        list.add(new PhoneBinding(Kind.MOUSE, TrackpadLogic.BTN_RIGHT, 0, "RMB"));
        list.add(new PhoneBinding(Kind.MOUSE, TrackpadLogic.BTN_MIDDLE, 0, "MMB"));
        list.add(new PhoneBinding(Kind.WHEEL, -1, 0, "Wheel ↑"));
        list.add(new PhoneBinding(Kind.WHEEL, 1, 0, "Wheel ↓"));
        return Collections.unmodifiableList(list);
    }

    public static List<PhoneBinding> options(boolean gamepad) { return gamepad ? PADS : INPUTS; }

    private static PhoneBinding find(Kind kind, int code) {
        for (PhoneBinding b : options(kind == Kind.PAD)) {
            if (b.kind == kind && b.code == code) return b;
        }
        throw new IllegalArgumentException("Unknown binding code");
    }

    public static PhoneBinding key(int evdev, int modifiers) {
        PhoneBinding key = find(Kind.KEY, evdev);
        if (modifiers == 0) return key;
        if ((modifiers & ~ModifierRailLogic.MOD_MASK) != 0) throw new IllegalArgumentException("Modifiers");
        StringBuilder label = new StringBuilder();
        for (PhoneBinding b : INPUTS) {
            if (b.kind == Kind.MODIFIER && (modifiers & b.code) != 0) label.append(b.label).append('+');
        }
        return new PhoneBinding(Kind.KEY, evdev, modifiers, label.append(key.label).toString());
    }

    public static PhoneBinding modifier(int mask) { return find(Kind.MODIFIER, mask); }
    public static PhoneBinding mouse(int evdev) { return find(Kind.MOUSE, evdev); }
    public static PhoneBinding wheel(int steps) { return find(Kind.WHEEL, steps); }
    public static PhoneBinding pad(int evdev) { return find(Kind.PAD, evdev); }
    public boolean allowsHold() { return kind != Kind.WHEEL; }
    public boolean gamepad() { return kind == Kind.PAD; }
    public String label() { return label; }

    /** Stable ASCII tag, channel and modifier mask, independent of enum order and names. */
    public String encode() { return kind.tag + ":" + code + ":" + modifiers; }

    public static PhoneBinding parse(String text) {
        if (text == null || text.length() < 5 || text.length() > 8 || text.charAt(1) != ':')
            throw new IllegalArgumentException("Binding format");
        int split = text.indexOf(':', 2);
        if (split < 0) throw new IllegalArgumentException("Missing modifier mask");
        int code = Integer.parseInt(text.substring(2, split));
        int mask = Integer.parseInt(text.substring(split + 1));
        for (Kind kind : Kind.values()) {
            if (kind.tag != text.charAt(0)) continue;
            PhoneBinding result = kind == Kind.KEY ? key(code, mask) : find(kind, code);
            if (result.encode().equals(text)) return result;
        }
        throw new IllegalArgumentException("Invalid binding");
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof PhoneBinding)) return false;
        PhoneBinding b = (PhoneBinding) other;
        return b.kind == kind && b.code == code && b.modifiers == modifiers;
    }

    @Override public int hashCode() { return (31 * kind.tag + code) * 31 + modifiers; }
}
