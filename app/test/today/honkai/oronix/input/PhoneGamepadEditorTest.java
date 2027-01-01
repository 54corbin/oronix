package today.honkai.oronix.input;

import static today.honkai.oronix.input.PhoneGamepadTarget.unidentified;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

public final class PhoneGamepadEditorTest implements PhoneGamepadEditor.Store, PhoneGamepadLogic.KeyboardMouse {
    private final Map<String, String> saved = new HashMap<>();
    private int output, writes;
    private boolean held;
    private PhoneGamepadLogic pad;
    private PhoneGamepadEditor editor;
    private Pad a;

    private PhoneProfiles snapshot;
    @Override public void write(PhoneProfiles next, Consumer<Boolean> done) {
        writes++;
        try { snapshot = PhoneProfiles.decode(next.encode()); }
        catch (java.io.IOException ex) { throw new AssertionError(ex); }
        done.accept(true);
    }

    private void save() {
        if (editor.unchanged()) editor.cancel();
        else check(editor.save(editor.suggestName(pad.isMinecraft() ? "MC" : "GP"), true,
            ok -> check(ok, "commit")), "accepted");
    }

    @Override public void key(int win, int code, boolean down) {
        output++;
        if (code == KeybindingLogic.EVDEV_SPACE) held = down;
    }
    @Override public void modifiers(int win, int mask) { output++; }
    @Override public void button(int win, int button, boolean down) { output++; }
    @Override public void wheel(int win, int steps) { output++; }
    @Override public void move(int win, float dx, float dy) { output++; }
    @Override public void setMinePending(boolean pending) { if (pending) output++; }
    @Override public void setAiming(boolean active) { if (active) output++; }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private void open(boolean minecraft) {
        pad = new PhoneGamepadLogic((win, types, codes, values, count) -> {
            output++;
            for (int i = 0; i < count; i++) {
                if (codes[i] == Control.A.key) held = values[i] != 0;
            }
        }, this, snapshot == null ? PhoneProfiles.migrate(saved::get, "Pad", "MC") : snapshot, this);
        pad.setTarget(unidentified(1, minecraft ? "Minecraft" : "Game"), true);
        pad.layout(1600, 900, 1);
        editor = pad.editor();
        a = pad.pad(Control.A);
    }

    private void touchA() {
        check(pad.down(1, a.x(), a.y()), "touch A");
    }

    private void isolation(boolean minecraft) {
        open(minecraft);
        touchA();
        pad.flush();
        check(held, "game key down");
        editor.begin();
        check(!held && !a.pressed(), "begin releases game key");
        int before = output;
        pad.down(2, 800, 450);
        check(!pad.longPress() && !pad.isMining(), "editor background armed mining");
        pad.release(2);
        touchA();
        pad.move(1, 800, 450);
        check(!pad.flush() && !a.pressed() && a.x() == 800, "drag without game input");
        String title = minecraft ? "Minecraft" : "Game";
        pad.setTarget(unidentified(1, title), false);
        pad.setTarget(unidentified(1, title), true);
        pad.lift(1, 600, 300);
        check(editor.active() && a.x() == 800, "focus loss ends drag, not draft");
        touchA();
        pad.cancel();
        pad.move(1, 500, 300);
        check(a.x() == 800, "cancelled pointer ignored");
        touchA();
        pad.lift(1, 640, 360);
        pad.flush();
        check(a.x() == 640 && output == before, "new drag stays silent");
        editor.cancel();
    }

    private void selectWithoutMoving() {
        open(true);
        pad.layout(1920, 900, 3);
        float x = a.x(), y = a.y();
        editor.begin();
        touchA();
        pad.move(1, x + 7, y + 5);
        pad.lift(1, x - 8, y);
        check(editor.selected() == pad.pad(Control.A) && a.x() == x && a.y() == y, "select despite jitter");
        save();
        check(writes == 0, "mere selection must not pin adaptive coordinates");
    }

