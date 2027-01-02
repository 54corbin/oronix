package today.honkai.oronix.input;

/**
 * What one host knows about typing, in three independent groups: the guest's target, the keyboard
 * policy, and what the user asked for. The {@link Level} is always derived from them.
 */
final class ImeState {
    /** Each level includes the one before it. */
    enum Level { DIRECT, BRIDGE, SHOW }

    /** SHOW and HIDE are explicit requests. HIDE only caps the automatic level at BRIDGE. */
    enum Intent { AUTO, SHOW, HIDE }

    enum Keyboard {
        TOUCH, DIRECT, BRIDGE, BRIDGE_BUTTON, BRIDGE_PANEL;

        static Keyboard resolve(boolean hardware, String mode, String windowMode) {
            if (!hardware) return TOUCH;
            if (!ImePolicyLogic.isAndroidImeHwKbdMode(mode)) return DIRECT;
            switch (ImePolicyLogic.normalizeHwKbdImeWindowMode(windowMode)) {
                case ImePolicyLogic.HW_KBD_IME_WIN_AUTO: return BRIDGE_PANEL;
                case ImePolicyLogic.HW_KBD_IME_WIN_MANUAL: return BRIDGE_BUTTON;
                default: return BRIDGE;
            }
        }
    }

    // Guest target.
    final int winId;
    final ImeEditor editor;
    private final boolean itemView;
    final boolean x11;
    // Keyboard policy.
    private final Keyboard keyboard;
    private final boolean autoShow;
    // User intent, and the panel visibility Android last reported.
    final Intent intent;
    final boolean visible;

    ImeState() {
        this(0, null, false, false, Keyboard.TOUCH, true, Intent.AUTO, false);
    }

    private ImeState(int winId, ImeEditor editor, boolean itemView, boolean x11,
                     Keyboard keyboard, boolean autoShow, Intent intent, boolean visible) {
        this.winId = winId;
        this.editor = editor;
        this.itemView = itemView;
        this.x11 = x11;
        this.keyboard = keyboard;
        this.autoShow = autoShow;
        this.intent = intent;
        this.visible = visible;
    }

    private Level autoLevel() {
        if (winId <= 0 || keyboard == Keyboard.DIRECT) return Level.DIRECT;
        if (editor == null) return x11 && keyboard != Keyboard.TOUCH ? Level.BRIDGE : Level.DIRECT;
        boolean panel = keyboard == Keyboard.TOUCH || keyboard == Keyboard.BRIDGE_PANEL;
        return panel && autoShow && !itemView ? Level.SHOW : Level.BRIDGE;
    }

    Level level() {
        if (winId <= 0) return Level.DIRECT;
        if (intent == Intent.SHOW) return Level.SHOW;
        Level auto = autoLevel();
        return intent == Intent.HIDE && auto == Level.SHOW ? Level.BRIDGE : auto;
    }

    boolean isBound() { return level() != Level.DIRECT; }
    boolean wantsPanel() { return level() == Level.SHOW; }

    ImeState update(int id, ImeEditor next, boolean isX11, Keyboard keys, boolean auto) {
        if (id <= 0 || (next != null && next.winId != id)) next = null;
        boolean sameEditor = sameEditor(id, next);
        // Item views are recognized when they enable. Surrounding text proves a real editor.
        boolean item = next != null && next.surrounding == null
            && (sameEditor ? itemView : ImePolicyLogic.isNonTextItemViewIme(false,
                next.hint, next.purpose, next.logicalWidth, next.logicalHeight));
        return new ImeState(id, next, item, isX11, keys, auto, nextIntent(id, next, sameEditor, keys), visible);
    }

    /** A request lasts as long as what it was made for. SHOW also survives moving to another field. */
    private Intent nextIntent(int id, ImeEditor next, boolean sameEditor, Keyboard keys) {
        if (id != winId || (keys == Keyboard.TOUCH) != (keyboard == Keyboard.TOUCH)) return Intent.AUTO;
        if (sameEditor || (next != null && intent == Intent.SHOW)) return intent;
        return Intent.AUTO;
    }

    ImeState request(boolean show) {
        if (winId <= 0) return this;
        if (show) return with(Intent.SHOW, visible);
        // HIDE means something only where the panel would otherwise come back by itself.
        return with(autoLevel() == Level.SHOW ? Intent.HIDE : Intent.AUTO, visible);
    }

    ImeState withVisible(boolean now) { return with(intent, now); }

    /**
     * Android reports the panel gone. On touch that is the user putting it away. With a hardware
     * keyboard the panel is a candidate bar that the IME closes on its own, which means nothing.
     */
    ImeState panelClosed() {
        ImeState closed = withVisible(false);
        return wantsPanel() && keyboard == Keyboard.TOUCH ? closed.request(false) : closed;
    }

    ImeState pause() { return intent == Intent.SHOW ? with(Intent.AUTO, visible) : this; }

    private ImeState with(Intent want, boolean now) {
        if (want == intent && now == visible) return this;
        return new ImeState(winId, editor, itemView, x11, keyboard, autoShow, want, now);
    }

    private boolean sameEditor(int id, ImeEditor other) {
        return id == winId && (editor == other
            || (editor != null && other != null && editor.session == other.session));
    }

    boolean sameEditor(ImeState old) { return editor != null && sameEditor(old.winId, old.editor); }

    /** Whether an input connection made for {@code old} no longer fits. */
    boolean needsRestart(ImeState old) {
        if (isBound() != old.isBound()) return true;
        if (!isBound()) return false;
        if (!sameEditor(old.winId, old.editor)) return true;
        if (editor == null) return x11 != old.x11;
        return editor.hint != old.editor.hint || editor.purpose != old.editor.purpose;
    }

    boolean hasNewCommit(ImeState old) {
        return !sameEditor(old.winId, old.editor) || (editor != null && editor.serial != old.editor.serial);
    }

    /** Two lines for the debug overlay: the guest target, then policy, intent and what follows from them. */
    @Override public String toString() {
        return "win " + winId + (x11 ? " x11" : "") + " | " + (editor == null ? "no editor" : editor)
            + (itemView ? " item view" : "") + "\n"
            + "keyboard " + keyboard + (autoShow ? "" : " auto-open off") + " | intent " + intent
            + " | level " + level() + " | panel " + (visible ? "visible" : "hidden");
    }

    boolean showButton(boolean hasTextInput) {
        if (winId <= 0 || keyboard == Keyboard.DIRECT || keyboard == Keyboard.BRIDGE) return false;
        if (keyboard == Keyboard.BRIDGE_BUTTON || !autoShow) return true;
        if (editor != null) return keyboard == Keyboard.TOUCH && !visible;
        return intent == Intent.SHOW || x11 || !hasTextInput;
    }
}
