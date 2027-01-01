package today.honkai.oronix.input;

/** Geometry, touch ownership and exclusive output routing for local and projected phone gamepads. */
public final class PhoneGamepadLogic {
    static final float DRAG_SLOP_DP = 5f;

    public enum Control {
        LEFT_STICK, RIGHT_STICK, DPAD,
        A(GamepadLogic.GP_BTN_SOUTH), B(GamepadLogic.GP_BTN_EAST),
        X(GamepadLogic.GP_BTN_NORTH), Y(GamepadLogic.GP_BTN_WEST),
        LB(GamepadLogic.GP_BTN_TL), RB(GamepadLogic.GP_BTN_TR),
        LT(GamepadLogic.GP_BTN_TL2), RT(GamepadLogic.GP_BTN_TR2),
        L3(GamepadLogic.GP_BTN_THUMBL), R3(GamepadLogic.GP_BTN_THUMBR),
        SELECT(GamepadLogic.GP_BTN_SELECT), START(GamepadLogic.GP_BTN_START),
        HOTBAR, LOOK_MODE, LOOK_SPEED, CONFIRM;

        final int key;
        Control() { this(-1); }
        Control(int key) { this.key = key; }
        public boolean isMinecraftOnly() { return this == HOTBAR || this == LOOK_MODE || this == LOOK_SPEED || this == CONFIRM; }

        private boolean tracksDrag() {
            return this == LEFT_STICK || this == DPAD || this == HOTBAR || this == RIGHT_STICK;
        }
    }

    /** Arrays are reused after the call. Each frame includes exactly one final SYN_REPORT. */
    public interface Sink {
        void send(int winId, int[] types, int[] codes, int[] values, int count);
    }

    public interface KeyboardMouse {
        void key(int winId, int evdev, boolean down);
        void modifiers(int winId, int mask);
        void button(int winId, int button, boolean down);
        void wheel(int winId, int steps);
        void move(int winId, float dx, float dy);
        void setAiming(boolean active);
        void setMinePending(boolean pending);
    }

    /** Geometry is shared by drawing and hit testing. One finger owns a control until lifted. */
    public static final class Pad {
        // Four notches in either direction reach every other slot of a wrapping nine-slot bar.
        public static final int HOTBAR_NOTCHES = 4;
        public final Control control;
        private float x, y, halfW, halfH, dx, dy;
        private int pointer = -1;
        private int hotbarNotch;
        private boolean round, dragged;
        private float startX, startY;

        private Pad(Control control) { this.control = control; }
        public float x() { return x; }
        public float y() { return y; }
        public float halfW() { return halfW; }
        public float halfH() { return halfH; }
        public float dx() { return dx; }
        public float dy() { return dy; }
        public boolean pressed() { return pointer >= 0; }
        boolean owns(int id) { return pointer == id && id >= 0; }

        /** Distance from the center to either rounded end's center. */
        public float hotbarTravel() { return halfW - halfH; }

        /** Require a full notch from the last switch, including when reversing direction. */
        int takeHotbarSteps() {
            int steps = (int) (dx * HOTBAR_NOTCHES - hotbarNotch);
            hotbarNotch += steps;
            return steps;
        }

        boolean contains(float px, float py) {
            float ax = Math.abs(px - x), ay = Math.abs(py - y);
            if (halfW <= 0 || !(ax <= halfW && ay <= halfH)) return false;
            if (control == Control.HOTBAR) {
                float end = Math.max(0, ax - hotbarTravel());
                return end * end + ay * ay <= halfH * halfH;
            }
            return !round || ax * ax + ay * ay <= halfW * halfW;
        }

        void begin(int id, float px, float py) {
            pointer = id;
            startX = px;
            startY = py;
            dragged = false;
            update(px, py);
        }

        void update(float px, float py) {
            if (!control.tracksDrag()) return;
            if (control == Control.HOTBAR) {
                // Touch anywhere on the track without changing items until the finger slides.
                if (Float.isFinite(px) && Float.isFinite(py)) {
                    dx = Math.max(-1f, Math.min(1f, (px - startX) / hotbarTravel()));
                }
                return;
            }
            if (control == Control.RIGHT_STICK && !round) {
                if (Float.isFinite(px) && Float.isFinite(py)) { dx = px - x; dy = py - y; }
                return;
            }
            float vx = (px - x) / halfW, vy = (py - y) / halfH;
            float len = (float) Math.hypot(vx, vy);
            if (!Float.isFinite(len) || len < (control == Control.DPAD ? 0.22f : 0.10f)) {
                dx = dy = 0f;
            } else if (control == Control.DPAD) {
                // Eight equal sectors. Positive Y points down, just like ABS_HAT0Y.
                dx = Math.abs(vx) >= Math.abs(vy) * 0.414214f ? Math.signum(vx) : 0f;
                dy = Math.abs(vy) >= Math.abs(vx) * 0.414214f ? Math.signum(vy) : 0f;
            } else {
                // Rescale the radial dead zone and saturate at the thumb cap's travel limit.
                float scale = Math.min(1f, (len - 0.10f) / 0.52f) / len;
                dx = vx * scale;
                dy = vy * scale;
            }
        }

