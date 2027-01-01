package today.honkai.oronix.display;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.input.PhoneProfileStore;
import today.honkai.oronix.ui.SettingsSectionActivity;

/** Main-thread owner of a pending or attached phone pad. Closing its slot cancels queued callbacks. */
public abstract class PhoneGamepadSession {
    public enum Mode { TOUCHPAD, OVERLAY }

    final Mode mode;
    private GamepadServer.PhonePad slot;
    PhoneGamepadView view;
    private PhoneGamepadOverlay overlay;

    protected PhoneGamepadSession(Mode mode) { this.mode = mode; }

    protected abstract boolean canAttach();
    protected abstract void attach(View controls);
    protected abstract void detached();
    protected void editingChanged(boolean editing) {}
    protected void profileChanged(String name) {}
    protected void modifiers(int winId, int mask) { WaylandServer.setVirtualModifiers(winId, mask); }

    public final void toggle(Activity activity, int winId) {
        if (close() || !canAttach()) return;
        if (!PrefsStore.isGamepadEnabled(activity)) {
            Toast.makeText(activity, I18n.t(S.ext_gamepad_disabled), Toast.LENGTH_SHORT).show();
            activity.startActivity(SettingsSectionActivity.intent(activity, SettingsSectionActivity.SECTION_GAMEPAD));
            return;
        }
        if (winId <= 0 && !GamepadServer.isRunning()) {
            Toast.makeText(activity, I18n.t(S.ext_empty_sub), Toast.LENGTH_LONG).show();
            return;
        }
        slot = GamepadServer.openPhonePad(ready -> onReady(activity, ready));
    }

    private void onReady(Activity activity, boolean ready) {
        if (slot == null) return;
        if (!ready || !canAttach()) {
            // Losing an already attached slot (another window took over, bridge off) is normal.
            boolean failed = view == null && canAttach() && activity.hasWindowFocus();
            close();
            if (failed) Toast.makeText(activity, I18n.t(S.ext_gamepad_failed), Toast.LENGTH_LONG).show();
            return;
        }
        GamepadServer.PhonePad owner = slot;
        PhoneProfileStore.load(activity, store -> {
            if (slot != owner) return;
            if (!canAttach()) { close(); return; }
            create(activity, store);
        });
    }

    private void create(Activity activity, PhoneProfileStore store) {
        try {
            // Build before changing the UI or suspending the touchpad IME.
            PhoneGamepadView pad = new PhoneGamepadView(activity, slot, store, this);
            if (mode == Mode.OVERLAY) overlay = new PhoneGamepadOverlay(pad);
            view = pad;
            attach(overlay != null ? overlay : view);
            if (!store.writable()) Toast.makeText(activity, I18n.t(S.pad_editor_readonly), Toast.LENGTH_LONG).show();
        } catch (RuntimeException | LinkageError failure) {
            String stage = view == null ? "create" : "attach";
            close();
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gamepad",
                "Phone gamepad " + stage + " failed: " + failure.getClass().getName());
            Toast.makeText(activity, I18n.t(S.ext_gamepad_init_failed), Toast.LENGTH_LONG).show();
        }
    }

    public final void setTarget(int winId, String title, boolean focused) {
        if (view == null) return;
        view.setTarget(winId, title, focused);
        if (overlay != null) overlay.syncTarget(winId);
        syncProfile();
    }

    final void syncProfile() {
        if (view == null) return;
        String name = view.profileName();
        if (overlay != null) overlay.syncProfile(name);
        else profileChanged(name);
    }

    public final boolean dismissTools() {
        if (view != null && view.cancelEditing()) return true;
        return overlay != null && overlay.collapse();
    }

    public final void cancelTouches() {
        if (view != null) view.cancelTouches();
    }

    public final boolean close() {
        if (slot == null) return false;
        if (view != null) {
            view.cancelEditing();
            // Release through the old route without loading a different layout on close.
            view.cancelTouches();
        }
        slot.close();
        slot = null;
        if (view != null) {
            View controls = overlay != null ? overlay : view;
            if (controls.getParent() instanceof ViewGroup) ((ViewGroup) controls.getParent()).removeView(controls);
            overlay = null;
            view = null;
            detached();
        }
        return true;
    }
}
