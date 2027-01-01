package today.honkai.oronix.input;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** Edit, publish and play through the same touch surface. */
public final class PhoneCustomGamepadTest implements PhoneGamepadLogic.KeyboardMouse, PhoneGamepadLogic.Sink {
    private final List<String> events = new ArrayList<>();
    private Consumer<Boolean> pending;
    private final PhoneGamepadLogic pad = new PhoneGamepadLogic(this, this, new PhoneProfiles(),
        (snapshot, done) -> pending = done);
    private final PhoneGamepadEditor editor = pad.editor();

    private PhoneCustomGamepadTest() {
        pad.layout(1200, 720, 1);
        pad.setTarget(7, "Game", true);
    }

    @Override public void key(int win, int code, boolean down) { events.add("k" + code + (down ? "+" : "-")); }
    @Override public void modifiers(int win, int mask) { events.add("m" + mask); }
    @Override public void button(int win, int code, boolean down) { events.add("b" + code + (down ? "+" : "-")); }
    @Override public void move(int win, float dx, float dy) { events.add("move"); }
    @Override public void moveTo(int win, float x, float y, boolean rebase) { events.add("moveTo"); }
    @Override public void wheel(int win, int steps) { events.add("wheel"); }
    @Override public void setAiming(boolean active) { events.add("aim" + active); }
    @Override public void setMinePending(boolean pending) { throw new AssertionError("generic mining timer"); }
    @Override public void send(int win, int[] types, int[] codes, int[] values, int count) {
        for (int i = 0; i < count; i++) {
            if (types[i] != GamepadLogic.GP_EV_SYN) events.add(codes[i] + "=" + values[i]);
        }
    }

    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    private void expect(String... expected) {
        if (!events.equals(List.of(expected))) throw new AssertionError(events + " vs " + List.of(expected));
        events.clear();
    }

    private void publish() {
        check(editor.save("Custom", false, PhoneCustomGamepadTest::check));
        pending.accept(true);
        check(!editor.active() && editor.current().id > 0);
        expect();
    }

    private void press(int finger, Pad p) {
        check(pad.down(finger, p.x(), p.y()));
        pad.flush();
    }

    private static int buttonCode(int i) { return i < 28 ? i + 1 : i + 2; } // skip Left Ctrl

    private void freeButtons() {
        editor.beginBlank(false);
        for (int i = 0; i < 30; i++) {
            check(editor.button(null, "Key " + i, true, PhoneBinding.key(buttonCode(i), 0), null, null));
        }
        check(pad.count() == 30);
        publish();
        checkButtons();
        pad.layout(720, 1200, 1);
        checkButtons();
    }

    private void checkButtons() {
        for (int i = 0; i < 30; i++) {
            Pad p = pad.at(i);
            check(p.control == null && p.label().equals("Key " + i));
            press(0, p);
            check(p.pressed());
            pad.lift(0, p.x(), p.y());
            pad.flush();
            expect("k" + buttonCode(i) + "+", "k" + buttonCode(i) + "-");
        }
    }

    private void linkedSprint() {
        editor.beginBlank(false);
        editor.restore(Control.LEFT_STICK);
        PhoneBinding walk = PhoneBinding.key(17, 0);
        PhoneBinding sprint = PhoneBinding.key(17, ModifierRailLogic.MOD_SHIFT);
        check(editor.button(null, "One", true, walk, null, "Run"));
        String first = editor.selected().id, action = editor.selected().actionId();
        check(editor.duplicate());
        String second = editor.selected().id;
        check(editor.button(second, "Two", true, sprint, action, null));
        check(sprint.equals(pad.find(first).binding()));
        check(editor.duplicate());
        String third = editor.selected().id;
        check(editor.button(third, "Three", true, walk, null, null));
        check(editor.users(action, null, false) == 2 && pad.find(third).actionId() == null);
        editor.unlinkAction(action);
        check(pad.find(first).actionId() == null && pad.find(second).actionId() == null);
        publish();
        press(1, pad.find(first));
        expect("m1", "k17+");
        press(2, pad.find(second));
        Pad stick = pad.pad(Control.LEFT_STICK);
        press(3, stick);
        pad.move(3, stick.x(), stick.y() - stick.halfH());
        pad.release(1);
        pad.flush();
        expect();
        pad.release(2);
        pad.flush();
        expect("m0");
        press(4, pad.find(third));
        pad.release(3);
        pad.flush();
        expect();
        pad.cancel();
        expect("k17-");
    }