    private void unchangedMappings() {
        open(false);
        editor.begin();
        PhoneBinding original = a.binding();
        check(editor.button(a.id, a.label(), a.hold(), original, null, null), "confirm binding");
        check(editor.unchanged(), "confirming an unchanged preset must not create a copy");
        check(editor.button(a.id, "Fire", false, PhoneBinding.pad(Control.B.key), null, null), "rebind");
        check(!editor.unchanged(), "changed mapping");
        check(editor.button(a.id, "", true, original, null, null) && editor.unchanged(), "undo mapping");
        editor.front();
        check(!editor.unchanged(), "draw order affects hit testing");
        editor.cancel();

        editor.begin();
        check(editor.button(a.id, "", true, original, null, "Jump"), "link action");
        save();
        editor.begin();
        check(editor.button(a.id, "", true, PhoneBinding.pad(Control.B.key), a.actionId(), null), "edit link");
        check(!editor.unchanged(), "linked binding counts even without control changes");
        check(editor.button(a.id, "", true, original, a.actionId(), null) && editor.unchanged(), "undo linked mapping");
        save();
        check(writes == 1, "only the new action was written");
    }

    private void duplicateStyle() {
        open(false);
        editor.beginBlank(true);
        PhoneBinding fire = PhoneBinding.pad(Control.RT.key);
        check(editor.button(null, "Fire", false, fire, null, null), "create free button");
        String original = editor.selected().id;
        editor.setSize(150);
        editor.setOpacity(75);
        pad.layout(900, 1600, 1);
        editor.select(original);
        editor.setSize(60);
        editor.setOpacity(35);
        check(editor.duplicate() && !editor.overlap(), "duplicate fits both orientations");
        String copy = editor.selected().id;
        for (boolean wide : new boolean[]{false, true}) {
            if (wide) pad.layout(1600, 900, 1);
            editor.select(copy);
            Pad first = pad.find(original), second = editor.selected();
            check(first != second && !first.contains(second.x(), second.y()), "independent placement");
            check(fire.equals(second.binding()) && !second.hold() && second.label().equals("Fire"), "same mapping");
            check(editor.size() == (wide ? 150 : 60) && editor.opacity(second) == (wide ? 75 : 35), "same style");
            editor.setOpacity(90);
            check(editor.opacity(first) == (wide ? 75 : 35), "style not shared");
        }
        editor.cancel();
    }

    private void overlapAndReset() {
        open(false);
        Pad b = pad.pad(Control.B);
        float original = a.x(), radius = a.halfW();
        editor.begin();
        touchA();
        editor.setSize(75);
        editor.setOpacity(45);
        pad.lift(1, b.x(), b.y());
        check(a.halfW() < radius && pad.hit(a.x(), a.y()) == b, "B covers resized A");
        check(a.halfW() == a.halfH() && !a.contains(a.x() + .6f * radius, a.y() + .6f * radius),
            "resized A excludes points inside the original circle");
        editor.next();
        check(editor.selected() == pad.pad(Control.B), "next selects B");
        editor.setOpacity(65);
        for (int i = 0; i < Control.values().length && editor.selected() != pad.pad(Control.A); i++) editor.next();
        check(editor.selected() == pad.pad(Control.A) && editor.size() == 75 && editor.opacity(pad.pad(Control.A)) == 45, "cycle to covered A");
        touchA();
        pad.lift(1, 800, 450);
        check(a.x() == 800 && b.x() != 800, "drag covered selection");
        editor.reset(false);
        check(a.x() == original && a.halfW() == radius && editor.opacity(pad.pad(Control.A)) == 100
            && editor.opacity(pad.pad(Control.B)) == 65, "reset only A");
        editor.reset(true);
        check(editor.opacity(pad.pad(Control.B)) == 100, "reset entire layout");
        save();
        check(writes == 0, "unchanged layout not written");
    }

    private void hotbarStick() {
        saved.put("ext_phone_layout_minecraft_wide", "HOTBAR,80,55,0.5,0.8;LB,150,80,0.2,0.5;RB,150,80,0.8,0.5");
        open(true);
        Pad stick = pad.pad(Control.HOTBAR);
        check(stick.x() == 800 && stick.y() == 720 && editor.opacity(pad.pad(Control.HOTBAR)) == 55, "old hotbar settings");
        editor.begin();
        check(pad.down(1, stick.x(), stick.y()) && editor.selected() == pad.pad(Control.HOTBAR) && editor.size() == 80,
            "select hotbar stick");
        pad.lift(1, 1000, 600);
        check(stick.x() == 1000 && stick.y() == 600 && output == 0, "edit does not scroll");
        for (int i = 0; i < Control.values().length; i++) {
            editor.next();
            check(editor.selected() != pad.pad(Control.LB) && editor.selected() != pad.pad(Control.RB), "retired slot button");
        }
        editor.cancel();
        pad.selectProfile(editor.profiles().defaultId(pad.isMinecraft() ? PhoneGamepadEditor.Profile.STANDARD : PhoneGamepadEditor.Profile.MINECRAFT));
        check(stick.halfW() == 0 && pad.pad(Control.LB).halfW() > 0 && pad.pad(Control.RB).halfW() > 0,
            "standard shoulder buttons restored");
    }