        void release() { pointer = -1; dx = dy = 0f; hotbarNotch = 0; }
    }

    private final Sink sink;
    private final MinecraftGamepadLogic minecraft;
    private final MinecraftLookLogic look;
    private final PhoneGamepadEditor editor;
    private boolean mapped, manual;
    private int width, height;
    private float density = 1f;
    private int window;
    private final Pad[] pads = new Pad[Control.values().length];
    // Sticks, hat and triggers each have a second channel. One extra event ends the frame.
    private final int[] previous = new int[pads.length + 5];
    private final int[] types = new int[previous.length + 1];
    private final int[] codes = new int[types.length], values = new int[types.length];
    private int index, count, target;

    public PhoneGamepadLogic(Sink sink, KeyboardMouse keyboardMouse, PhoneGamepadEditor.Store store) {
        this.sink = sink;
        editor = new PhoneGamepadEditor(this, store);
        minecraft = new MinecraftGamepadLogic(keyboardMouse);
        for (Control c : Control.values()) pads[c.ordinal()] = new Pad(c);
        look = new MinecraftLookLogic(keyboardMouse, pad(Control.RIGHT_STICK));
    }

    public Pad pad(Control c) { return pads[c.ordinal()]; }

    /** Focus can be temporarily suspended by a menu. Only a different window resets a manual choice. */
    public void setTarget(int winId, String title, boolean focused) {
        int next = focused ? Math.max(0, winId) : 0;
        if (window != winId) manual = false;
        boolean useMapping = manual ? mapped : winId > 0 && MinecraftGamepadLogic.matches(title);
        if (target != next || mapped != useMapping) cancel();
        window = winId;
        target = next;
        if (mapped != useMapping) {
            mapped = useMapping;
            arrange();
        }
    }

    public boolean isMinecraft() { return mapped; }
    public boolean isSwipeLook() { return look.isSwipe(); }
    public boolean isScrolling() { return look.scrolling(); }
    public boolean isMining() { return look.mining(); }
    public float lookSpeed() { return look.speed(); }
    public float lookStickX() { return look.stickX(); }
    public float lookStickY() { return look.stickY(); }
    public float stickOriginX() { return look.originX(); }
    public float stickOriginY() { return look.originY(); }
    int width() { return width; }
    int height() { return height; }

    boolean isDrag(float dx, float dy) {
        float slop = DRAG_SLOP_DP * density;
        return dx * dx + dy * dy > slop * slop;
    }

    public PhoneGamepadEditor editor() { return editor; }

    public void toggleMinecraft() {
        if (window <= 0) return;
        cancel(); // Release through the old route before accepting any new fingers.
        mapped = !mapped;
        manual = true;
        arrange();
    }

    public void aimFrame(long frameNanos) {
        if (mapped && target > 0) look.frame(target, frameNanos);
    }

    /** A stationary contact has no motion events to drive the normal end-of-sample flush. */
    public boolean longPress() {
        if (!look.longPress()) return false;
        flush();
        return true;
    }

    void place(Control c, float x, float y, float radius) {
        place(c, x, y, radius, radius);
    }

    void place(Control c, float x, float y, float halfW, float halfH) {
        Pad p = pad(c);
        p.x = x; p.y = y; p.halfW = halfW; p.halfH = halfH;
        // The D-pad accepts diagonal taps, the hotbar is a horizontal track and look spans the screen.
        p.round = c != Control.DPAD && c != Control.HOTBAR && !(mapped && c == Control.RIGHT_STICK);
    }

    /** The floating toolbar handle and the touch layout share the same central exclusion. */
    public static int handleWidth(int w, int h, float density) {
        return Math.min(Math.round(56 * density), (int) (w * (w >= h ? .10f : .16f)));
    }

    public static int handleHeight(int h, float density) {
        return Math.min(Math.round(32 * density), (int) (h * .12f));
    }

