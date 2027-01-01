package today.honkai.oronix.display;

import android.app.Activity;
import android.text.InputFilter;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.IntConsumer;

import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.widget.FormBuilder;
import today.honkai.oronix.widget.UiKit;

final class PhoneProfileDialog {
    private PhoneProfileDialog() {}

    static final class Entry {
        final int id;
        final String name, preset;
        final boolean isDefault;

        Entry(int id, String name, String preset, boolean isDefault) {
            this.id = id;
            this.name = name;
            this.preset = preset;
            this.isDefault = isDefault;
        }

        int section() {
            if (id < 0) return S.pad_profile_builtin;
            return isDefault ? S.pad_profile_pinned : S.pad_profile_personal;
        }
    }

    interface Host {
        void chooseBinding();
        void bind(int id);
        void select(int id);
        void copy();
        void blank(boolean gamepad);
        void setDefault();
        void delete();
    }

    static String defaultName(boolean gamepad, boolean minecraft) {
        return I18n.t(gamepad ? S.pad_profile_standard : minecraft ? S.ext_minecraft : S.pad_profile_keyboard);
    }

    static UiKit.StyledDialog show(Activity activity, List<Entry> entries, int selectedId, boolean manual,
                                    String appLabel, int boundId, int unavailable, int bindingCount, Host host) {
        UiKit.Palette p = new UiKit.Palette(UiKit.isDark(activity));
        UiKit.StyledDialog dialog = UiKit.detailDialog(activity, p, I18n.t(S.pad_profile_title), 0.52f);
        String summary = appLabel;
        for (Entry entry : entries) {
            if (entry.id == boundId) summary = I18n.t(S.pad_profile_bound_to, appLabel, entry.name);
        }
        FormBuilder.CardBuilder binding = dialog.addActionCard(p, 0);
        binding.action(I18n.t(boundId == 0 ? S.pad_profile_bind : S.pad_profile_change_binding),
            summary, false, unavailable == 0 ? host::chooseBinding : null);
        if (manual) binding.action(I18n.t(S.pad_profile_auto), null, false, () -> host.select(0));
        if (boundId != 0 && unavailable == 0) {
            binding.action(I18n.t(S.pad_profile_unbind), null, true, () -> host.bind(0));
        }
        if (unavailable != 0) dialog.addInfoText(p, I18n.t(unavailable));
        dialog.addInfoText(p, I18n.t(S.pad_profile_temporary));
        Entry active = addGroups(activity, p, dialog, entries, selectedId, host::select);
        if (unavailable != S.pad_editor_readonly) addManagement(activity, p, dialog, active, bindingCount, host);
        dialog.addCloseAction(p);
        dialog.show();
        return dialog;
    }

    static UiKit.StyledDialog chooseBinding(Activity activity, List<Entry> entries, String appLabel,
                                             int boundId, IntConsumer bind) {
        UiKit.Palette p = new UiKit.Palette(UiKit.isDark(activity));
        UiKit.StyledDialog dialog = UiKit.detailDialog(activity, p, I18n.t(S.pad_profile_bind), 0.52f);
        dialog.addInfoText(p, I18n.t(S.pad_profile_choose_binding, appLabel));
        addGroups(activity, p, dialog, entries, boundId, bind);
        dialog.addCancelAction(p);
        dialog.show();
        return dialog;
    }

    private static Entry addGroups(Activity activity, UiKit.Palette p, UiKit.StyledDialog dialog,
                                   List<Entry> entries, int selectedId, IntConsumer select) {
        Entry active = null;
        // Keyboard profiles have no title detector. Make their default just as easy to reach.
        for (int section : new int[] {S.pad_profile_pinned, S.pad_profile_builtin, S.pad_profile_personal}) {
            FormBuilder.CardBuilder group = null;
            for (Entry entry : entries) {
                if (entry.section() != section) continue;
                if (group == null) {
                    dialog.body().addView(UiKit.sectionHeader(activity, p, I18n.t(section)));
                    group = dialog.addActionCard(p, 0);
                }
                boolean selected = entry.id == selectedId;
                if (selected) active = entry;
                View marker = entry.isDefault ? UiKit.pill(activity, I18n.t(S.pad_profile_default),
                    p.accentSoft, p.accentText, 0, 24, 12f, 12f) : null;
                group.option(entry.name, entry.id < 0 ? null : entry.preset, selected, marker,
                    () -> select.accept(entry.id));
            }
        }
        return active;
    }

