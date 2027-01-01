package today.honkai.oronix.input;

import java.util.HashSet;
import java.util.Set;

public final class PhoneBindingTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void invalid(Runnable test) {
        try { test.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Invalid binding accepted");
    }

    private static void roundTrip(PhoneBinding b) {
        check(b.encode().matches("[a-z]:-?[0-9]+:[0-9]+"));
        PhoneBinding parsed = PhoneBinding.parse(b.encode());
        check(parsed.equals(b) && parsed.hashCode() == b.hashCode());
        check(parsed.label().equals(b.label()) && !b.label().startsWith("Key#"));
    }

    public static void main(String[] args) {
        Set<PhoneBinding> seen = new HashSet<>();
        int masks = 0;
        check(PhoneBinding.options(true).size() == 12);
        for (boolean pad : new boolean[]{true, false}) {
            boolean keys = true;
            for (PhoneBinding b : PhoneBinding.options(pad)) {
                check(seen.add(b) && b.gamepad() == pad && b.modifiers == 0);
                check(b.allowsHold() == (b.kind != PhoneBinding.Kind.WHEEL));
                if (b.kind == PhoneBinding.Kind.KEY) check(keys);
                else keys = false;
                if (b.kind == PhoneBinding.Kind.MODIFIER) masks |= b.code;
                roundTrip(b);
            }
            try {
                PhoneBinding.options(pad).clear();
                throw new AssertionError("Mutable picker");
            } catch (UnsupportedOperationException expected) { }
        }
        check(masks == ModifierRailLogic.MOD_MASK);
        for (int code : new int[]{17, 39, 59, 88, 96, 103, 180}) {
            check(seen.contains(PhoneBinding.key(code, 0)));
            roundTrip(PhoneBinding.key(code, masks));
        }
        check(PhoneBinding.parse("k:17:1").label().equals("Shift+W"));
        check(PhoneBinding.parse("p:313:0").label().equals("RT"));
        check(PhoneBinding.parse("w:-1:0").label().equals("Wheel ↑"));
        invalid(() -> PhoneBinding.key(42, 0));
        invalid(() -> PhoneBinding.key(17, 2));
        invalid(() -> PhoneBinding.modifier(5));
        invalid(() -> PhoneBinding.mouse(17));
        invalid(() -> PhoneBinding.wheel(2));
        invalid(() -> PhoneBinding.pad(GamepadLogic.GP_BTN_MODE));
        for (String text : new String[]{null, "", "k:17", "x:17:0", "k:017:0", "k:17:0;", "k:17:０",
                "w:0:0", "m:1:1", "b:272:1", "p:313:1", "k:272:0", "p:17:0", "k:17:9999999999"}) {
            invalid(() -> PhoneBinding.parse(text));
        }
    }
}