    /** All coordinates refer to the usable phone area, excluding cutouts and visible chrome. */
    public void layout(int width, int height, float density) {
        cancel();
        this.width = Math.max(0, width);
        this.height = Math.max(0, height);
        this.density = Float.isFinite(density) && density > 0 ? density : 1f;
        arrange();
    }

    void arrange() {
        // A control absent from this mode must not keep its old hit area or be editable.
        for (Pad p : pads) place(p.control, 0, 0, 0, 0);
        if (width == 0 || height == 0) return;
        if (mapped) MinecraftGamepadLayout.arrange(this, width, height, density);
        else arrangeStandard();
        editor.apply(density);
    }

    private void arrangeStandard() {
        float w = width, h = height;
        float cap = density * 1.45f;
        float handle = handleHeight(height, density);
        boolean wide = w >= h * 1.35f;
        float s = Math.min(cap, wide ? Math.min(w / 630f, h / 252f) : Math.min(w / 360f, (h - handle) / 430f));
        float outer, inner, upper, lower, shoulder, trigger, bumper, menu, click, clickX;
        if (wide) {
            // Keep each thumb's controls together even on ultrawide displays.
            float edge = Math.min(36 * s, (w - 594 * s) / 2f);
            outer = edge + 70 * s; inner = edge + 210 * s;
            upper = h * 0.52f; lower = h * 0.69f;
            shoulder = h * 0.12f;
            menu = Math.max(shoulder, handle + 21 * s);
            trigger = edge + 50 * s; bumper = edge + 160 * s;
            click = h * 0.36f; clickX = w / 2f - 28 * s;
        } else {
            // Two rows for narrow/portrait windows, biased toward the thumbs on tall phones.
            float span = Math.min(h - handle, 520 * s), top = handle + (h - handle - span) * 0.72f;
            outer = inner = Math.min(w * 0.25f, 110 * s);
            upper = top + span * 0.32f; lower = top + span * 0.81f;
            shoulder = top + span * 0.07f;
            trigger = outer - 43 * s; bumper = outer + 43 * s;
            menu = click = top + span * 0.565f; clickX = outer - 35 * s;
        }
        place(Control.LT, trigger, shoulder, 25 * s);
        place(Control.LB, bumper, shoulder, 25 * s);
        place(Control.RT, w - trigger, shoulder, 25 * s);
        place(Control.RB, w - bumper, shoulder, 25 * s);
        place(Control.SELECT, w / 2f - 44 * s, menu, 20 * s);
        place(Control.START, w / 2f + 44 * s, menu, 20 * s);
        place(Control.L3, clickX, click, 21 * s);
        place(Control.R3, w - clickX, click, 21 * s);
        place(Control.LEFT_STICK, outer, upper, 64 * s);
        place(Control.RIGHT_STICK, w - inner, lower, 64 * s);
        place(Control.DPAD, inner, lower, 58 * s, 58 * s);
        float face = w - outer, gap = 44 * s, r = 26 * s;
        place(Control.A, face, upper + gap, r);
        place(Control.B, face + gap, upper, r);
        place(Control.X, face - gap, upper, r);
        place(Control.Y, face, upper - gap, r);
    }

    /** Last drawn wins. The Minecraft gesture plane is not an editable button. */
    Pad hit(float x, float y) {
        for (int i = pads.length - 1; i >= 0; --i) {
            Pad p = pads[i];
            if (mapped && p.control == Control.RIGHT_STICK) continue;
            if (p.contains(x, y)) return p;
        }
        return null;
    }

    private Pad owner(int id) {
        if (id >= 0) for (Pad p : pads) {
            if (p.owns(id) && !(mapped && p.control == Control.RIGHT_STICK)) return p;
        }
        return null;
    }

    public boolean down(int id, float x, float y) {
        if (editor.active()) return editor.down(id, x, y);
        if (target == 0 || id < 0 || owner(id) != null || isLookPointer(id)) return false;
        Pad p = hit(x, y);
        if (p != null) {
            if (p.pressed()) return false;
            p.begin(id, x, y);
            return true;
        }
        Pad area = pad(Control.RIGHT_STICK);
        // A drag from an action button can aim, but must not become half of a scroll.
        if (!mapped || !area.contains(x, y) || owner(area.pointer) != null) return false;
        return look.down(id, x, y, true);
    }