    private void sharedTrigger() {
        editor.beginCopy();
        check(editor.button(null, "Fire", true, PhoneBinding.pad(GamepadLogic.GP_BTN_TR2), null, null));
        String fire = editor.selected().id;
        publish();
        press(1, pad.pad(Control.RT));
        expect("5=1023", "313=1");
        press(2, pad.find(fire));
        pad.release(1);
        pad.flush();
        expect();
        pad.layout(720, 1200, 1);
        expect("5=0", "313=0");
        check(!pad.find(fire).pressed());
    }

    private void tapAndLook() {
        editor.beginBlank(false);
        if (!pad.hasLook()) editor.toggleLook();
        int left = TrackpadLogic.BTN_LEFT;
        check(editor.button(null, "Click", false, PhoneBinding.mouse(left), null, null));
        press(1, editor.selected());
        pad.move(1, 240, 240);
        pad.flush();
        pad.lift(1, 240, 240);
        pad.flush();
        publish();
        Pad p = pad.at(0);
        check(Math.abs(p.x() - 240) < 1 && Math.abs(p.y() - 240) < 1);
        press(1, p);
        pad.release(1);
        pad.flush();
        expect();
        press(1, p);
        pad.lift(1, p.x() + 60, p.y()); // final sample alone can turn a tap into aim
        pad.flush();
        expect("move");
        press(1, p);
        pad.lift(1, p.x(), p.y());
        pad.flush();
        expect("b" + left + "+", "b" + left + "-");
        check(pad.down(2, 800, 400));
        pad.flush();
        check(!pad.longPress() && !pad.isMining());
        pad.move(2, 850, 400);
        pad.flush();
        pad.cancel();
        expect("move");
    }

    private void lateSave() {
        editor.beginBlank(false);
        check(editor.button(null, "Jump", true, PhoneBinding.key(57, 0), null, null));
        List<Boolean> results = new ArrayList<>();
        check(editor.save("Jump", false, results::add));
        check(editor.saving() && !editor.duplicate());
        pending.accept(false);
        check(editor.active() && !editor.saving() && !editor.profiles().hasPersonal());
        check(editor.save("Jump", false, results::add));
        pad.setTarget(8, "Other", true);
        Pad a = pad.pad(Control.A);
        press(1, a);
        expect(a.binding().code + "=1");
        pending.accept(true);
        check(results.equals(List.of(false, true)));
        check(!editor.active() && !editor.saving() && editor.current().id == PhoneProfiles.STANDARD);
        check(editor.profiles().hasPersonal() && a.pressed());
        expect(); // An unrelated save must not interrupt the new window's controls.
        pad.cancel();
        expect(a.binding().code + "=0");
    }

    private void beforeLaunch(boolean asDefault) {
        // Projection can register the controller and edit its layout before a game starts.
        pad.setTarget(0, "", false);
        editor.begin();
        editor.select(Control.A.name());
        editor.setOpacity(55);
        check(editor.save("Before launch", asDefault, PhoneCustomGamepadTest::check));
        pending.accept(true);
        check(!editor.active() && !editor.saving() && editor.profiles().hasPersonal());
        check(editor.opacity(pad.pad(Control.A)) == (asDefault ? 55 : 100));
        pad.setTarget(8, "Minecraft", true);
        check(pad.isMinecraft());
        pad.setTarget(9, "Game", true);
        check(editor.opacity(pad.pad(Control.A)) == (asDefault ? 55 : 100));
        expect();
    }

    private void lateDefaultChange() {
        editor.beginCopy();
        editor.select(Control.A.name());
        editor.setOpacity(55);
        check(editor.save("Default", true, PhoneCustomGamepadTest::check));
        pad.setTarget(8, "Game", true);
        Pad a = pad.pad(Control.A);
        press(1, a);
        expect(a.binding().code + "=1");
        pending.accept(true);
        expect(a.binding().code + "=0");
        check(!a.pressed() && editor.current().id > 0 && editor.opacity(a) == 55);
        pad.lift(1, a.x(), a.y());
        pad.flush();
        expect();

        // Removing the default while another window is using it falls back to the preset.
        editor.begin();
        check(editor.save("Default", false, PhoneCustomGamepadTest::check));
        pad.setTarget(9, "Game", true);
        check(editor.current().id > 0);
        pending.accept(true);
        check(editor.current().id == PhoneProfiles.STANDARD && editor.opacity(a) == 100);
        pad.setTarget(9, "Minecraft", true);
        check(pad.isMinecraft());
        expect();
    }

