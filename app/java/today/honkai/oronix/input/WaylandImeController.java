package today.honkai.oronix.input;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.x11.X11ImeBridge;

/** Applies IME session transitions to the Android target view and input connection. */
public final class WaylandImeController implements WaylandInputConnection.Host {
    private static final long IME_LOCKED_MOD_RESTART_DEBOUNCE_MS = 250L;

    private final WaylandImeHost host;
    private final WaylandInputConnection.SurroundingState surr = new WaylandInputConnection.SurroundingState();
    private final WaylandInputConnection.TextRouter textRouter = new WaylandInputConnection.TextRouter();
    private final HardwareKeyboardObserver hwKbdObserver;
    private FloatingImeButton kbdBtn;
    private WaylandInputConnection activeIc;

    private ImeSession session = new ImeSession();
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
    @Override public ImeEditor getEditor() { return session.winId == getWinId() ? session.editor : null; }
    public boolean isWaylandImeEnabled() { return getEditor() != null; }
    @Override public boolean isCurrent(WaylandInputConnection conn) {
        return activeIc == conn && isTextEditor();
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
        if (conn == null || conn != activeIc || !isHostAlive()) return;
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
        if (activeIc == conn) {
            cancelDeferredRestartInput();
            activeIc = null;
        }
    }

    public void onVirtualModifiersCleared() {
        if (!isHostAlive() || activeIc == null || !activeIc.hasSuppressedComposing()) return;
        if (activeIc.isInBatchEdit()) {
            cancelDeferredRestartInput();
            activeIc.markPendingRestartAfterBatch();
        } else {
            scheduleDeferredRestartInput(activeIc);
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
        if (activeIc == null || !activeIc.hasSuppressedComposing() || activeIc.hasComposing()) return;
        if (activeIc.isInBatchEdit()) {
            activeIc.markPendingRestartAfterBatch();
            return;
        }
        activeIc.clearSuppressedComposing();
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
        return activeIc != null && activeIc.hasComposing();
    }

    public boolean isTextEditor() {
        return session.winId == getWinId() && session.isBound();
    }

    public InputConnection createInputConnection(View target, EditorInfo outAttrs) {
        cancelDeferredRestartInput();
        if (!isTextEditor()) return null;
        ImeEditor editor = session.editor;
        boolean x11 = editor == null && WaylandInputConnection.TextRouter.hasX11BridgeSocket(getWinId());
        WaylandInputConnection.configureEditorInfo(outAttrs, editor, x11, surr);
        activeIc = new WaylandInputConnection(target, this, surr);
        return activeIc;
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
        }, kbdDragSlopSq);
        kbdBtn.attachTo(root);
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
        observePanel(session.insets(visible));
    }

    private void observePanel(ImeSession next) {
        if (next == session) return;
        if (install(next)) restartInput(targetView());
        syncManualImeButton();
    }

    public void onConfigurationChanged(Configuration newConfig) {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(newConfig);
    }

    public void onWindowFocusGainedPost() {
        ImeSession next = resolve(getWinId(), getEditor(), hostConfig());
        // A binding selected before the target was attached may have no connection yet.
        if (next.isBound() && activeIc == null && !next.needsRestart(session) && !next.needsShow()) {
            restartInput(targetView());
        }
        apply(next);
    }

    public void onResume() {
        hwKbdObserver.register();
        syncHardwareKeyboardPolicy();
    }

    public void syncHardwareKeyboardPolicy() {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    private void syncHardwareKeyboardPolicy(Configuration cfg) {
        apply(resolve(getWinId(), getEditor(), cfg));
    }

    private ImeSession resolve(int id, ImeEditor editor, Configuration cfg) {
        ImeSession.Keyboard keys = ImeSession.Keyboard.resolve(hwKbdObserver.isHardKeyboardActive(cfg),
            host.getHwKbdMode(), host.getHwKbdImeWindowMode());
        boolean x11 = id > 0 && editor == null && keys != ImeSession.Keyboard.TOUCH
            && keys != ImeSession.Keyboard.DIRECT && !WaylandServer.hasTextInput(id)
            && WaylandInputConnection.TextRouter.hasX11BridgeSocket(id);
        return session.update(id, editor, keys, id > 0 && WaylandServer.isWindowAutoImeDisabled(id), x11);
    }

    public void onPause() {
        hwKbdObserver.unregister();
        cancelDeferredRestartInput();
        apply(session.pause());
    }

    public void onDestroy() {
        hwKbdObserver.unregister();
        cancelDeferredRestartInput();
        activeIc = null;
        session = new ImeSession();
        surr.clear();
    }

    public void pressImeButton() {
        if (isHostAlive() && getWinId() == session.winId) apply(session.pressButton());
    }

    public void toggleManualIme() {
        setManualImeVisible(!session.isActive());
    }

    public void setManualImeVisible(boolean show) {
        if (!isHostAlive() || getWinId() != session.winId) return;
        ImeSession next = session.manualVisibility(show);
        if (next != session) apply(next);
    }

    private void syncManualImeButton() {
        host.onImeButtonStateChanged(session.isVisible());
        if (kbdBtn == null) return;
        int id = session.winId;
        boolean disabled = id > 0 && WaylandServer.isWindowAutoImeDisabled(id);
        boolean hasTextInput = session.editor != null || (id > 0 && WaylandServer.hasTextInput(id));
        kbdBtn.syncState(session.showButton(disabled, hasTextInput), session.isVisible(), disabled);
    }

    private boolean install(ImeSession next) {
        boolean restart = next.needsRestart(session);
        if (restart) {
            cancelDeferredRestartInput();
            // Only flush preedit into its original editor. Retire all other connections immediately.
            if (activeIc != null && next.sameEditor(session)) activeIc.closeConnection();
            activeIc = null;
        }
        session = next;
        return restart;
    }

    private void apply(ImeSession next) {
        ImeSession old = session;
        boolean restart = install(next);
        // Compare each committed text state with the locally edited copy. Panning
        // or replaying the same commit must not overwrite an in-flight edit.
        boolean changed = next.hasNewCommit(old) && surr.update(next.editor);

        View target = targetView();
        if (target != null && target.getWindowToken() != null) {
            if (next.needsHide(old)) {
                InputMethodManager imm = getImm();
                if (imm != null) imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
            }
            boolean focused = hasWindowFocus();
            if (focused && !target.hasFocus() && (next.needsShow()
                    || (restart && next.isBound() && isHardwareKeyboardActive()))) {
                target.requestFocus();
            }
            if (restart || (next.needsShow() && focused && activeIc == null)) {
                restartInput(target);
            } else if (changed && next.isBound() && next.editor.cause == 1) {
                updateSelection(target);
            }
            if (session == next && next.needsShow() && focused) {
                session = next.showRequested();
                if (!showIme(target)) observePanel(session.showRejected());
            }
        }
        syncManualImeButton();
    }

    private boolean showIme(View target) {
        InputMethodManager imm = getImm();
        if (imm != null && imm.showSoftInput(target, 0)) return true;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = target.getWindowInsetsController();
            if (controller != null) {
                controller.show(WindowInsets.Type.ime());
                return true;
            }
        }
        return false;
    }

    private void updateSelection(View target) {
        if (activeIc != null && activeIc.hasSuppressedComposing()) {
            if (host.getActiveVirtualModMask() != 0 || activeIc.isInBatchEdit()) return;
            activeIc.clearSuppressedComposing();
            restartInput(target);
        } else if (activeIc != null && activeIc.hasComposing()) {
            activeIc.resetLocal();
            restartInput(target);
        } else {
            InputMethodManager imm = getImm();
            if (imm != null) imm.updateSelection(target, surr.getCursor(), surr.getAnchor(), -1, -1);
        }
    }
}
