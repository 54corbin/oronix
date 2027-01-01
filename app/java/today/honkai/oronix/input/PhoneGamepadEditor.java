package today.honkai.oronix.input;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;
import today.honkai.oronix.input.PhoneProfiles.Action;
import today.honkai.oronix.input.PhoneProfiles.Element;
import today.honkai.oronix.input.PhoneProfiles.Scheme;

/** One draft owns both orientations and its action table. No live scheme is mutated in place. */
public final class PhoneGamepadEditor {
    public interface Store {
        void write(PhoneProfiles snapshot, Consumer<Boolean> done);
    }

    public enum Profile {
        STANDARD(PhoneProfiles.STANDARD), MINECRAFT(PhoneProfiles.MINECRAFT), KEYBOARD(PhoneProfiles.KEYBOARD);
        public final int id;
        Profile(int id) { this.id = id; }
    }

    private final PhoneGamepadLogic pad;
    private final Store store;
    private PhoneProfiles profiles;
    private Scheme current, draft;
    private long selectionVersion;
    private PhoneGamepadLayout layout;
    private Pad selected;
    private boolean saving, overlap;
    private int finger = -1;
    private float startX, startY, offsetX, offsetY;
    private boolean dragging;

    PhoneGamepadEditor(PhoneGamepadLogic pad, PhoneProfiles profiles, Store store) {
        this.pad = pad;
        this.store = store;
        this.profiles = profiles;
        current = profiles.get(profiles.defaultId(Profile.STANDARD));
    }

    public PhoneProfiles profiles() { return profiles; }
    public Scheme current() { return current; }
    public int bindingCount() { return profiles.bindingCount(current.id); }
    public long selectionVersion() { return selectionVersion; }
    public Scheme scheme() { return active() ? draft : current; }
    public boolean active() { return draft != null; }
    public boolean saving() { return saving; }
    public boolean overlap() { return overlap; }
    public Pad selected() { return selected; }
    public int size() { return selected == null ? 100 : layout.size(selected.id); }
    public int opacity(Pad p) { return layout == null || p == null ? 100 : layout.opacity(p.id); }
    public boolean canAdd() { return editable() && draft.controls.size() < PhoneProfiles.MAX_CONTROLS; }
    private boolean editable() { return active() && !saving; }

    void activate(Scheme next) {
        selectionVersion++;
        draft = null;
        selected = null;
        current = next;
        pad.rebuild();
    }

    void apply(float density) {
        PhoneGamepadLayout next = pad.width() >= pad.height() ? scheme().wide : scheme().tall;
        if (next != layout) {
            cancelDrag();
            selected = null;
            layout = next;
        }
        layout.apply(pad, pad.width(), pad.height(), density);
    }

    public void begin() { begin(current.copy(current.id, current.name)); }
    public void beginCopy() { begin(current.copy(0, current.name)); }
    public void beginBlank(boolean gamepad) {
        begin(new Scheme(0, "", gamepad ? Profile.STANDARD : Profile.KEYBOARD));
    }

    private void begin(Scheme next) {
        if (active() || saving) return;
        pad.cancel();
        draft = next;
        pad.rebuild();
    }

    public void cancel() {
        if (active()) pad.reconcileProfile();
    }

    public boolean unchanged() {
        if (!active() || draft.id != current.id || draft.look != current.look
                || draft.actions.size() != current.actions.size() || draft.controls.size() != current.controls.size()) {
            return false;
        }
        // A confirmed or reverted binding can be a new object with the same value.
        for (Action a : draft.actions.values()) {
            Action saved = current.actions.get(a.id);
            if (saved == null || !a.name.equals(saved.name) || !a.binding.equals(saved.binding)) return false;
        }
        // Control order is also the hit-test order, so ordinary map equality is insufficient.
        Iterator<Element> original = current.controls.values().iterator();
        for (Element e : draft.controls.values()) {
            Element saved = original.next();
            if (e != saved && (!e.id.equals(saved.id) || !e.label.equals(saved.label) || e.hold != saved.hold
                    || !Objects.equals(e.direct, saved.direct) || !Objects.equals(e.actionId, saved.actionId))) return false;
        }
        return draft.wide.encode().equals(current.wide.encode()) && draft.tall.encode().equals(current.tall.encode());
    }

