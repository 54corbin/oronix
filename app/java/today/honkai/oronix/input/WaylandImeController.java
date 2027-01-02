package today.honkai.oronix.input;

import android.graphics.Matrix;
import android.graphics.RectF;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorBoundsInfo;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.x11.X11ImeBridge;

/** Keeps the Android target view, input connection and panel in step with {@link ImeState}. */
public final class WaylandImeController implements WaylandInputConnection.Host {
    private static final long IME_LOCKED_MOD_RESTART_DEBOUNCE_MS = 250L;

    private final WaylandImeHost host;
    private final WaylandInputConnection.SurroundingState surr = new WaylandInputConnection.SurroundingState();
    private final WaylandInputConnection.TextRouter textRouter = new WaylandInputConnection.TextRouter();
    private final HardwareKeyboardObserver hwKbdObserver;
    private FloatingImeButton kbdBtn;
    private final ImeActionMenu menu = new ImeActionMenu();
    /** Non-null only while the debug setting is on. */
    private ImeDebugHud debug;
    /** One per binding. Android asks for it several times and may serve any of the answers. */
    private WaylandInputConnection connection;

    private ImeState state = new ImeState();
    /** The state Android last saw. It lags behind while the window has no focus. */
    private ImeState applied = state;
    private boolean panelRequested;
    private boolean softInputSuspended;
    /** The IME asked to follow the caret, or is still owed the one position it asked for. */
    private boolean cursorMonitor, cursorOwed;
    private final Runnable imeDeferredRestartTask = this::runDeferredRestartInput;

    public WaylandImeController(WaylandImeHost host) {
        this.host = host;
        this.hwKbdObserver = new HardwareKeyboardObserver(new HardwareKeyboardObserver.Host() {
            @Override public Activity getHostActivity() { return host.getHostActivity(); }
            @Override public boolean isHostAlive() { return WaylandImeController.this.isHostAlive(); }
            @Override public void onHardwareKeyboardChanged() { syncHardwareKeyboardPolicy(hostConfig()); }
        });
    }

    @Override public Activity getHostActivity() { return host.getHostActivity(); }
    @Override public int getWinId() { return host.getImeWinId(); }
    @Override public boolean isHostAlive() {
        Activity a = host.getHostActivity();
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }
    @Override public ImeEditor getEditor() { return state.winId == getWinId() ? state.editor : null; }
    public boolean isWaylandImeEnabled() { return getEditor() != null; }
    @Override public boolean isCurrent(WaylandInputConnection conn) {
        return connection == conn && isTextEditor();
    }
    @Override public int getActiveVirtualModMask() { return host.getActiveVirtualModMask(); }
    @Override public void sendSyntheticKey(int evdev, boolean shift) {
        int wid = getWinId();
        if (wid <= 0 || evdev <= 0) return;
        int mods = (getActiveVirtualModMask() & ModifierRailLogic.MOD_MASK)
            | (shift ? ModifierRailLogic.MOD_SHIFT : 0);
        ImeEditor editor = getEditor();
        if (editor != null) {
            WaylandServer.imeKey(editor, evdev, mods, 1);
        } else if (X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
            Activity a = host.getHostActivity();
            if (a == null) return;
            X11ImeBridge.runOrdered(() -> a.runOnUiThread(() -> {
                if (isHostAlive() && getWinId() == wid && getEditor() == null) {
                    host.sendIsolatedChordNoConsume(evdev, mods);
                }
            }));
        } else {
            host.sendSyntheticKey(evdev, shift);
            return;
        }
        if (!KeybindingLogic.isModifierEvdev(evdev)) host.consumeVirtualModifiersAfterKey();
    }

    @Override public void sendPlainKeyDirect(int evdev, boolean shift) {
        host.sendPlainKey(evdev, shift);
    }