    private static void addManagement(Activity activity, UiKit.Palette p, UiKit.StyledDialog dialog,
                                      Entry active, int bindingCount, Host host) {
        dialog.body().addView(UiKit.sectionHeader(activity, p, I18n.t(S.pad_profile_create)));
        FormBuilder.CardBuilder actions = dialog.addActionCard(p, 0);
        if (active != null) actions.action(I18n.t(S.pad_profile_copy), active.name, false, host::copy);
        actions.action(I18n.t(S.pad_profile_blank_keyboard), null, false, () -> host.blank(false));
        actions.action(I18n.t(S.pad_profile_blank_standard), null, false, () -> host.blank(true));
        if (active != null && !active.isDefault) {
            int label = active.id < 0 ? S.pad_profile_restore : S.pad_profile_set_default;
            dialog.addActionCard(p, 10).action(I18n.t(label), active.name, false, host::setDefault);
        }
        if (active != null && active.id > 0) addDelete(activity, p, dialog, active.name, bindingCount, host);
    }

    // Replace the contents, not the window: the host can always dismiss the same dialog.
    private static void addDelete(Activity activity, UiKit.Palette p, UiKit.StyledDialog dialog,
                                  String name, int bindingCount, Host host) {
        LinearLayout body = dialog.body();
        String message = I18n.t(S.pad_profile_confirm_delete, name);
        if (bindingCount > 0) message += "\n" + I18n.t(S.pad_profile_delete_bindings, bindingCount);
        TextView question = UiKit.text(activity, message, 15f, p.textPrimary, UiKit.SANS);
        question.setVisibility(View.GONE);
        body.addView(question);
        LinearLayout confirm = dialog.addDangerAction(p, I18n.t(S.common_delete), () -> {
            dialog.dismiss();
            host.delete();
        });
        confirm.setVisibility(View.GONE);
        LinearLayout delete = UiKit.tonalButton(activity, I18n.t(S.pad_profile_delete), 0,
            p.dangerSoft, p.danger, p.surfacePressed);
        dialog.addBodyView(delete, 12, 0);
        delete.setOnClickListener(v -> {
            for (int i = 0; i < body.getChildCount(); i++) body.getChildAt(i).setVisibility(View.GONE);
            question.setVisibility(View.VISIBLE);
            confirm.setVisibility(View.VISIBLE);
            dialog.setTitle(I18n.t(S.pad_profile_delete));
        });
    }

    static UiKit.StyledDialog save(Activity activity, String initialName, boolean asDefault,
                                   BiPredicate<String, Boolean> confirm) {
        UiKit.Palette p = new UiKit.Palette(UiKit.isDark(activity));
        UiKit.StyledDialog dialog = UiKit.detailDialog(activity, p, I18n.t(S.pad_profile_save), 0.48f);
        UiKit.InputField field = UiKit.inputField(activity, p, I18n.t(S.pad_profile_name), null, "", false);
        field.edit.setFilters(new InputFilter[] {new InputFilter.LengthFilter(32)});
        field.edit.setText(initialName);
        field.edit.setSelectAllOnFocus(true);
        field.edit.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_DONE);
        dialog.addBodyView(field.root, 0, 8);
        CheckBox useDefault = new CheckBox(activity);
        useDefault.setTextColor(p.textPrimary);
        useDefault.setText(I18n.t(S.pad_profile_set_default));
        useDefault.setChecked(asDefault);
        dialog.addBodyView(useDefault, 0, 0);
        if (asDefault) dialog.addInfoText(p, I18n.t(S.pad_profile_unset));
        dialog.addCancelAction(p);
        dialog.addPrimaryAction(p, I18n.t(S.common_save), () -> {
            String name = field.getText().trim();
            if (name.isEmpty()) field.setError(I18n.t(S.pad_profile_required));
            else if (!confirm.test(name, useDefault.isChecked())) field.setError(I18n.t(S.pad_profile_conflict));
            else dialog.dismiss();
        });
        dialog.show();
        return dialog;
    }
}
