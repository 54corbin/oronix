package today.honkai.oronix.input;

import today.honkai.oronix.input.ImeSession.Keyboard;

public final class ImeSessionTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static ImeEditor editor(int session, int serial, byte[] text, int width) {
        return new ImeEditor(1, session, serial, 0, 0, text, 0, 0, 1,
            10, 20, width, 20, width, 20);
    }

    public static void main(String[] args) {
        ImeSession idle = new ImeSession();
        ImeEditor field = editor(1, 1, new byte[0], 0);
        check(field.hasCursor() && field.surrounding != null, "zero-width caret and empty field");
        ImeEditor unicode = new ImeEditor(1, 1, 1, 0, 0,
            "a中😀".getBytes(java.nio.charset.StandardCharsets.UTF_8), 8, 4, 0, 0, 0, 0, 0, -1, -1);
        check(unicode.cursor == 4 && unicode.anchor == 2, "convert UTF-8 byte offsets to UTF-16");
        ImeSession start = idle.update(1, field, Keyboard.TOUCH, false, false);
        check(start.isBound() && start.needsShow() && start.needsRestart(idle), "new session binds and shows");
        ImeSession request = start.showRequested();
        check(request.isActive() && request.manualVisibility(false).needsHide(request), "hide cancels even without insets");
        check(request.manualVisibility(true) == request, "a second WM show cannot cancel a pending show");
        check(!request.update(1, field, Keyboard.TOUCH, false, false).needsShow(), "one outstanding request");
        check(!request.showRejected().isActive(), "rejected request clears");
        check(request.pressButton().needsShow(), "explicit reopen without visibility feedback");
        ImeSession visible = request.insets(true);
        check(!visible.showButton(false, true), "hide touch button while visible");
        ImeSession changed = visible.update(1, editor(1, 2, new byte[]{65}, 1), Keyboard.TOUCH, false, false);
        check(changed.hasNewCommit(visible) && !changed.needsRestart(visible)
            && !changed.needsShow() && !changed.needsHide(visible), "normal edits keep binding and panel");
        check(!changed.update(1, editor(1, 2, new byte[]{65}, 2), Keyboard.TOUCH, false, false)
            .hasNewCommit(changed), "geometry-only snapshots preserve pending edits");
        ImeSession hidden = changed.insets(false);
        ImeEditor bare = new ImeEditor(1, 1, 3, 0, 0, null, 0, 0, 0, 0, 0, 0, 0, -1, -1);
        ImeSession replay = hidden.update(1, bare, Keyboard.TOUCH, false, false);
        check(!bare.hasCursor() && bare.surrounding == null, "no editor metadata");
        check(!replay.needsShow() && !replay.needsRestart(hidden) && replay.showButton(false, true),
            "dismissal survives same-session updates and focus replay");
        check(replay.manualVisibility(true).needsShow() && !replay.manualVisibility(true).needsRestart(replay), "manual reopen reuses binding");
        ImeSession disabled = visible.update(1, null, Keyboard.TOUCH, false, false);
        check(disabled.editor == null && !disabled.isBound() && disabled.needsHide(visible)
            && disabled.needsRestart(visible), "disable revokes immediately");
        ImeSession replaced = hidden.update(1, editor(2, 1, null, 0), Keyboard.TOUCH, false, false);
        check(replaced.needsRestart(hidden) && replaced.needsShow(), "new session gets its own show request");
        check(!visible.update(1, editor(2, 1, null, 0), Keyboard.TOUCH, false, false).needsShow(),
            "already visible panel stays up across editors");

        ImeSession item = idle.update(1, editor(1, 0, null, 60), Keyboard.TOUCH, false, false);
        check(!item.needsShow() && item.update(1, field, Keyboard.TOUCH, false, false).needsShow(),
            "item view becomes a real editor even with empty surrounding text");
        ImeSession optOut = item.update(1, field, Keyboard.TOUCH, true, false);
        check(!optOut.needsShow() && optOut.manualVisibility(true).needsShow(), "per-app opt-out permits only manual show");
        check(!hidden.update(1, editor(1, 3, null, 60), Keyboard.TOUCH, false, false)
            .update(1, field, Keyboard.TOUCH, false, false).needsShow(), "metadata cannot undo dismissal");

        check(Keyboard.resolve(false, "direct", "off") == Keyboard.TOUCH
            && Keyboard.resolve(true, "direct", "auto") == Keyboard.DIRECT
            && Keyboard.resolve(true, " ANDROID_IME ", " AUTO ") == Keyboard.AUTO, "hardware policy");
        ImeSession direct = visible.update(1, field, Keyboard.DIRECT, false, false);
        check(!direct.isBound() && !direct.showButton(true, true) && direct.needsHide(visible), "direct mode");
        ImeSession override = direct.manualVisibility(true).showRequested().showRejected();
        check(override.isBound() && !override.needsShow() && !override.manualVisibility(false).isBound(), "direct manual binding");
        ImeSession manual = idle.update(1, field, Keyboard.MANUAL, false, false);
        check(manual.isBound() && !manual.needsShow() && manual.showButton(false, true), "hardware manual");
        check(manual.update(1, field, Keyboard.AUTO, false, false).needsShow(), "enabling candidates");
        ImeSession x11 = idle.update(1, null, Keyboard.OFF, false, true);
        check(x11.isBound() && !x11.needsShow() && !x11.showButton(false, false), "hardware X11 composing");
        check(x11.manualVisibility(true).showRequested().insets(true).insets(false).isBound(), "X11 retains hardware binding");
        check(x11.update(2, null, Keyboard.OFF, false, true).needsRestart(x11), "rebind on window change");
        ImeSession fallback = idle.update(2, null, Keyboard.TOUCH, false, false).manualVisibility(true);
        check(fallback.isBound() && fallback.needsShow() && !fallback.pause().isBound(), "manual fallback");
        ImeSession opening = fallback.showRequested().insets(false).insets(true);
        check(opening.isBound() && opening.isVisible(), "early hidden frame retains the manual binding");
        ImeSession first = optOut.pressButton().showRequested().insets(true);
        ImeSession second = first.update(1, editor(2, 2, null, 0), Keyboard.TOUCH, true, false);
        check(second.isVisible() && second.needsRestart(first) && !second.needsHide(first),
            "direct editor replacement preserves manual visibility");
        check(second.update(1, null, Keyboard.TOUCH, true, false).needsHide(second), "disable ends manual editor");
    }
}