    private void profiles() {
        for (boolean mc : new boolean[]{false, true}) {
            open(mc);
            editor.begin();
            touchA();
            editor.setSize(80);
            editor.setOpacity(mc ? 40 : 50);
            pad.lift(1, 800, 450);
            pad.layout(900, 1600, 1);
            check(editor.selected() == null && editor.opacity(pad.pad(Control.A)) == 100, "fresh portrait");
            touchA();
            editor.setOpacity(mc ? 60 : 70);
            pad.layout(960, 1700, 1);
            check(!pad.selectProfile(PhoneProfiles.MINECRAFT), "cannot retarget draft");
            save();
        }
        check(snapshot.hasPersonal() && writes == 2, "two saves include all four layouts");
        for (boolean mc : new boolean[]{false, true}) {
            open(mc);
            check(a.x() == 800 && editor.opacity(pad.pad(Control.A)) == (mc ? 40 : 50), "restore landscape");
            editor.begin();
            touchA();
            check(editor.size() == 80, "restore size");
            editor.reset(true);
            pad.layout(900, 1600, 1);
            editor.reset(true);
            editor.cancel();
            check(!editor.active() && writes == 2 && editor.opacity(pad.pad(Control.A)) == (mc ? 60 : 70),
                "cancel restores portrait without writing");
            pad.layout(1600, 900, 1);
            check(a.x() == 800 && editor.opacity(pad.pad(Control.A)) == (mc ? 40 : 50), "discard landscape draft");
        }
    }

    private void manualModeAndLayout() {
        open(false);
        float standardX = a.x();
        touchA();
        pad.flush();
        pad.selectProfile(editor.profiles().defaultId(pad.isMinecraft() ? PhoneGamepadEditor.Profile.STANDARD : PhoneGamepadEditor.Profile.MINECRAFT));
        check(!held && pad.isMinecraft(), "manual switch releases the standard button");
        int before = output;
        editor.begin();
        touchA();
        pad.lift(1, 800, 450);
        editor.setSize(135);
        editor.setOpacity(65);
        pad.setTarget(unidentified(1, "Still not recognized"), false);
        pad.setTarget(unidentified(1, "Still not recognized"), true);
        check(editor.active() && pad.isMinecraft() && editor.selected() == pad.pad(Control.A),
            "same-window title and focus changes keep the manual layout draft");
        save();
        check(writes == 1 && snapshot.get(snapshot.defaultId(PhoneGamepadEditor.Profile.MINECRAFT)).wide.encode().startsWith("A,135,65,"),
            "manual mapping saves to the Minecraft profile");
        pad.selectProfile(editor.profiles().defaultId(pad.isMinecraft() ? PhoneGamepadEditor.Profile.STANDARD : PhoneGamepadEditor.Profile.MINECRAFT));
        check(!pad.isMinecraft() && a.x() == standardX && editor.opacity(pad.pad(Control.A)) == 100,
            "standard layout untouched");
        editor.begin();
        touchA();
        pad.lift(1, 400, 300);
        editor.cancel();
        check(writes == 1 && a.x() == standardX && output == before, "discard without leaking input");
        pad.setTarget(unidentified(2, "Minecraft"), true);
        check(pad.isMinecraft() && a.x() == 800 && editor.opacity(pad.pad(Control.A)) == 65,
            "a newly detected game restores the manually edited layout");
        open(false);
        pad.selectProfile(editor.profiles().defaultId(pad.isMinecraft() ? PhoneGamepadEditor.Profile.STANDARD : PhoneGamepadEditor.Profile.MINECRAFT));
        check(a.x() == 800 && a.y() == 450 && editor.opacity(pad.pad(Control.A)) == 65,
            "reopened hand-held controller shares the saved layout");
    }

    public static void main(String[] args) {
        PhoneGamepadEditorTest test = new PhoneGamepadEditorTest();
        test.isolation(false);
        test.isolation(true);
        test.selectWithoutMoving();
        test.overlapAndReset();
        test.profiles();
        new PhoneGamepadEditorTest().unchangedMappings();
        new PhoneGamepadEditorTest().duplicateStyle();
        new PhoneGamepadEditorTest().hotbarStick();
        new PhoneGamepadEditorTest().manualModeAndLayout();
    }
}
