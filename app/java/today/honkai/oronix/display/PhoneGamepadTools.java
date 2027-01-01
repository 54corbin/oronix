package today.honkai.oronix.display;

import static today.honkai.oronix.I18n.t;
import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import today.honkai.oronix.S;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.input.PhoneBinding;
import today.honkai.oronix.input.PhoneGamepadEditor;
import today.honkai.oronix.input.PhoneGamepadLogic;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;
import today.honkai.oronix.input.PhoneProfiles;
import today.honkai.oronix.input.PhoneProfiles.Action;
import today.honkai.oronix.input.PhoneProfiles.Scheme;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.GyroSpeedDialog;
import today.honkai.oronix.widget.UiKit;

/** The local and projected controllers share the same tools, lifecycle and draft. */
final class PhoneGamepadTools implements PhoneGamepadEditorBar.Host {
    private final Activity activity;
    private final PhoneGamepadSession session;
    private final PhoneGamepadView view;
    private final PhoneGamepadLogic pad;
    private final PhoneGamepadEditor editor;
    private final boolean writable;
    private PhoneGamepadEditorBar bar;
    private View handle;
    private UiKit.StyledDialog dialog;

    PhoneGamepadTools(Activity activity, PhoneGamepadSession session, PhoneGamepadView view,
                      PhoneGamepadLogic pad, boolean writable) {
        this.activity = activity;
        this.session = session;
        this.view = view;
        this.pad = pad;
        this.editor = pad.editor();
        this.writable = writable;
    }

    private static String presetName(Scheme s) {
        return PhoneProfileDialog.defaultName(s.gamepad(), s.minecraft());
    }

    private static String name(Scheme s) { return s.name.isEmpty() ? presetName(s) : s.name; }
    String profileName() { return name(editor.current()); }
    boolean showing() { return bar != null || dialog != null && dialog.isShowing(); }

    private void notifyUser(int message) {
        Toast.makeText(activity, t(message), Toast.LENGTH_SHORT).show();
    }

    private boolean ready() {
        if (!view.isAttachedToWindow() || session.view != view || activity.isDestroyed() || activity.isFinishing()) return false;
        if (editor.saving()) { notifyUser(S.pad_editor_saving); return false; }
        return dialog == null || !dialog.isShowing();
    }

    private void track(UiKit.StyledDialog shown) {
        // A dismiss callback can arrive after an action has already opened the next dialog.
        dialog = shown.isShowing() ? shown : null;
        if (dialog != null) shown.dialog.setOnDismissListener(ignored -> {
            if (dialog == shown) {
                dialog = null;
                view.syncGyro();
            }
        });
        view.syncGyro();
    }

    private void changed() {
        session.syncProfile();
        view.syncGyro();
        view.invalidate();
    }

    void showGyroSpeed() {
        if (!ready() || editor.active()) return;
        pad.cancel();
        track(GyroSpeedDialog.show(activity, null));
    }

    void showProfiles(FrameLayout parent, View handle) {
        if (!ready() || editor.active() || pad.window() <= 0) return;
        pad.cancel();
        PhoneProfiles profiles = editor.profiles();
        List<PhoneProfileDialog.Entry> entries = new ArrayList<>();
        for (Scheme s : profiles.schemes()) {
            entries.add(new PhoneProfileDialog.Entry(s.id, name(s), presetName(s), profiles.isDefault(s)));
        }
        long selection = editor.selectionVersion();
        String appKey = pad.appKey();
        String appLabel = pad.appLabel();
        int boundId = pad.boundProfileId();
        int unavailable = !writable ? S.pad_editor_readonly : appKey.isEmpty() ? S.pad_profile_unknown_app
            : !pad.canBindProfile() ? S.pad_profile_bindings_full : 0;
        track(PhoneProfileDialog.show(activity, entries, editor.current().id, pad.manualProfile(), appLabel, boundId,
                unavailable, editor.bindingCount(), new PhoneProfileDialog.Host() {
            private boolean current() {
                return selection == editor.selectionVersion() && appKey.equals(pad.appKey()) && pad.window() > 0;
            }

            @Override public void chooseBinding() {
                if (current() && ready() && unavailable == 0) {
                    track(PhoneProfileDialog.chooseBinding(activity, entries, appLabel, boundId, this::bind));
                }
            }
            @Override public void bind(int id) {
                if (!current() || !ready() || unavailable != 0) return;
                boolean started = editor.bindProfile(appKey, id, success -> {
                    // Applying a binding can itself advance selectionVersion, including on a new window.
                    if (!ready()) return;
                    if (success) changed();
                    if (!appKey.equals(pad.appKey())) return;
                    notifyUser(!success ? S.pad_editor_failed : id == 0 ? S.pad_profile_unbound : S.pad_profile_bound);
                });
                if (!started) notifyUser(S.pad_editor_failed);
            }

            @Override public void select(int id) {
                if (current() && ready() && pad.selectProfile(id)) changed();
            }
            @Override public void copy() {
                if (current()) start(parent, handle, editor::beginCopy, true);
            }
            @Override public void blank(boolean gamepad) {
                if (current()) start(parent, handle, () -> editor.beginBlank(gamepad), true);
            }
            @Override public void setDefault() {
                if (current() && ready()) editor.makeDefault(PhoneGamepadTools.this::saved);
            }
            @Override public void delete() {
                if (current() && ready()) editor.delete(PhoneGamepadTools.this::saved);
            }
        }));
    }