    private void retitleDuringDraft() {
        editor.begin();
        pad.setTarget(7, "Minecraft", false);
        pad.setTarget(7, "Minecraft", true);
        check(editor.active() && !pad.isMinecraft());
        editor.cancel();
        check(!editor.active() && pad.isMinecraft());
        check(pad.selectProfile(PhoneProfiles.STANDARD));
        editor.begin();
        pad.setTarget(7, "Minecraft: Java Edition", true);
        editor.cancel();
        check(!pad.isMinecraft()); // An explicit choice still owns this window.
        expect();
    }

    private void pickerLifetime() {
        long opening = editor.selectionVersion();
        pad.setTarget(7, "Game", false);
        pad.setTarget(7, "Game - loading", true);
        check(editor.selectionVersion() == opening);
        pad.setTarget(7, "Minecraft", false);
        check(editor.selectionVersion() != opening);
        long minecraft = editor.selectionVersion();
        pad.setTarget(8, "Minecraft", true);
        pad.setTarget(7, "Minecraft", true);
        check(editor.selectionVersion() != minecraft);
        expect();
    }

    private void lateDelete() {
        editor.beginCopy();
        check(editor.save("Default", true, PhoneCustomGamepadTest::check));
        pending.accept(true);
        int id = editor.current().id;
        editor.delete(PhoneCustomGamepadTest::check);
        pad.setTarget(8, "Game", true);
        check(editor.current().id == id);
        Pad a = pad.pad(Control.A);
        press(1, a);
        expect(a.binding().code + "=1");
        pending.accept(true);
        expect(a.binding().code + "=0");
        check(editor.profiles().get(id) == null && editor.current() == editor.profiles().get(PhoneProfiles.STANDARD));
        pad.setTarget(8, "Minecraft", true);
        check(pad.isMinecraft()); // The completion didn't turn automatic selection into a manual choice.
    }

    private void returningTarget() {
        editor.beginBlank(false);
        publish();
        editor.makeDefault(PhoneCustomGamepadTest::check);
        pad.setTarget(8, "Game", true);
        pad.setTarget(7, "Game", true);
        pending.accept(true);
        check(editor.current().id == PhoneProfiles.STANDARD);
        check(editor.profiles().defaultId(PhoneGamepadEditor.Profile.KEYBOARD) > 0);
        expect();
    }

    private void lookProfiles() {
        check(pad.selectProfile(PhoneProfiles.MINECRAFT));
        for (Control control : new Control[]{Control.LOOK_MODE, Control.LOOK_SPEED}) {
            Pad p = pad.pad(control);
            press(1, p);
            pad.lift(1, p.x(), p.y());
            pad.flush();
        }
        check(!pad.isSwipeLook() && pad.lookSpeed() == 1.5f);
        editor.begin();
        editor.select(Control.LOOK_MODE.name());
        editor.remove();
        editor.cancel();
        check(!pad.isSwipeLook());
        editor.beginBlank(false);
        editor.toggleLook();
        publish();
        check(pad.hasLook() && pad.isSwipeLook() && pad.lookSpeed() == 1f);
        check(pad.selectProfile(PhoneProfiles.MINECRAFT));
        check(!pad.isSwipeLook() && pad.lookSpeed() == 1.5f);
        expect();
    }

    public static void main(String[] args) {
        new PhoneCustomGamepadTest().freeButtons();
        new PhoneCustomGamepadTest().linkedSprint();
        new PhoneCustomGamepadTest().sharedTrigger();
        new PhoneCustomGamepadTest().tapAndLook();
        new PhoneCustomGamepadTest().lateSave();
        new PhoneCustomGamepadTest().beforeLaunch(true);
        new PhoneCustomGamepadTest().beforeLaunch(false);
        new PhoneCustomGamepadTest().lateDefaultChange();
        new PhoneCustomGamepadTest().retitleDuringDraft();
        new PhoneCustomGamepadTest().pickerLifetime();
        new PhoneCustomGamepadTest().lateDelete();
        new PhoneCustomGamepadTest().returningTarget();
        new PhoneCustomGamepadTest().lookProfiles();
    }
}
