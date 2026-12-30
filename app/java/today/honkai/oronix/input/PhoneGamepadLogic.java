package today.honkai.oronix.input;

/** Geometry, touch ownership and exclusive output routing for the projected phone gamepad. */
public final class PhoneGamepadLogic {
    public enum Control {
        LEFT_STICK, RIGHT_STICK, DPAD,
        A(GamepadLogic.GP_BTN_SOUTH), B(GamepadLogic.GP_BTN_EAST),
        X(GamepadLogic.GP_BTN_NORTH), Y(GamepadLogic.GP_BTN_WEST),
        LB(GamepadLogic.GP_BTN_TL), RB(GamepadLogic.GP_BTN_TR),
        LT(GamepadLogic.GP_BTN_TL2), RT(GamepadLogic.GP_BTN_TR2),
        L3(GamepadLogic.GP_BTN_THUMBL), R3(GamepadLogic.GP_BTN_THUMBR),
        SELECT(GamepadLogic.GP_BTN_SELECT), START(GamepadLogic.GP_BTN_START),
        HOTBAR, LOOK_MODE, LOOK_SPEED;

        final int key;
        Control() { this(-1); }
        Control(int key) { this.key = key; }
        public boolean isMinecraftOnly() { return this == HOTBAR || this == LOOK_MODE || this == LOOK_SPEED; }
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
    }

    /** Geometry is shared by drawing and hit testing. One finger owns a control until lifted. */
    public static final class Pad {
        public final Control control;
        private float x, y, halfW, halfH, dx, dy;
        private int pointer = -1;
        private boolean round;

        private Pad(Control control) { this.control = control; }
        public float x() { return x; }
        public float y() { return y; }
        public float halfW() { return halfW; }
        public float halfH() { return halfH; }
        public float dx() { return dx; }
        public float dy() { return dy; }
        public boolean pressed() { return pointer >= 0; }
        /** 1..9 while touching the Minecraft hotbar, otherwise 0. */
        public int slot() {
            if (control != Control.HOTBAR || !pressed()) return 0;
            return 1 + Math.max(0, Math.min(8, (int) ((dx + halfW) * 4.5f / halfW)));
        }

        private boolean contains(float px, float py) {
            float ax = Math.abs(px - x), ay = Math.abs(py - y);
            if (halfW <= 0 || ax > halfW || ay > halfH) return false;
            return !round || ax * ax + ay * ay <= halfW * halfW;
        }