    @Override public void sendPlainKeys(int evdev, int count) {
        int wid = getWinId();
        int n = Math.min(count, 64);
        if (wid <= 0 || evdev <= 0 || n <= 0) return;
        ImeEditor editor = getEditor();
        if (editor != null) {
            WaylandServer.imeKey(editor, evdev, 0, n);
        } else if (X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
            Activity a = host.getHostActivity();
            if (a == null) return;
            X11ImeBridge.runOrdered(() -> a.runOnUiThread(() -> {
                if (isHostAlive() && getWinId() == wid && getEditor() == null) {
                    for (int i = 0; i < n; i++) host.sendPlainKey(evdev, false);
                }
            }));
        } else {
            for (int i = 0; i < n; i++) host.sendPlainKey(evdev, false);
        }
    }
    @Override public void sendManualText(String s) { textRouter.sendManualText(this, s); }
    @Override public void scheduleDeferredRestartInput(WaylandInputConnection conn) {
        if (conn == null || conn != connection || !isHostAlive()) return;
        View target = targetView();
        if (target == null || !target.isAttachedToWindow() || target.getWindowToken() == null) return;
        target.removeCallbacks(imeDeferredRestartTask);
        if (host.getActiveVirtualModMask() != 0) {
            target.postDelayed(imeDeferredRestartTask, IME_LOCKED_MOD_RESTART_DEBOUNCE_MS);
        } else {
            target.post(imeDeferredRestartTask);
        }
    }
    @Override public void onConnectionClosed(WaylandInputConnection conn) {
        if (connection != conn) return;
        cancelDeferredRestartInput();
        cursorMonitor = cursorOwed = false;
        trace("connection closed");
    }

    @Override public boolean requestCursorUpdates(WaylandInputConnection conn, int mode) {
        if (conn != connection || !host.reportsCursorAnchor()) return false;
        cursorMonitor = (mode & InputConnection.CURSOR_UPDATE_MONITOR) != 0;
        cursorOwed = (mode & InputConnection.CURSOR_UPDATE_IMMEDIATE) != 0;
        trace("cursor updates requested, mode " + mode);
        sendCursorAnchor();
        return true;
    }

    /** The target view moved on screen, so the caret did too. */
    public void onTargetMoved() { sendCursorAnchor(); }

    private void sendCursorAnchor() {
        ImeEditor editor = getEditor();
        View target = targetView();
        InputMethodManager imm = getImm();
        if (!(cursorMonitor || cursorOwed) || connection == null || editor == null || !editor.hasCursor()
                || target == null || imm == null) return;
        cursorOwed = false;
        int[] origin = new int[2];
        target.getLocationOnScreen(origin);
        Matrix toScreen = new Matrix();
        toScreen.setTranslate(origin[0], origin[1]);
        float bottom = editor.y + editor.height;
        CursorAnchorInfo.Builder info = new CursorAnchorInfo.Builder()
            .setMatrix(toScreen)
            .setSelectionRange(Math.min(surr.getCursor(), surr.getAnchor()), Math.max(surr.getCursor(), surr.getAnchor()))
            .setInsertionMarkerLocation(editor.x, editor.y, bottom, bottom, CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION);
        if (Build.VERSION.SDK_INT >= 33) {
            RectF bounds = new RectF(0, 0, target.getWidth(), target.getHeight());
            info.setEditorBoundsInfo(new EditorBoundsInfo.Builder()
                .setEditorBounds(bounds).setHandwritingBounds(bounds).build());
        }
        imm.updateCursorAnchorInfo(target, info.build());
    }

    public void onVirtualModifiersCleared() {
        if (!isHostAlive() || connection == null || !connection.hasSuppressedComposing()) return;
        if (connection.isInBatchEdit()) {
            cancelDeferredRestartInput();
            connection.markPendingRestartAfterBatch();
        } else {
            scheduleDeferredRestartInput(connection);
        }
    }

