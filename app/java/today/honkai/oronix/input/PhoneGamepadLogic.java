package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadEditor.Profile;
import today.honkai.oronix.input.PhoneProfiles.Element;
import today.honkai.oronix.input.PhoneProfiles.Scheme;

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

    /** Relative aim uses rad/s. Both tilt sources report the device axes in m/s². */
    public enum GyroInput { RELATIVE_RATE, GRAVITY, ACCELEROMETER }

    /** The level uses the same angular range as tilt input, not the thumb's combined position. */
    public static final float TILT_SAFE_FRACTION = PhoneGyroLogic.SAFE_FRACTION;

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
        /** Null on free buttons. An anchor determines adaptive geometry, never the live binding. */
        public final Control control;
        public final String id;
        private Element element;
        private PhoneBinding binding;
        private boolean original;

        public PhoneBinding binding() { return binding; }
        public String label() { return element.label; }
        public boolean hold() { return element.hold; }
        public String actionId() { return element.actionId; }
        public boolean original() { return original; }
        private boolean tracksDrag() { return control != null && control.tracksDrag(); }

        private float x, y, halfW, halfH, dx, dy;
        private int pointer = -1;
        private int hotbarNotch;
        private boolean round, dragged;
        private float startX, startY;

        private Pad(String id, Control control) { this.id = id; this.control = control; }
        void place(float x, float y, float halfW, float halfH) {
            this.x = x; this.y = y; this.halfW = halfW; this.halfH = halfH;
        }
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
            if (!tracksDrag()) return;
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

    private final PhoneGamepadOutput output;
    private final PhoneGyroLogic gyro;
    private final MinecraftGamepadLogic minecraft;
    private final MinecraftLookLogic minecraftLook, keyboardLook;
    private MinecraftLookLogic look;
    private final PhoneGamepadEditor editor;
    private PhoneGamepadTarget window = PhoneGamepadTarget.unidentified(0, "");
    private int manualId; // Zero follows the application binding, then the detected preset's default.
    private int width, height, target;
    private float density = 1f;
    private final Pad[] anchors = new Pad[Control.values().length];
    private Pad[] visible;

    public PhoneGamepadLogic(Sink sink, KeyboardMouse keyboardMouse, PhoneProfiles profiles,
                             PhoneGamepadEditor.Store store) {
        output = new PhoneGamepadOutput(sink, keyboardMouse);
        gyro = new PhoneGyroLogic(keyboardMouse);
        minecraft = new MinecraftGamepadLogic(keyboardMouse);
        for (Control c : Control.values()) anchors[c.ordinal()] = new Pad(c.name(), c);
        minecraftLook = new MinecraftLookLogic(keyboardMouse, pad(Control.RIGHT_STICK));
        keyboardLook = new MinecraftLookLogic(keyboardMouse, pad(Control.RIGHT_STICK));
        editor = new PhoneGamepadEditor(this, profiles, store);
        rebuild();
    }

    public Pad pad(Control c) { return anchors[c.ordinal()]; }
    public int count() { return visible.length; }
    public Pad at(int index) { return visible[index]; }
    public Pad find(String id) {
        for (Pad p : visible) if (p.id.equals(id)) return p;
        return null;
    }

    /** Resolve links, labels and z order only on a scheme edit or switch, never on a touch sample. */
    void rebuild() {
        Scheme s = editor.scheme();
        look = s.preset == Profile.KEYBOARD ? keyboardLook : minecraftLook;
        if (s.look && !editor.active()) {
            look.configure(s.controls.containsKey(Control.LOOK_MODE.name()),
                s.controls.containsKey(Control.LOOK_SPEED.name()));
        }
        visible = new Pad[s.controls.size()];
        int i = 0;
        for (Element e : s.controls.values()) {
            Pad p = e.anchor == null ? new Pad(e.id, null) : pad(e.anchor);
            p.element = e;
            p.binding = s.resolve(e);
            p.original = e.anchor != null && e.label.isEmpty() && (p.binding == null ||
                (s.gamepad() ? p.binding.code == e.anchor.key : s.minecraft()
                    && p.binding.equals(MinecraftGamepadLogic.binding(e.anchor))));
            visible[i++] = p;
        }
        arrange();
    }

    /** Losing focus to a dialog is not a window change. A draft never follows a new target. */
    public void setTarget(PhoneGamepadTarget next, boolean focused) {
        boolean sameWindow = window.winId == next.winId;
        if (!sameWindow) manualId = 0;
        route(next, focused ? Math.max(0, next.winId) : 0, sameWindow && editor.active());
    }

    public boolean manualProfile() { return manualId != 0; }

    /** Zero drops just the temporary override, without touching the stored binding. */
    public boolean selectProfile(int id) {
        if (window.winId <= 0 || editor.active() || editor.saving()) return false;
        if (id != 0 && editor.profiles().get(id) == null) return false;
        applyProfile(id);
        return true;
    }

    /** Binding, unbinding and deletion resume automatic selection for the initiating window. */
    void applyProfile(int choice) {
        manualId = window.winId > 0 ? choice : 0;
        reconcileProfile();
    }

    void reconcileProfile() {
        if (manualId != 0 && editor.profiles().get(manualId) == null) manualId = 0;
        route(window, target, false);
    }

    private void route(PhoneGamepadTarget app, int nextTarget, boolean keepDraft) {
        PhoneProfiles profiles = editor.profiles();
        int id = manualId != 0 ? manualId : profiles.boundId(app.key);
        Scheme next = keepDraft ? editor.scheme() : profiles.get(id != 0 ? id : profiles.defaultId(app.preset));
        // A save can replace a scheme without changing its ID. Unrelated saves keep held inputs.
        boolean replace = window.winId != app.winId || next != editor.scheme();
        if (replace || target != nextTarget) cancel();
        window = app;
        target = nextTarget;
        if (replace) editor.activate(next);
    }

    public int window() { return window.winId; }
    public String appKey() { return window.key; }
    public String appLabel() { return window.label; }
    public int boundProfileId() { return editor.profiles().boundId(window.key); }
    public boolean canBindProfile() { return editor.profiles().canBind(window.key); }
    public boolean isMinecraft() { return editor.scheme().minecraft(); }
    public boolean gamepad() { return editor.scheme().gamepad(); }
    public boolean hasLook() { return editor.scheme().look; }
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

    public boolean acceptsGyro() {
        return target > 0 && width > 0 && height > 0 && !editor.active();
    }

    public boolean tiltVisible() { return gyro.tiltVisible(); }
    public float tiltX() { return gyro.tiltX(); }
    public float tiltY() { return gyro.tiltY(); }
    public float tiltPower() { return gyro.tiltPower(); }

    /** Zero sensitivity disarms the sensor without releasing any touch-owned channels. */
    public void configureGyro(float sensitivity, boolean invertY) {
        if (gyro.configure(sensitivity, invertY)) flush();
    }

    public void gyroSample(long nanos, long nowNanos, int rotation, GyroInput input, float[] values) {
        if (!acceptsGyro() || isScrolling()) return;
        if (gyro.sample(target, gamepad(), nanos, nowNanos, rotation, input, values)) flush();
    }

    /** Return the next stick or level expiry delay, or zero if no timer is needed. */
    public long expireGyro(long nowNanos) {
        if (!gyro.needsExpiry()) return 0;
        long delay = gyro.remainingNanos(nowNanos);
        if (delay > 0) return delay;
        if (gyro.pause()) flush();
        return 0;
    }

    public void aimFrame(long frameNanos) {
        if (hasLook() && target > 0) look.frame(target, frameNanos);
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
        p.place(x, y, halfW, halfH);
        // The D-pad accepts diagonal taps, the hotbar is a horizontal track and look spans the screen.
        p.round = c != Control.DPAD && c != Control.HOTBAR && !(!gamepad() && c == Control.RIGHT_STICK);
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
        arrangeBase();
        if (width > 0 && height > 0) editor.apply(density);
    }

    private void arrangeBase() {
        for (Pad p : anchors) p.place(0, 0, 0, 0);
        if (width == 0 || height == 0) {
            for (Pad p : visible) if (p.control == null) p.place(0, 0, 0, 0);
            return;
        }
        if (gamepad()) arrangeStandard();
        else MinecraftGamepadLayout.arrange(this, width, height, density);
        for (Pad p : anchors) {
            if (p.control == Control.RIGHT_STICK && hasLook()) continue;
            if (!editor.scheme().controls.containsKey(p.id)) p.place(0, 0, 0, 0);
        }
        for (Pad p : visible) {
            if (p.control != null) continue;
            float radius = Math.min(27 * density, Math.min(width, height) * .085f);
            p.round = true;
            p.place(width * .5f, height * .5f, radius, radius);
        }
    }

    /** Evaluate the other orientation on the same adaptive anchors, without changing the editor selection. */
    boolean positionNew(Pad p, PhoneGamepadLayout layout) {
        if (width <= 0 || height <= 0) return false;
        int w = width, h = height;
        boolean free;
        try {
            width = h;
            height = w == h ? w + 1 : w;
            PhoneGamepadLayout other = w >= h ? editor.scheme().tall : editor.scheme().wide;
            arrangeBase();
            other.apply(this, width, height, density);
            free = placeFree(p, other);
        } finally {
            width = w;
            height = h;
            arrange();
        }
        return placeFree(p, layout) && free;
    }

    /** Prefer the middle (clear of the editor bar), then the least crowded reachable grid point. */
    boolean placeFree(Pad p, PhoneGamepadLayout layout) {
        float r = p.halfW();
        if (r <= 0) return false;
        float top = Math.min(height - r, handleHeight(height, density) + r);
        int cols = Math.max(1, Math.min(40, (int) ((width - 2*r) / r)));
        int rows = Math.max(1, Math.min(40, (int) ((height - top - r) / r)));
        float best = -Float.MAX_VALUE, bx = 0, by = 0;
        boolean clear = false;
        for (int i = 0; i <= cols; i++) {
            float x = r + (width - 2*r) * i / cols;
            for (int j = 0; j <= rows; j++) {
                float y = top + (height - top - r) * j / rows;
                float space = r * .4f;
                for (Pad q : visible) {
                    if (q == p || q.halfW <= 0) continue;
                    float gap = Math.max(Math.abs(q.x - x) - q.halfW, Math.abs(q.y - y) - q.halfH) - r;
                    space = Math.min(space, gap);
                    if (clear && space < 0) break;
                }
                if (clear && space < 0) continue;
                float score = space - r * .25f * (Math.abs(.5f - x/width) + Math.abs(.5f - y/height));
                if (score > best || (!clear && space >= 0)) {
                    clear = space >= 0;
                    best = score;
                    bx = x;
                    by = y;
                }
            }
        }
        layout.move(p.id, bx / width, by / height);
        p.place(bx, by, r, r);
        return clear;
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

    /** Last drawn wins. The optional gesture plane is never an editable button. */
    Pad hit(float x, float y) {
        for (int i = visible.length - 1; i >= 0; --i) if (visible[i].contains(x, y)) return visible[i];
        return null;
    }

    private Pad owner(int id) {
        if (id >= 0) for (Pad p : visible) if (p.owns(id)) return p;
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
        if (!hasLook() || !area.contains(x, y) || owner(area.pointer) != null) return false;
        boolean claimed = look.down(id, x, y, isMinecraft());
        if (look.scrolling()) gyro.pause();
        return claimed;
    }

    public void move(int id, float x, float y) {
        if (editor.active()) { editor.move(id, x, y); return; }
        Pad p = owner(id);
        if (p != null && p.tracksDrag()) {
            p.update(x, y);
            return;
        }
        if (id < 0 || !Float.isFinite(x) || !Float.isFinite(y)) return;
        Pad area = pad(Control.RIGHT_STICK);
        if (p != null && !p.dragged && isDrag(x - p.startX, y - p.startY)) {
            p.dragged = true;
            if (hasLook() && !area.pressed()) look.down(id, p.startX, p.startY, false);
        }
        if (!hasLook()) return;
        // Swipe deltas rebase every sample. Slop must be measured from the original down.
        if (area.owns(id) && isDrag(x - area.startX, y - area.startY)) look.cancelPendingMine();
        look.move(id, x, y);
    }

    public boolean isLookPointer(int id) {
        return hasLook() && look.owns(id);
    }

    /** Final coordinates can arrive without a preceding MOVE. Only genuine lifts commit taps. */
    public void lift(int id, float x, float y) {
        if (editor.active()) {
            editor.move(id, x, y);
            editor.release(id);
            return;
        }
        Pad p = owner(id);
        boolean action = p != null && !p.tracksDrag();
        if (p != null && p.control == Control.HOTBAR) {
            p.update(x, y);
            minecraft.scrollHotbar(target, p);
        } else if (isLookPointer(id) || action) move(id, x, y);
        if (hasLook() && (look.isSwipe() || look.scrolling())) look.update(target, density);
        if (action && !p.dragged && Float.isFinite(x) && Float.isFinite(y)) {
            if (p.control == Control.LOOK_MODE) look.toggleMode();
            else if (p.control == Control.LOOK_SPEED) look.cycleSpeed();
            else if (!p.hold()) output.tap(target, p.binding);
        }
        release(id);
    }

    /** Canceled contacts never produce a tap, even when Android reports a final position. */
    public void release(int id) {
        if (editor.active()) { editor.release(id); return; }
        if (hasLook()) look.release(id);
        Pad p = owner(id);
        if (p != null) p.release();
    }

    public void cancel() {
        gyro.reset();
        cancelTouches();
    }

    /** Starting or finishing a finger stream must not center an independent gyro turn. */
    public void cancelTouches() {
        editor.cancelDrag();
        if (hasLook()) look.cancel();
        for (Pad p : visible) p.release();
        flush();
    }

    /** Diff once per multi-pointer sample, not once per finger. No allocation on the input path. */
    public boolean flush() {
        if (editor.active()) return false;
        boolean changed = hasLook() && look.update(target, density);
        if (isMinecraft()) changed |= minecraft.scrollHotbar(target, pad(Control.HOTBAR));
        output.begin();
        for (Pad p : visible) if (p.pressed() && p.hold()) output.hold(p.binding);
        Pad right = pad(Control.RIGHT_STICK);
        return output.flush(target, gamepad(), pad(Control.LEFT_STICK),
            right.dx() + gyro.stickX(), right.dy() + gyro.stickY(),
            pad(Control.DPAD), look.mining()) || changed;
    }
}