    public String suggestName(String base) {
        if (draft.id > 0) return draft.name;
        if (!draft.name.isEmpty()) base = draft.name;
        if (base.length() > 28) base = base.substring(0, Character.isHighSurrogate(base.charAt(27)) ? 27 : 28);
        int index = 1;
        while (!profiles.available(0, base + " " + index)) index++;
        return base + " " + index;
    }

    public boolean save(String name, boolean asDefault, Consumer<Boolean> done) {
        if (!editable() || (draft.id <= 0 && !profiles.canAdd()) || !profiles.available(draft.id, name)) return false;
        Scheme saved = draft.copy(draft.id > 0 ? draft.id : profiles.freeId(), name);
        persist(profiles.change(saved, asDefault), saved.id, done);
        return true;
    }

    public void makeDefault(Consumer<Boolean> done) {
        if (!active() && !saving) persist(profiles.change(current, true), current.id, done);
    }

    public void delete(Consumer<Boolean> done) {
        if (current.id <= 0 || active() || saving) return;
        persist(profiles.remove(current), 0, done);
    }

    /** A picker may outlive the metadata that identified its window. Zero removes the binding. */
    public boolean bindProfile(String expectedAppKey, int id, Consumer<Boolean> done) {
        if (active() || saving || !pad.appKey().equals(expectedAppKey) || !pad.canBindProfile()) return false;
        if (id == 0 ? pad.boundProfileId() == 0 : profiles.get(id) == null) return false;
        persist(profiles.bind(expectedAppKey, id), 0, done);
        return true;
    }

    private void persist(PhoneProfiles snapshot, int id, Consumer<Boolean> done) {
        cancelDrag();
        saving = true;
        long version = selectionVersion;
        String appKey = pad.appKey();
        store.write(snapshot, success -> {
            saving = false;
            if (success) {
                profiles = snapshot;
                // Late app metadata can change the identity even if the active scheme stayed the same.
                if (version == selectionVersion && appKey.equals(pad.appKey())) pad.applyProfile(id);
                else pad.reconcileProfile();
            }
            done.accept(success);
        });
    }

    public void next() {
        if (!editable() || pad.count() == 0) return;
        cancelDrag();
        int i = 0;
        while (i < pad.count() && pad.at(i) != selected) i++;
        selected = pad.at(i == pad.count() ? 0 : (i + 1) % pad.count());
    }

    public void select(String id) {
        if (!editable()) return;
        cancelDrag();
        selected = pad.find(id);
    }

    public void setSize(int percent) {
        if (selected == null || !editable()) return;
        layout.setSize(selected.id, percent);
        pad.arrange();
    }

    public void setOpacity(int percent) {
        if (selected != null && editable()) layout.setOpacity(selected.id, percent);
    }

    public void reset(boolean all) {
        if (!editable() || layout == null) return;
        cancelDrag();
        if (all) layout.reset();
        else if (selected != null) layout.reset(selected.id);
        pad.arrange();
        // Free buttons have no preset location. Spread them out instead of stacking at center.
        for (int i = 0; i < pad.count(); i++) {
            Pad p = pad.at(i);
            if (p.control == null && (all || p == selected)) pad.placeFree(p, layout);
        }
    }

    private static String freeId(Map<String, ?> entries, String prefix) {
        int i = 1;
        while (entries.containsKey(prefix + i)) i++;
        return prefix + i;
    }

    public int users(String actionId, String exclude, boolean holdsOnly) {
        int users = 0;
        for (Element e : scheme().controls.values()) {
            if (actionId.equals(e.actionId) && !e.id.equals(exclude) && (!holdsOnly || e.hold)) users++;
        }
        return users;
    }