    private View targetView() { return host.getImeTargetView(); }
    private boolean hasWindowFocus() { Activity a = host.getHostActivity(); return a != null && a.hasWindowFocus(); }
    private Configuration hostConfig() { Activity a = host.getHostActivity(); return a != null ? a.getResources().getConfiguration() : null; }
    private InputMethodManager getImm() { Activity a = host.getHostActivity(); return a != null ? (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE) : null; }
    private void cancelDeferredRestartInput() {
        View target = targetView();
        if (target != null) target.removeCallbacks(imeDeferredRestartTask);
    }
    private void runDeferredRestartInput() {
        if (!isHostAlive()) return;
        View target = targetView();
        if (target == null || !target.isAttachedToWindow() || target.getWindowToken() == null) return;
        if (connection == null || !connection.hasSuppressedComposing() || connection.hasComposing()) return;
        if (connection.isInBatchEdit()) {
            connection.markPendingRestartAfterBatch();
            return;
        }
        connection.clearSuppressedComposing();
        restartInput(target);
    }
    private void restartInput(View target) {
        cancelDeferredRestartInput();
        InputMethodManager imm = getImm();
        if (imm != null && target != null) imm.restartInput(target);
    }

    public boolean isHardwareKeyboardActive() {
        return hwKbdObserver.isHardKeyboardActive(hostConfig());
    }

    public boolean isImeComposing() {
        return connection != null && connection.hasComposing();
    }

    public boolean isTextEditor() {
        return state.winId == getWinId() && state.isBound();
    }

    public InputConnection createInputConnection(View target, EditorInfo outAttrs) {
        cancelDeferredRestartInput();
        if (!isTextEditor()) {
            trace("connection refused");
            return null;
        }
        ImeEditor editor = state.editor;
        boolean x11 = editor == null && WaylandInputConnection.TextRouter.hasX11BridgeSocket(getWinId());
        WaylandInputConnection.configureEditorInfo(outAttrs, editor, x11, surr);
        if (connection == null) connection = new WaylandInputConnection(target, this, surr);
        trace("connection handed out");
        return connection;
    }

    public void commitKeyChars(String s) {
        if (getWinId() <= 0) return;
        int code = ImePolicyLogic.resolveVirtualModTextShortcut(s, getActiveVirtualModMask(), isImeComposing());
        if (code != 0) {
            sendSyntheticKey(code & 0xFF, (code & 0x100) != 0);
            return;
        }
        textRouter.commitKeyChars(this, s);
    }
    public void updateKbdButtonImeMargin(int liftPx) { if (kbdBtn != null) kbdBtn.updateImeMargin(liftPx); }
    public void clampKbdButton(boolean snapEdge) { if (kbdBtn != null) kbdBtn.clampPosition(snapEdge); }

    public void attachManualImeButton(FrameLayout root, int kbdDragSlopSq) {
        Activity act = host.getHostActivity();
        if (root == null || act == null) return;
        kbdBtn = new FloatingImeButton(act, new FloatingImeButton.Host() {
            @Override public View getRootView() { return root; }
            @Override public int getGestureInsetLeft() { return host.getImeGestureInsetLeft(); }
            @Override public int getGestureInsetRight() { return host.getImeGestureInsetRight(); }
            @Override public int getOverlayBottomInset() { return host.getImeOverlayBottomInset(); }
            @Override public void setExclusionRect(Rect rect) { host.setImeButtonExclusionRect(rect); }
            @Override public void onToggleRequested() { pressImeButton(); }
            @Override public void onMenuRequested() { showMenu(root); }
        }, kbdDragSlopSq);
        kbdBtn.attachTo(root);
    }

    private void showMenu(FrameLayout root) {
        menu.show(root, kbdBtn);
        menu.addRow(I18n.t(state.visible ? S.wayland_ime_hide : S.wayland_ime_show), this::pressImeButton);
        menu.addRow(I18n.t(S.wayland_ime_switch_method), () -> {
            InputMethodManager imm = getImm();
            if (imm != null) imm.showInputMethodPicker();
        });
    }

