package today.honkai.oronix.input;

/** One host's text-input binding, keyboard policy and outstanding window request. */
final class ImeSession {
    enum Keyboard {
        TOUCH, DIRECT, OFF, MANUAL, AUTO;

        static Keyboard resolve(boolean hardware, String mode, String windowMode) {
            if (!hardware) return TOUCH;
            if (!ImePolicyLogic.isAndroidImeHwKbdMode(mode)) return DIRECT;
            switch (ImePolicyLogic.normalizeHwKbdImeWindowMode(windowMode)) {
                case ImePolicyLogic.HW_KBD_IME_WIN_AUTO: return AUTO;
                case ImePolicyLogic.HW_KBD_IME_WIN_MANUAL: return MANUAL;
                default: return OFF;
            }
        }
    }

    private enum Binding { NONE, EDITOR, X11 }
    private enum Panel { HIDDEN, WAIT_TEXT, AUTO, MANUAL }
    private enum Visibility { HIDDEN, PENDING, REQUESTED, VISIBLE }

    final int winId;
    final ImeEditor editor;
    private final Keyboard keyboard;
    private final Binding binding;
    private final Panel panel;
    private final Visibility visibility;

    ImeSession() {
        this(0, null, Keyboard.TOUCH, Binding.NONE, Panel.HIDDEN, Visibility.HIDDEN);
    }

    private ImeSession(int winId, ImeEditor editor, Keyboard keyboard, Binding binding,
                       Panel panel, Visibility visibility) {
        this.winId = winId;
        this.editor = editor;
        this.keyboard = keyboard;
        this.binding = binding;
        this.panel = panel;
        this.visibility = visibility;
    }

    private boolean sameSession(int id, ImeEditor next) {
        return id == winId && (editor == next ||
            (editor != null && next != null && editor.session == next.session));
    }

    ImeSession update(int id, ImeEditor next, Keyboard keys, boolean autoDisabled, boolean x11) {
        if (id <= 0 || (next != null && next.winId != id)) next = null;
        Binding bind = Binding.NONE;
        if (id > 0 && keys != Keyboard.DIRECT) {
            if (next != null) bind = Binding.EDITOR;
            else if (x11 && keys != Keyboard.TOUCH) bind = Binding.X11;
        }

        boolean allowAuto = next != null && !autoDisabled && (keys == Keyboard.TOUCH || keys == Keyboard.AUTO);
        boolean connected = keyboard == Keyboard.TOUCH && keys != Keyboard.TOUCH;
        boolean newSession = !sameSession(id, next);
        Panel want = panel;
        if (newSession) {
            // Keep a manual panel across a direct editor replacement, but not a disable.
            if (id == winId && next != null && panel == Panel.MANUAL && !connected) {
                want = Panel.MANUAL;
            } else if (next != null && ImePolicyLogic.isNonTextItemViewIme(next.surrounding != null,
                    next.hint, next.purpose, next.logicalWidth, next.logicalHeight)) {
                want = Panel.WAIT_TEXT;
            } else {
                want = allowAuto ? Panel.AUTO : Panel.HIDDEN;
            }
        } else if ((connected && panel != Panel.WAIT_TEXT) || (panel == Panel.AUTO && !allowAuto)) {
            want = Panel.HIDDEN;
        } else if (panel == Panel.WAIT_TEXT && next.surrounding != null) {
            // Only a previously suppressed item view can become an editor mid-session.
            want = allowAuto ? Panel.AUTO : Panel.HIDDEN;
        } else if (panel == Panel.HIDDEN && allowAuto && keys == Keyboard.AUTO && keys != keyboard) {
            want = Panel.AUTO;
        }

        Visibility status = visibility;
        if (want != panel || (newSession && want != Panel.MANUAL)) {
            if (want == Panel.HIDDEN || want == Panel.WAIT_TEXT) status = Visibility.HIDDEN;
            else if (visibility != Visibility.VISIBLE) status = Visibility.PENDING;
        }
        return new ImeSession(id, next, keys, bind, want, status);
    }

    boolean isBound() {
        return panel == Panel.MANUAL || binding != Binding.NONE;
    }

    boolean sameEditor(ImeSession old) {
        return editor != null && sameSession(old.winId, old.editor);
    }

    boolean needsRestart(ImeSession old) {
        if (isBound() != old.isBound()) return true;
        if (!isBound()) return false;
        if (!sameSession(old.winId, old.editor)) return true;
        return editor != null && (editor.hint != old.editor.hint || editor.purpose != old.editor.purpose);
    }

    boolean hasNewCommit(ImeSession old) {
        return !sameSession(old.winId, old.editor) || (editor != null && editor.serial != old.editor.serial);
    }

    private ImeSession withPanel(Panel want, Visibility status) {
        if (want == panel && status == visibility) return this;
        return new ImeSession(winId, editor, keyboard, binding, want, status);
    }

    boolean isActive() {
        // A request can be cancelled even on hosts without IME insets.
        return visibility != Visibility.HIDDEN || panel == Panel.MANUAL;
    }

    boolean showButton(boolean autoDisabled, boolean hasTextInput) {
        if (winId <= 0 || keyboard == Keyboard.DIRECT || keyboard == Keyboard.OFF) return false;
        if (keyboard == Keyboard.MANUAL || autoDisabled) return true;
        if (editor != null) return keyboard == Keyboard.TOUCH && visibility != Visibility.VISIBLE;
        return panel == Panel.MANUAL || binding == Binding.X11 || !hasTextInput;
    }

    boolean isVisible() {
        return visibility == Visibility.VISIBLE;
    }

    // The floating button follows actual visibility. On API 29 the host may
    // never see insets, so an explicit open must also work after system Back.
    ImeSession pressButton() {
        if (winId <= 0) return this;
        return isVisible() ? dismiss() : withPanel(Panel.MANUAL, Visibility.PENDING);
    }

    ImeSession manualVisibility(boolean show) {
        if (!show) return dismiss();
        if (winId <= 0 || visibility != Visibility.HIDDEN) return this;
        return withPanel(Panel.MANUAL, Visibility.PENDING);
    }

    private ImeSession dismiss() {
        return withPanel(Panel.HIDDEN, Visibility.HIDDEN);
    }

    ImeSession pause() {
        return panel == Panel.MANUAL || needsShow() ? dismiss() : this;
    }

    boolean needsShow() {
        return visibility == Visibility.PENDING;
    }

    boolean needsHide(ImeSession old) {
        return visibility == Visibility.HIDDEN &&
            (old.visibility == Visibility.VISIBLE || old.visibility == Visibility.REQUESTED);
    }

    ImeSession showRequested() {
        return withPanel(panel, Visibility.REQUESTED);
    }

    ImeSession showRejected() {
        if (keyboard == Keyboard.DIRECT && panel == Panel.MANUAL) {
            // A direct-mode manual binding also serves physical-key composition.
            return withPanel(panel, Visibility.HIDDEN);
        }
        return dismiss();
    }

    ImeSession insets(boolean visible) {
        if (visible) return withPanel(panel, Visibility.VISIBLE);
        // A hidden frame during the show request is not a dismissal.
        return isVisible() ? dismiss() : this;
    }
}
