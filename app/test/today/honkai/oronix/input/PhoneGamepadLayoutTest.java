package today.honkai.oronix.input;

import static today.honkai.oronix.input.PhoneGamepadTarget.unidentified;

import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

public final class PhoneGamepadLayoutTest {
    private static final float EPS = .001f;

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void near(float actual, float expected) {
        check(Math.abs(actual - expected) < EPS, actual + " != " + expected);
    }

    private static void preferences() {
        PhoneGamepadLayout layout = PhoneGamepadLayout.parse(null);
        check(layout.encode().isEmpty(), "empty");
        layout.setSize(Control.A.name(), -1);
        layout.setOpacity(Control.A.name(), 200);
        check(layout.size(Control.A.name()) == 50 && layout.opacity(Control.A.name()) == 100, "lower size");
        layout.setSize(Control.A.name(), 200);
        layout.setOpacity(Control.A.name(), -1);
        layout.move(Control.A.name(), -.5f, 2);
        layout.move(Control.A.name(), .4f, Float.NaN);
        layout.setOpacity(Control.B.name(), 64);
        String saved = layout.encode();
        check(saved.contains("A,180,30,0.0,1.0"), "bounded settings");
        String bad = "Z,123,99;B,99,1;A,51,77,NaN,0;A,51,77,0,Infinity;A,51,77,2,1;B,no,33";
        layout = PhoneGamepadLayout.parse("?;" + saved + ";" + bad);
        check(saved.equals(layout.encode()), "recover valid records");
        check(layout.size(Control.A.name()) == 180 && layout.opacity(Control.A.name()) == 30, "upper size");
        check(PhoneGamepadLayout.parse(saved + ";".repeat(5000)).encode().isEmpty(), "length limit");
        layout.reset(Control.A.name());
        check(layout.size(Control.A.name()) == 100 && layout.opacity(Control.A.name()) == 100
                && layout.opacity(Control.B.name()) == 64, "single reset");
        layout.setOpacity(Control.B.name(), 100);
        check(layout.encode().isEmpty(), "implicit defaults");
        layout.move(Control.X.name(), 0, 0);
        layout.reset();
        check(layout.encode().isEmpty(), "full reset");
    }

    private static void geometry() {
        PhoneGamepadLogic pad = new PhoneGamepadLogic(null, null, new PhoneProfiles(), null);
        PhoneGamepadLayout layout = new PhoneGamepadLayout();
        layout.move(Control.A.name(), .25f, .75f);
        layout.move(Control.B.name(), .25f, .75f);
        layout.setSize(Control.A.name(), 150);
        layout = PhoneGamepadLayout.parse(layout.encode());
        Pad a = pad.pad(Control.A);
        for (int width : new int[]{800, 400, 800}) {
            int height = 1200 - width;
            pad.place(Control.A, 20, 20, 10, 10);
            pad.place(Control.B, 0, 0, 8, 8);
            layout.apply(pad, width, height, 1);
            near(a.x(), width * .25f);
            near(a.y(), height * .75f);
            near(a.halfW(), 15);
            near(a.halfH(), 15);
            near(pad.pad(Control.B).x(), a.x());
            near(pad.pad(Control.B).y(), a.y());
        }
        float edge = PhoneGamepadLogic.handleWidth(800, 400, 1) / 2f;
        float bottom = PhoneGamepadLogic.handleHeight(400, 1);
        for (int direction = -1; direction <= 1; direction++) {
            pad.place(Control.A, 20, 20, 10, 10);
            layout.move(Control.A.name(), (400 + direction * (edge + 12)) / 800f, 0);
            layout.apply(pad, 800, 400, 1);
            near(a.x(), 400 + direction * (edge + 15));
            near(a.y(), direction == 0 ? bottom + 15 : 15);
        }
        layout.setSize(Control.A.name(), 180);
        for (int w : new int[]{1, 11, 80, 400}) {
            for (int h : new int[]{1, 20, 300}) {
                for (float x : new float[]{0, .5f, 1}) {
                    pad.place(Control.A, 0, 0, 500, 500);
                    layout.move(Control.A.name(), x, 0);
                    layout.apply(pad, w, h, 2);
                    float r = a.halfW();
                    near(r, a.halfH());
                    check(r > 0 && a.x() >= r - EPS && a.y() >= r - EPS
                            && a.x() + r <= w + EPS && a.y() + r <= h + EPS, "screen bounds");
                    int handle = PhoneGamepadLogic.handleWidth(w, h, 2);
                    check(handle == 0 || a.y() - r >= PhoneGamepadLogic.handleHeight(h, 2) - EPS
                            || Math.abs(a.x() - w / 2f) >= handle / 2f + r - EPS, "handle clear");
                }
            }
        }
        pad.setTarget(unidentified(1, "Minecraft"), true);
        check(pad.isMinecraft(), "MC fixture");
        pad.place(Control.RIGHT_STICK, 42, 42, 30, 30);
        layout.move(Control.RIGHT_STICK.name(), 1, 1);
        pad.place(Control.A, 0, 0, 0, 0);
        layout.apply(pad, 800, 400, 1);
        near(pad.pad(Control.RIGHT_STICK).x(), 42);
        near(a.x(), 0);
    }

    private static void denseFreeButtons() {
        PhoneGamepadLogic pad = new PhoneGamepadLogic(null, null, new PhoneProfiles(), null);
        pad.layout(1200, 720, 1);
        pad.setTarget(unidentified(7, "Game"), true);
        PhoneGamepadEditor editor = pad.editor();
        editor.beginBlank(false);
        for (int i = 0; i < 28; i++) {
            check(editor.button(null, "Key " + i, true, PhoneBinding.key(i + 1, 0), null, null), "add key");
        }
        check(pad.count() == 28, "free buttons only");
        PhoneGamepadLayout layout = new PhoneGamepadLayout();
        layout.move(Control.A.name(), 1, 1); // absent from this profile
        // Reverse insertion order and leave one button unconfigured.
        for (int i = pad.count() - 1; i >= 0; i--) {
            Pad p = pad.at(i);
            check(p.control == null, "free button");
            p.place(42, 55, 10, 8);
            if (i == 7) continue;
            layout.move(p.id, (i + 1) / 30f, .5f);
            layout.setSize(p.id, 100 + i);
        }
        pad.at(12).place(23, 31, 0, 8);
        pad.at(13).place(27, 35, 10, 0);
        layout.apply(pad, 1200, 720, 1);
        near(pad.at(12).x(), 23);
        near(pad.at(12).halfH(), 8);
        near(pad.at(13).y(), 35);
        near(pad.at(13).halfW(), 10);
        for (int i = 0; i < pad.count(); i++) {
            if (i == 12 || i == 13) continue;
            Pad p = pad.at(i);
            near(p.x(), i == 7 ? 42 : (i + 1) * 40);
            near(p.y(), i == 7 ? 55 : 360);
            near(p.halfW(), i == 7 ? 10 : 10 + i / 10f);
        }
    }

    public static void main(String[] args) {
        preferences();
        geometry();
        denseFreeButtons();
    }
}