    public void onEditorChanged(ImeEditor editor) {
        int id = getWinId();
        if (editor != null && editor.winId != id) return;
        onActiveWindowChanged(id, editor);
    }

    public void onActiveWindowChanged(int newWinId, ImeEditor editor) {
        apply(resolve(newWinId, editor, hostConfig()));
    }

    public void onImeInsetsChanged(boolean visible) {
        if (visible == state.visible) return;
        if (visible || !hasWindowFocus()) {
            // Losing window focus also hides the panel. That says nothing about the user.
            state = state.withVisible(visible);
            syncManualImeButton();
            trace(visible ? "panel shown" : "panel hidden without window focus");
        } else {
            trace("panel closed");
            ImeState next = state.panelClosed();
            // Whoever closed it, do not open it again until something new asks for it.
            panelRequested = next.wantsPanel();
            apply(next);
        }
    }

    public void onConfigurationChanged(Configuration newConfig) {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(newConfig);
    }

    public void onWindowFocusGainedPost() {
        trace("window focus gained");
        panelRequested = state.visible;
        syncHardwareKeyboardPolicy(hostConfig());
    }

    public void onResume() {
        hwKbdObserver.register();
        syncDebugHud();
        syncHardwareKeyboardPolicy();
    }

    public void syncHardwareKeyboardPolicy() {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    private void syncHardwareKeyboardPolicy(Configuration cfg) {
        apply(resolve(getWinId(), getEditor(), cfg));
    }

    private ImeState resolve(int id, ImeEditor editor, Configuration cfg) {
        ImeState.Keyboard keys = ImeState.Keyboard.resolve(hwKbdObserver.isHardKeyboardActive(cfg),
            host.getHwKbdMode(), host.getHwKbdImeWindowMode());
        boolean x11 = id > 0 && editor == null && !WaylandServer.hasTextInput(id)
            && WaylandInputConnection.TextRouter.hasX11BridgeSocket(id);
        return state.update(id, editor, x11, keys, !WaylandServer.isWindowAutoImeDisabled(id));
    }

    public void onPause() {
        hwKbdObserver.unregister();
        cancelDeferredRestartInput();
        menu.dismiss();
        apply(state.pause());
    }

    public void onDestroy() {
        hwKbdObserver.unregister();
        cancelDeferredRestartInput();
        connection = null;
        state = applied = new ImeState();
        surr.clear();
    }

    private void syncDebugHud() {
        Activity act = host.getHostActivity();
        boolean want = InputPrefs.isImeDebugHudEnabled(act);
        if (want == (debug != null)) return;
        if (want) {
            debug = new ImeDebugHud(act);
        } else {
            debug.detach();
            debug = null;
        }
    }

    private void trace(String event) {
        if (debug == null) return;
        debug.event(event);
        showDebugState();
    }

    private void showDebugState() {
        View target = targetView();
        ImeEditor editor = getEditor();
        RectF caret = null;
        if (target != null && editor != null && editor.hasCursor()) {
            int[] at = new int[2];
            target.getLocationInWindow(at);
            caret = new RectF(editor.x, editor.y, editor.x + editor.width, editor.y + editor.height);
            caret.offset(at[0], at[1]);
        }
        debug.show(state + "\n"
            + "window focus " + (hasWindowFocus() ? "yes" : "no")
            + " | connection " + (connection == null ? "none" : connection.hasComposing() ? "composing" : "idle")
            + " | cursor updates " + (cursorMonitor ? "on" : "off")
            + " | panel requested " + (panelRequested ? "yes" : "no") + "\n"
            + "ime " + Settings.Secure.getString(host.getHostActivity().getContentResolver(),
                Settings.Secure.DEFAULT_INPUT_METHOD), caret);
    }

    /** Keep the editor and physical keyboard routing while gamepad controls cover it. */
    public void setSoftInputSuspended(boolean suspended) {
        if (softInputSuspended == suspended) return;
        softInputSuspended = suspended;
        if (suspended && state.visible) panelRequested = true;
        apply(suspended ? state.request(false) : state);
    }

    public void pressImeButton() { setManualImeVisible(!state.visible); }

    public void toggleManualIme() { setManualImeVisible(!state.wantsPanel()); }

    public void setManualImeVisible(boolean show) {
        if (softInputSuspended || !isHostAlive() || getWinId() != state.winId) return;
        trace(show ? "show requested" : "hide requested");
        // An explicit request always reaches Android, even if we believe it is already satisfied.
        panelRequested = !show;
        apply(state.request(show));
    }

    private void syncManualImeButton() {
        host.onImeButtonStateChanged(state.visible);
        if (kbdBtn == null) return;
        int id = state.winId;
        boolean hasTextInput = state.editor != null || (id > 0 && WaylandServer.hasTextInput(id));
        kbdBtn.syncState(!softInputSuspended && state.showButton(hasTextInput), state.visible,
            WaylandServer.isWindowAutoImeDisabled(id));
    }

    private void apply(ImeState next) {
        ImeState old = state;
        state = next;
        if (next.needsRestart(old)) {
            // Flush preedit only into the editor it was typed in.
            if (connection != null && next.sameEditor(old)) connection.closeConnection();
            cancelDeferredRestartInput();
            connection = null;
            cursorMonitor = cursorOwed = false;
        }
        // Compare with the locally edited copy: replaying a commit must not undo an edit in flight.
        boolean moved = next.hasNewCommit(old) && surr.update(next.editor)
            && next.editor.cause == 1;
        syncPlatform(moved);
        sendCursorAnchor();
        syncManualImeButton();
        if (debug != null) showDebugState();
    }

    /** Android ignores or misroutes IME calls from an unfocused window. Focus gain runs this again. */
    private void syncPlatform(boolean selectionMoved) {
        View target = targetView();
        if (target == null || target.getWindowToken() == null || !hasWindowFocus()) return;
        boolean show = !softInputSuspended && state.wantsPanel();
        boolean restart = state.needsRestart(applied);
        // Another view, such as a search box, may hold focus. Take it only to start typing.
        if (!target.hasFocus() && ((restart && state.isBound()) || (show && !panelRequested))) target.requestFocus();
        if (restart) {
            trace("restartInput");
            restartInput(target);
        } else if (selectionMoved && state.isBound()) updateSelection(target);
        applied = state;
        if (show == panelRequested) return;
        panelRequested = show;
        trace(show ? "show panel" : "hide panel");
        if (show) {
            showIme(target);
        } else {
            hideIme(target);
            // Its insets arrive later and must not look like the user closing the next panel.
            state = applied = state.withVisible(false);
        }
    }

    private void showIme(View target) {
        WindowInsetsController insets = Build.VERSION.SDK_INT >= 30 ? target.getWindowInsetsController() : null;
        InputMethodManager imm = getImm();
        if (insets != null) insets.show(WindowInsets.Type.ime());
        else if (imm != null) imm.showSoftInput(target, 0);
    }

    private void hideIme(View target) {
        WindowInsetsController insets = Build.VERSION.SDK_INT >= 30 ? target.getWindowInsetsController() : null;
        InputMethodManager imm = getImm();
        if (insets != null) insets.hide(WindowInsets.Type.ime());
        else if (imm != null) imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
    }

    private void updateSelection(View target) {
        if (connection != null && connection.hasSuppressedComposing()) {
            if (host.getActiveVirtualModMask() != 0 || connection.isInBatchEdit()) return;
            connection.clearSuppressedComposing();
            restartInput(target);
        } else if (connection != null && connection.hasComposing()) {
            connection.resetLocal();
            restartInput(target);
        } else {
            InputMethodManager imm = getImm();
            if (imm != null) imm.updateSelection(target, surr.getCursor(), surr.getAnchor(), -1, -1);
        }
    }
}