        private void update(float px, float py) {
            if (control.key >= 0) return;
            // Rectangular look surface and hotbar use local pixels, never joystick normalization.
            if (control.isMinecraftOnly() || (control == Control.RIGHT_STICK && !round)) {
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

        private void release() { pointer = -1; dx = dy = 0f; }
    }

    private final Sink sink;
    private final MinecraftGamepadLogic minecraft;
    private final MinecraftLookLogic look;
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

    public PhoneGamepadLogic(Sink sink, KeyboardMouse keyboardMouse) {
        this.sink = sink;
        minecraft = new MinecraftGamepadLogic(keyboardMouse);
        look = new MinecraftLookLogic(keyboardMouse);
        for (Control c : Control.values()) pads[c.ordinal()] = new Pad(c);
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
    public float lookSpeed() { return look.speed(); }
    public float lookStickX() { return look.stickX(); }
    public float lookStickY() { return look.stickY(); }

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

    void place(Control c, float x, float y, float halfW, float halfH) {
        Pad p = pad(c);
        p.x = x; p.y = y; p.halfW = halfW; p.halfH = halfH;
        p.round = c == Control.LEFT_STICK || (!mapped && c != Control.DPAD && halfW == halfH);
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

    private void arrange() {
        float w = width, h = height;
        if (width == 0 || height == 0) {
            for (Pad p : pads) place(p.control, 0, 0, 0, 0);
            return;
        }
        if (mapped) {
            MinecraftGamepadLayout.arrange(this, width, height, density);
            return;
        }
        for (Pad p : pads) if (p.control.isMinecraftOnly()) place(p.control, 0, 0, 0, 0);
        float cap = density * 1.45f;
        float handle = handleHeight(height, density);
        boolean wide = w >= h * 1.35f;
        float s = Math.min(cap, wide ? Math.min(w / 630f, h / 252f) : Math.min(w / 360f, (h - handle) / 430f));
        float outer, inner, upper, lower, shoulder, trigger, bumper, shoulderW, menu, click, clickX;
        if (wide) {
            // Keep each thumb's controls together even on ultrawide displays.
            float edge = Math.min(36 * s, (w - 594 * s) / 2f);
            outer = edge + 70 * s; inner = edge + 210 * s;
            upper = h * 0.52f; lower = h * 0.69f;
            shoulder = h * 0.12f;
            menu = Math.max(shoulder, handle + 20 * s);
            trigger = edge + 50 * s; bumper = edge + 160 * s; shoulderW = 50 * s;
            click = h * 0.36f; clickX = w / 2f - 28 * s;
        } else {
            // Two rows for narrow/portrait windows, biased toward the thumbs on tall phones.
            float span = Math.min(h - handle, 520 * s), top = handle + (h - handle - span) * 0.72f;
            outer = inner = Math.min(w * 0.25f, 110 * s);
            upper = top + span * 0.32f; lower = top + span * 0.81f;
            shoulder = top + span * 0.07f;
            trigger = outer - 43 * s; bumper = outer + 43 * s; shoulderW = 38 * s;
            menu = click = top + span * 0.565f; clickX = outer - 35 * s;
        }
        place(Control.LT, trigger, shoulder, shoulderW, 21 * s);
        place(Control.LB, bumper, shoulder, shoulderW, 21 * s);
        place(Control.RT, w - trigger, shoulder, shoulderW, 21 * s);
        place(Control.RB, w - bumper, shoulder, shoulderW, 21 * s);
        place(Control.SELECT, w / 2f - 44 * s, menu, 38 * s, 19 * s);
        place(Control.START, w / 2f + 44 * s, menu, 38 * s, 19 * s);
        place(Control.L3, clickX, click, 21 * s, 21 * s);
        place(Control.R3, w - clickX, click, 21 * s, 21 * s);
        place(Control.LEFT_STICK, outer, upper, 64 * s, 64 * s);
        place(Control.RIGHT_STICK, w - inner, lower, 64 * s, 64 * s);
        place(Control.DPAD, inner, lower, 58 * s, 58 * s);
        float face = w - outer, gap = 44 * s, r = 26 * s;
        place(Control.A, face, upper + gap, r, r);
        place(Control.B, face + gap, upper, r, r);
        place(Control.X, face - gap, upper, r, r);
        place(Control.Y, face, upper - gap, r, r);
    }

    private Pad owner(int id) {
        if (id >= 0) for (Pad p : pads) if (p.pointer == id) return p;
        return null;
    }

    public boolean down(int id, float x, float y) {
        if (target == 0 || id < 0 || owner(id) != null || !Float.isFinite(x) || !Float.isFinite(y)) return false;
        for (Pad p : pads) {
            if (!p.pressed() && p.contains(x, y)) {
                p.pointer = id;
                p.update(x, y);
                if (mapped) {
                    switch (p.control) {
                        case RIGHT_STICK: look.begin(p); break;
                        case LOOK_MODE:
                            pad(Control.RIGHT_STICK).release();
                            look.toggleMode();
                            break;
                        case LOOK_SPEED: look.cycleSpeed(); break;
                        default: break;
                    }
                }
                return true;
            }
        }
        return false;
    }

    public void move(int id, float x, float y) {
        Pad p = owner(id);
        if (p != null) p.update(x, y);
    }

    public boolean isLookPointer(int id) {
        return mapped && id >= 0 && pad(Control.RIGHT_STICK).pointer == id;
    }

    /** Android can batch the last bit of a quick swipe into the lift, with no preceding MOVE. */
    public void finishSwipe(int id, float x, float y) {
        if (!look.isSwipe() || !isLookPointer(id)) return;
        Pad area = pad(Control.RIGHT_STICK);
        area.update(x, y);
        look.update(target, area, density);
    }

    public void up(int id) {
        Pad p = owner(id);
        if (p != null) p.release();
    }

    public void cancel() {
        for (Pad p : pads) p.release();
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
        if (mapped) {
            boolean moved = look.update(target, pad(Control.RIGHT_STICK), density);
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
