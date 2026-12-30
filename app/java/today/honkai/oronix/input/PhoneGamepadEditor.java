package today.honkai.oronix.input;

import java.util.EnumMap;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** One layout per orientation and input route. Edits are previews until explicitly saved. */
public final class PhoneGamepadEditor {
    public interface Store {
        String read(String key);
        void write(String key, String value);
    }

    private enum Profile {
        GAMEPAD_WIDE("gamepad_wide"), GAMEPAD_TALL("gamepad_tall"),
        MINECRAFT_WIDE("minecraft_wide"), MINECRAFT_TALL("minecraft_tall");

        final String key;
        Profile(String suffix) { key = "ext_phone_layout_" + suffix; }
    }

    private static final Control[] CONTROLS = Control.values();
    private final PhoneGamepadLogic pad;
    private final Store store;
    private final EnumMap<Profile, PhoneGamepadLayout> saved = new EnumMap<>(Profile.class);
    private EnumMap<Profile, PhoneGamepadLayout> drafts;
    private Profile profile;
    private PhoneGamepadLayout layout;
    private Control selected;
    private int finger = -1;
    private float startX, startY, offsetX, offsetY;
    private boolean dragging;

    PhoneGamepadEditor(PhoneGamepadLogic pad, Store store) {
        this.pad = pad;
        this.store = store;
    }

    public boolean active() { return drafts != null; }
    public Control selected() { return selected; }
    public int size() { return selected == null ? 100 : layout.size(selected); }
    public int opacity(Control c) { return layout == null || c == null ? 100 : layout.opacity(c); }

    void apply(float density) {
        boolean wide = pad.width() >= pad.height();
        Profile next = pad.isMinecraft() ? (wide ? Profile.MINECRAFT_WIDE : Profile.MINECRAFT_TALL)
            : (wide ? Profile.GAMEPAD_WIDE : Profile.GAMEPAD_TALL);
        if (profile != next) {
            cancelDrag();
            selected = null;
            profile = next;
        }
        PhoneGamepadLayout base = saved.get(profile);
        if (base == null) {
            base = PhoneGamepadLayout.parse(store.read(profile.key));
            saved.put(profile, base);
        }
        layout = base;
        if (active()) {
            layout = drafts.get(profile);
            if (layout == null) {
                layout = PhoneGamepadLayout.parse(base.encode());
                drafts.put(profile, layout);
            }
        }
        layout.apply(pad, pad.width(), pad.height(), density);
    }

    public void begin() {
        if (active()) return;
        pad.cancel();
        drafts = new EnumMap<>(Profile.class);
        pad.arrange();
    }

    public void finish(boolean save) {
        if (!active()) return;
        cancelDrag();
        selected = null;
        if (save) {
            // Rotation or a change of game while editing must not overwrite the other layout.
            drafts.forEach((key, draft) -> {
                String value = draft.encode();
                if (!value.equals(saved.get(key).encode())) {
                    store.write(key.key, value);
                    saved.put(key, draft);
                }
            });
        }
        drafts = null;
        pad.arrange();
    }

    private boolean editable(Control c) {
        return !(pad.isMinecraft() && c == Control.RIGHT_STICK) && pad.pad(c).halfW() > 0;
    }

    public void next() {
        if (!active()) return;
        cancelDrag();
        int start = selected == null ? 0 : selected.ordinal() + 1;
        for (int i = 0; i < CONTROLS.length; i++) {
            Control c = CONTROLS[(start + i) % CONTROLS.length];
            if (editable(c)) { selected = c; return; }
        }
    }

    public void setSize(int percent) {
        if (selected == null) return;
        layout.setSize(selected, percent);
        pad.arrange();
    }

    public void setOpacity(int percent) {
        if (selected != null) layout.setOpacity(selected, percent);
    }

    public void reset(boolean all) {
        if (!active() || layout == null) return;
        cancelDrag();
        if (all) layout.reset();
        else if (selected != null) layout.reset(selected);
        pad.arrange();
    }

    boolean down(int id, float x, float y) {
        if (finger >= 0 || id < 0) return false;
        // A control selected by cycling stays draggable even when entirely covered by another.
        Pad p = selected != null && pad.pad(selected).contains(x, y) ? pad.pad(selected) : pad.hit(x, y);
        selected = p == null ? null : p.control;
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
        layout.move(selected, (x + offsetX) / pad.width(), (y + offsetY) / pad.height());
        pad.arrange();
    }

    void release(int id) { if (id == finger) cancelDrag(); }
    void cancelDrag() { finger = -1; }
}