    /** A null ID creates a free button. Validate all references before changing any part of the draft. */
    public boolean button(String id, String label, boolean hold, PhoneBinding binding, String actionId,
                          String newActionName) {
        if (!editable() || binding == null || binding.gamepad() != draft.gamepad() || (hold && !binding.allowsHold())
                || (!label.isEmpty() && !PhoneProfiles.validName(label, 20))) return false;
        boolean add = id == null;
        if (add) {
            if (!canAdd()) return false;
            id = freeId(draft.controls, "b");
        } else if (!draft.controls.containsKey(id) || draft.resolve(draft.controls.get(id)) == null) return false;
        if (newActionName != null) {
            if (actionId != null || draft.actions.size() >= PhoneProfiles.MAX_ACTIONS
                    || !PhoneProfiles.validName(newActionName, 20)) return false;
            for (Action a : draft.actions.values()) if (a.name.equalsIgnoreCase(newActionName)) return false;
            actionId = freeId(draft.actions, "a");
            draft.actions.put(actionId, new Action(actionId, newActionName, binding));
        } else if (actionId != null) {
            Action action = draft.actions.get(actionId);
            if (action == null || (!binding.allowsHold() && users(actionId, id, true) > 0)) return false;
            if (!action.binding.equals(binding)) draft.actions.put(actionId, new Action(actionId, action.name, binding));
        }
        draft.controls.put(id, new Element(id, label, hold, actionId == null ? binding : null, actionId));
        rebuild(id);
        if (add) overlap = !pad.positionNew(selected, layout);
        return true;
    }

    public void unlinkAction(String actionId) {
        if (!editable()) return;
        Action a = draft.actions.remove(actionId);
        if (a == null) return;
        draft.controls.replaceAll((id, e) -> actionId.equals(e.actionId)
            ? new Element(id, e.label, e.hold, a.binding, null) : e);
        rebuild(selected == null ? null : selected.id);
    }

    public boolean duplicate() {
        if (!canAdd() || selected == null || selected.binding() == null) return false;
        Element source = draft.controls.get(selected.id);
        String id = freeId(draft.controls, "b");
        draft.controls.put(id, new Element(id, source.label, source.hold, source.direct, source.actionId));
        // Place once per orientation, with the final dimensions and the same action link.
        draft.wide.copyStyle(source.id, id);
        draft.tall.copyStyle(source.id, id);
        rebuild(id);
        overlap = !pad.positionNew(selected, layout);
        return true;
    }

    public void remove() {
        if (!editable() || selected == null) return;
        remove(selected.id);
        rebuild(null);
    }

    private void remove(String id) {
        draft.controls.remove(id);
        draft.wide.reset(id);
        draft.tall.reset(id);
    }

    public void front() {
        if (!editable() || selected == null) return;
        String id = selected.id;
        draft.controls.put(id, draft.controls.remove(id));
        rebuild(id);
    }

    public boolean canRestore(Control c) {
        return canAdd() && c.key < 0 && c != Control.CONFIRM && !draft.controls.containsKey(c.name())
            && PhoneProfiles.supported(c, draft.gamepad(), draft.minecraft(), draft.look);
    }

    public void restore(Control c) {
        if (!canRestore(c)) return;
        draft.addAnchor(c);
        rebuild(c.name());
    }

    public void toggleLook() {
        if (!editable() || draft.preset != Profile.KEYBOARD) return;
        draft.look = !draft.look;
        if (!draft.look) {
            remove(Control.LOOK_MODE.name());
            remove(Control.LOOK_SPEED.name());
        }
        rebuild(null);
    }

    private void rebuild(String id) {
        cancelDrag();
        pad.rebuild();
        selected = id == null ? null : pad.find(id);
        overlap = false;
    }

    boolean down(int id, float x, float y) {
        if (!editable() || finger >= 0 || id < 0) return false;
        // A control selected by cycling stays draggable even when entirely covered by another.
        Pad p = selected != null && selected.contains(x, y) ? selected : pad.hit(x, y);
        selected = p;
        if (p == null) return false;
        finger = id;
        dragging = false;
        startX = x;
        startY = y;
        offsetX = p.x() - x;
        offsetY = p.y() - y;
        return true;
    }

    void move(int id, float x, float y) {
        if (id < 0 || id != finger || !Float.isFinite(x) || !Float.isFinite(y)) return;
        // Selection alone must not pin the default position across future resizes.
        if (!dragging && !pad.isDrag(x - startX, y - startY)) return;
        dragging = true;
        layout.move(selected.id, (x + offsetX) / pad.width(), (y + offsetY) / pad.height());
        pad.arrange();
    }

    void release(int id) { if (id == finger) cancelDrag(); }
    void cancelDrag() { finger = -1; }
}