    void edit(FrameLayout parent, View handle) {
        start(parent, handle, editor::begin, editor.current().id < 0);
    }

    private void start(FrameLayout parent, View handle, Runnable begin, boolean create) {
        if (!ready() || editor.active()) return;
        if (!writable) { notifyUser(S.pad_editor_readonly); return; }
        if (create && !editor.profiles().canAdd()) { notifyUser(S.pad_editor_profiles_full); return; }
        begin.run();
        this.handle = handle;
        bar = new PhoneGamepadEditorBar(activity, this);
        // The same gesture plane stays below the handle and above the application during editing.
        parent.addView(bar, parent.indexOfChild(handle) + 1, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        handle.setVisibility(View.GONE);
        view.syncGyro();
        session.editingChanged(true);
        sync();
    }

    void sync() {
        if (bar == null) return;
        Pad p = editor.selected();
        bar.sync(view.controlName(p), p != null && p.binding() != null, editor.size(), editor.opacity(p));
        view.invalidate();
    }

    boolean close() {
        boolean showing = dialog != null && dialog.isShowing();
        if (showing) dialog.dismiss();
        dialog = null;
        if (bar == null) {
            view.syncGyro();
            return showing;
        }
        if (editor.active()) {
            editor.cancel();
            session.syncProfile();
        }
        if (bar.getParent() instanceof FrameLayout) ((FrameLayout) bar.getParent()).removeView(bar);
        bar = null;
        handle.setVisibility(View.VISIBLE);
        handle = null;
        session.editingChanged(false);
        view.syncGyro();
        view.invalidate();
        return true;
    }

    private void saved(boolean success) {
        if (session.view != view || !view.isAttachedToWindow()) return;
        if (success) {
            if (!editor.active() && bar != null) close();
            changed();
            notifyUser(S.pad_editor_saved);
        } else {
            sync();
            notifyUser(S.pad_editor_failed);
        }
    }

    @Override public void onFinish(boolean save) {
        if (!ready() || bar == null) return;
        if (!save || (editor.scheme().id < 0 && editor.unchanged())) { close(); return; }
        Scheme draft = editor.scheme();
        String suggestion = editor.suggestName(presetName(draft));
        boolean asDefault = draft.id != 0 && editor.profiles().isDefault(draft);
        track(PhoneProfileDialog.save(activity, suggestion, asDefault,
            (name, primary) -> editor.save(name, primary, this::saved)));
    }

    @Override public void onSize(int percent) { editor.setSize(percent); view.invalidate(); }
    @Override public void onOpacity(int percent) { editor.setOpacity(percent); view.invalidate(); }
    @Override public void onNext() { editor.next(); sync(); }
    @Override public void onReset() { editor.reset(false); sync(); }
    @Override public void onResetAll() { editor.reset(true); sync(); }
    @Override public void onFront() { editor.front(); sync(); }
    @Override public void onDelete() { editor.remove(); sync(); }
    @Override public void onCopy() {
        if (!editor.duplicate()) { notifyUser(S.pad_editor_full); return; }
        if (editor.overlap()) notifyUser(S.pad_editor_overlap);
        sync();
    }

    @Override public void onButton(boolean add) {
        if (!ready() || !editor.active()) return;
        if (add && !editor.canAdd()) { notifyUser(S.pad_editor_full); return; }
        Pad p = add ? null : editor.selected();
        if (!add && (p == null || p.binding() == null)) return;
        String id = add ? null : p.id;
        PhoneBinding binding = add ? (pad.gamepad() ? PhoneBinding.options(true).get(0)
            : PhoneBinding.key(KeybindingLogic.EVDEV_SPACE, 0)) : p.binding();
        List<PhoneButtonDialog.Action> actions = new ArrayList<>();
        for (Action a : editor.scheme().actions()) {
            actions.add(new PhoneButtonDialog.Action(a.id, a.name, a.binding,
                editor.users(a.id, id, false), editor.users(a.id, id, true)));
        }
        track(PhoneButtonDialog.show(activity, pad.gamepad(), add ? "" : p.label(), add ? pad.gamepad() : p.hold(),
            binding, add ? null : p.actionId(), actions, (label, hold, output, link, create) -> {
                if (!editor.button(id, label, hold, output, link, create)) {
                    notifyUser(S.pad_editor_invalid);
                    return false;
                }
                if (add && editor.overlap()) notifyUser(S.pad_editor_overlap);
                sync();
                return true;
            }));
    }

    @Override public void onMore() {
        if (!ready() || !editor.active()) return;
        UiKit.Palette p = new UiKit.Palette(UiKit.isDark(activity));
        UiKit.StyledDialog dialog = UiKit.detailDialog(activity, p, t(S.pad_editor_controls), .61f);
        FormBuilder.CardBuilder commands = dialog.addActionCard(p, 0);
        if (editor.scheme().preset == PhoneGamepadEditor.Profile.KEYBOARD) {
            commands.action(t(pad.hasLook() ? S.pad_editor_look_on : S.pad_editor_look_off), null, false,
                () -> { editor.toggleLook(); sync(); });
        }
        commands.action(t(S.pad_editor_actions), null, false, () -> actions(p));
        FormBuilder.CardBuilder missing = null;
        for (Control c : Control.values()) {
            if (!editor.canRestore(c)) continue;
            if (missing == null) {
                dialog.body().addView(UiKit.sectionHeader(activity, p, t(S.pad_editor_add_control)));
                missing = dialog.addActionCard(p, 0);
            }
            missing.action(view.anchorName(c), null, false, () -> { editor.restore(c); sync(); });
        }
        if (pad.count() > 0) {
            dialog.body().addView(UiKit.sectionHeader(activity, p, t(S.pad_editor_controls)));
            FormBuilder.CardBuilder controls = dialog.addActionCard(p, 0);
            for (int i = pad.count() - 1; i >= 0; i--) {
                Pad item = pad.at(i);
                String detail = item.binding() == null ? null : item.binding().label() + " · "
                    + t(item.hold() ? S.pad_button_hold : S.pad_button_tap);
                controls.option((i + 1) + ". " + view.controlName(item), detail, editor.selected() == item,
                    () -> { editor.select(item.id); sync(); });
            }
        }
        dialog.addCloseAction(p);
        dialog.show();
        track(dialog);
    }

    private void actions(UiKit.Palette p) {
        if (!ready() || !editor.active()) return;
        UiKit.StyledDialog dialog = UiKit.detailDialog(activity, p, t(S.pad_editor_actions), .55f);
        if (editor.scheme().actions().isEmpty()) dialog.addInfoText(p, t(S.pad_editor_empty));
        else {
            FormBuilder.CardBuilder list = dialog.addActionCard(p, 0);
            for (Action a : editor.scheme().actions()) {
                int count = editor.users(a.id, null, false);
                list.action(a.name, t(S.pad_editor_action_users, a.binding.label(), count), false, () -> {
                    if (!ready() || !editor.active()) return;
                    track(UiKit.styledConfirmDialog(activity, p, t(S.common_delete),
                        t(S.pad_editor_detach, a.name, count), t(S.common_delete), true,
                        () -> { editor.unlinkAction(a.id); sync(); }));
                });
            }
        }
        dialog.addCloseAction(p);
        dialog.show();
        track(dialog);
    }
}