    public void move(int id, float x, float y) {
        if (editor.active()) { editor.move(id, x, y); return; }
        Pad p = owner(id);
        if (p != null && (!mapped || p.control.tracksDrag())) {
            p.update(x, y);
            return;
        }
        if (!mapped || id < 0 || !Float.isFinite(x) || !Float.isFinite(y)) return;
        Pad area = pad(Control.RIGHT_STICK);
        // Ordinary action keys can also start a look. A resting finger never reserves the
        // gesture plane. Do not reassign another finger's swipe or steal movement/hotbar drags.
        if (p != null && !p.dragged && isDrag(x - p.startX, y - p.startY)) {
            p.dragged = true;
            if (!area.pressed()) look.down(id, p.startX, p.startY, false);
        }
        // Swipe deltas rebase every sample. Slop must be measured from the original down.
        if (area.owns(id) && isDrag(x - area.startX, y - area.startY)) look.cancelPendingMine();
        look.move(id, x, y);
    }

    public boolean isLookPointer(int id) {
        return mapped && look.owns(id);
    }

    /** Final coordinates can arrive without a preceding MOVE. Only genuine lifts commit taps. */
    public void lift(int id, float x, float y) {
        if (editor.active()) {
            editor.move(id, x, y);
            editor.release(id);
            return;
        }
        if (mapped) {
            Pad p = owner(id);
            boolean action = p != null && !p.control.tracksDrag();
            if (p != null && p.control == Control.HOTBAR) {
                p.update(x, y);
                minecraft.scrollHotbar(target, p);
            } else if (isLookPointer(id) || action) move(id, x, y);
            if (look.isSwipe() || look.scrolling()) look.update(target, density);
            if (action && !p.dragged && Float.isFinite(x) && Float.isFinite(y)) {
                switch (p.control) {
                    case LOOK_MODE: look.toggleMode(); break;
                    case LOOK_SPEED: look.cycleSpeed(); break;
                    default: minecraft.tap(target, p.control); break;
                }
            }
        }
        release(id);
    }

    /** Canceled contacts never produce a tap, even when Android reports a final position. */
    public void release(int id) {
        if (editor.active()) { editor.release(id); return; }
        if (mapped) look.release(id);
        Pad p = owner(id);
        if (p != null) p.release();
    }

    public void cancel() {
        editor.cancelDrag();
        for (Pad p : pads) {
            if (mapped && p.control == Control.RIGHT_STICK) look.cancel();
            else p.release();
        }
        flush();
    }

    private void change(int type, int code, int value) {
        if (previous[index] != value) {
            previous[index] = value;
            types[count] = type;
            codes[count] = code;
            values[count++] = value;
        }
        index++;
    }

    /** Diff once per multi-pointer sample, not once per finger. No allocation on the input path. */
    public boolean flush() {
        if (editor.active()) return false;
        if (mapped) {
            boolean moved = look.update(target, density);
            return minecraft.update(target, this) || moved;
        }
        index = count = 0;
        for (Pad p : pads) {
            Control c = p.control;
            if (c.isMinecraftOnly()) continue;
            if (c.key >= 0) {
                if (c == Control.LT || c == Control.RT) {
                    change(GamepadLogic.GP_EV_ABS, c == Control.LT ? GamepadLogic.GP_ABS_Z : GamepadLogic.GP_ABS_RZ,
                        p.pressed() ? GamepadLogic.TRIGGER_MAX : 0);
                }
                change(GamepadLogic.GP_EV_KEY, c.key, p.pressed() ? 1 : 0);
            } else if (c == Control.DPAD) {
                change(GamepadLogic.GP_EV_ABS, GamepadLogic.GP_ABS_HAT0X, (int) p.dx);
                change(GamepadLogic.GP_EV_ABS, GamepadLogic.GP_ABS_HAT0Y, (int) p.dy);
            } else {
                boolean left = c == Control.LEFT_STICK;
                change(GamepadLogic.GP_EV_ABS, left ? GamepadLogic.GP_ABS_X : GamepadLogic.GP_ABS_RX,
                    GamepadLogic.normalizeStick(p.dx));
                change(GamepadLogic.GP_EV_ABS, left ? GamepadLogic.GP_ABS_Y : GamepadLogic.GP_ABS_RY,
                    GamepadLogic.normalizeStick(p.dy));
            }
        }
        if (count == 0) return false;
        types[count] = GamepadLogic.GP_EV_SYN;
        codes[count] = GamepadLogic.GP_SYN_REPORT;
        values[count] = 0;
        sink.send(target, types, codes, values, count + 1);
        return true;
    }
}
