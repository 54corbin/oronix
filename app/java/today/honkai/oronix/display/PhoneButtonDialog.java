package today.honkai.oronix.display;

import static today.honkai.oronix.I18n.t;
import static today.honkai.oronix.widget.UiKit.dp;

import android.app.Activity;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.BooleanSupplier;
import today.honkai.oronix.S;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.input.PhoneBinding;
import today.honkai.oronix.widget.UiKit;

/** Window-local draft. Only a confirmed edit crosses into the layout editor. */
final class PhoneButtonDialog {
    private static final int[] MODIFIERS = {KeybindingLogic.MOD_CTRL, KeybindingLogic.MOD_ALT,
        KeybindingLogic.MOD_SHIFT, KeybindingLogic.MOD_SUPER};

    static final class Action {
        final String id, name;
        final PhoneBinding binding;
        final int users, holders; // Other buttons only.

        Action(String id, String name, PhoneBinding binding, int users, int holders) {
            this.id = id;
            this.name = name;
            this.binding = binding;
            this.users = users;
            this.holders = holders;
        }
    }

    interface Save {
        boolean apply(String label, boolean hold, PhoneBinding binding, String actionId, String newActionName);
    }

    static UiKit.StyledDialog show(Activity activity, boolean gamepad, String label, boolean hold,
            PhoneBinding binding, String actionId, List<Action> actions, Save save) {
        PhoneButtonDialog editor = new PhoneButtonDialog(activity, gamepad, label, hold,
            binding, actionId, actions, save);
        editor.dialog.show();
        return editor.dialog;
    }

    private enum Mode { DIRECT, LINK, CREATE }
    private enum Group {
        LETTERS(S.pad_button_letters), NUMBERS(S.pad_button_numbers), OTHER(S.pad_button_other),
        MODIFIER(S.pad_button_modifier), MOUSE(S.pad_button_mouse), PAD(0);

        final int title;
        Group(int title) { this.title = title; }

        static Group of(PhoneBinding key) {
            switch (key.kind) {
                case PAD: return PAD;
                case MODIFIER: return MODIFIER;
                case MOUSE: case WHEEL: return MOUSE;
                default:
                    // Classify unmodified labels, not persisted or Android key codes.
                    String label = key.modifiers == 0 ? key.label() : PhoneBinding.key(key.code, 0).label();
                    if (label.matches("[a-zA-Z]")) return LETTERS;
                    if (label.matches("[0-9]|F[0-9]+")) return NUMBERS;
                    return OTHER;
            }
        }
    }

    private final Activity activity;
    private final UiKit.Palette colors;
    private final UiKit.StyledDialog dialog;
    private final LinearLayout body;
    private final List<Runnable> renderers = new ArrayList<>();
    private PhoneBinding binding;
    private Group group;
    private Mode mode;
    private Action linked;
    private boolean hold;
    private boolean previewing;

    private PhoneButtonDialog(Activity activity, boolean gamepad, String label, boolean hold,
            PhoneBinding binding, String actionId, List<Action> actions, Save save) {
        this.activity = activity;
        this.binding = binding;
        this.hold = hold;
        group = Group.of(binding);
        mode = actionId == null ? Mode.DIRECT : Mode.LINK;
        colors = new UiKit.Palette(UiKit.isDark(activity));
        body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setFocusableInTouchMode(true);
        body.requestFocus();
        ScrollView scroll = UiKit.cappedScrollView(activity, .72f);
        scroll.addView(body);
        dialog = UiKit.styledDialog(activity, colors, null, scroll);
        // Let the scroll host shrink before the confirmation row when the IME opens.
        ((LinearLayout.LayoutParams) dialog.body().getLayoutParams()).weight = 1;
        UiKit.InputField caption = field(S.pad_button_label, label);
        renderers.add(() -> caption.edit.setHint(this.binding.label()));
        buildActions(gamepad, actionId, actions);
        UiKit.InputField name = field(S.pad_button_name, "");
        visible(name.root, () -> mode == Mode.CREATE);
        buildTriggers();
        buildPicker(gamepad);
        dialog.addCancelAction(colors);
        LinearLayout ok = dialog.addPrimaryAction(colors, t(S.common_ok), () -> {
            if (!dialog.isShowing() || !valid(name)) return;
            if (save.apply(caption.getTrimmed(), this.hold, this.binding,
                    linked == null ? null : linked.id, mode == Mode.CREATE ? name.getTrimmed() : null)) {
                dialog.dismiss();
            }
        });
        renderers.add(() -> enable(ok, valid(name)));
        UiKit.watchText(name.edit, text -> enable(ok, valid(name)));
        refresh();
    }

    private void buildPicker(boolean gamepad) {
        LinkedHashMap<Group, List<PhoneBinding>> pages = new LinkedHashMap<>();
        for (PhoneBinding option : PhoneBinding.options(gamepad)) {
            pages.computeIfAbsent(Group.of(option), unused -> new ArrayList<>()).add(option);
        }
        UiKit.FlowLayout tabs = row();
        tabs.setVisibility(gamepad ? View.GONE : View.VISIBLE);
        if (!gamepad) {
            visible(note(S.pad_button_mouse_hint), () -> group == Group.MOUSE);
            TextView hint = note(S.pad_button_combo);
            UiKit.FlowLayout modifiers = row();
            visible(hint, this::showCombo);
            visible(modifiers, this::showCombo);
            for (int mask : MODIFIERS) {
                chip(modifiers, PhoneBinding.modifier(mask).label(), () -> (binding.modifiers & mask) != 0,
                    () -> binding = PhoneBinding.key(binding.code, binding.modifiers ^ mask));
            }
        }
        for (Group page : pages.keySet()) {
            UiKit.FlowLayout keys = row();
            for (PhoneBinding option : pages.get(page)) {
                boolean key = option.kind == PhoneBinding.Kind.KEY;
                chip(keys, option.label(), () -> key
                        ? binding.kind == option.kind && binding.code == option.code : option.equals(binding),
                    () -> binding = key ? PhoneBinding.key(option.code, binding.modifiers) : option);
            }
            visible(keys, () -> group == page);
            if (page != Group.PAD) {
                chip(tabs, t(page.title), () -> group == page, () -> group = page);
            }
        }
    }

    private boolean showCombo() {
        return binding.kind == PhoneBinding.Kind.KEY && group != Group.MOUSE && group != Group.MODIFIER;
    }

    private UiKit.InputField field(int title, String initial) {
        UiKit.InputField field = UiKit.inputField(activity, colors, t(title), null, null, false);
        field.edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(20)});
        field.edit.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.edit.setText(initial);
        body.addView(field.root, UiKit.lpMatchWrap(activity, 4, 0));
        return field;
    }

    private UiKit.FlowLayout row() {
        UiKit.FlowLayout row = UiKit.flowRow(activity, 5, 5);
        body.addView(row, UiKit.lpMatchWrap(activity, 8, 0));
        return row;
    }

    private TextView note(int message) {
        TextView text = UiKit.text(activity, t(message), 13, colors.textSecondary, UiKit.SANS);
        body.addView(text, UiKit.lpMatchWrap(activity, 8, 0));
        return text;
    }

    private TextView chip(UiKit.FlowLayout row, String label, BooleanSupplier selected, Runnable click) {
        TextView button = UiKit.text(activity, label, 14, colors.textPrimary, UiKit.SANS_MED);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(dp(activity, 48));
        button.setMinHeight(dp(activity, 48));
        button.setPadding(dp(activity, 10), dp(activity, 5), dp(activity, 10), dp(activity, 5));
        button.setFocusable(true);
        button.setOnClickListener(v -> {
            click.run();
            refresh();
        });
        renderers.add(() -> {
            boolean on = selected.getAsBoolean();
            if (button.getBackground() != null && button.isSelected() == on) return;
            button.setSelected(on);
            button.setTextColor(on ? colors.accentText : colors.textPrimary);
            button.setBackground(UiKit.rippleRound(activity, on ? colors.accentSoft : colors.surfaceMuted,
                on ? colors.accentPressed : colors.surfacePressed, 12));
        });
        row.addView(button);
        return button;
    }

    private void visible(View view, BooleanSupplier shown) {
        renderers.add(() -> view.setVisibility(shown.getAsBoolean() ? View.VISIBLE : View.GONE));
    }

    private static void enable(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : .45f);
    }

    private void refresh() {
        if (!binding.allowsHold()) hold = false;
        dialog.setTitle(linked != null && !linked.binding.equals(binding)
            ? t(S.pad_button_affected, binding.label(), linked.users + 1)
            : t(S.pad_button_title, binding.label()));
        for (Runnable render : renderers) render.run();
    }

    private void buildActions(boolean gamepad, String actionId, List<Action> actions) {
        UiKit.FlowLayout modes = row();
        chip(modes, t(S.pad_button_direct), () -> mode == Mode.DIRECT, () -> {
            mode = Mode.DIRECT;
            linked = null; // Keep the current (possibly edited) immutable binding.
        });
        TextView link = chip(modes, t(S.pad_button_link), () -> mode == Mode.LINK, () -> mode = Mode.LINK);
        chip(modes, t(S.pad_button_create), () -> mode == Mode.CREATE, () -> {
            mode = Mode.CREATE;
            linked = null;
        });
        visible(note(S.pad_button_pick), () -> mode == Mode.LINK && linked == null);
        UiKit.FlowLayout choices = row();
        visible(choices, () -> mode == Mode.LINK);
        for (Action action : actions) {
            if (action.binding.gamepad() != gamepad) continue;
            if (action.id.equals(actionId)) linked = action;
            chip(choices, action.name + " · " + action.binding.label(), () -> linked == action, () -> {
                linked = action;
                binding = action.binding;
                group = Group.of(binding);
            });
        }
        enable(link, choices.getChildCount() != 0);
        TextView warning = UiKit.bannerBox(activity, "", colors.amberSoft, colors.amberText);
        body.addView(warning, UiKit.lpMatchWrap(activity, 8, 0));
        renderers.add(() -> {
            boolean changed = linked != null && !linked.binding.equals(binding);
            warning.setVisibility(changed ? View.VISIBLE : View.GONE);
            if (changed) warning.setText(conflict() ? t(S.pad_button_conflict, linked.holders)
                : t(S.pad_button_shared, linked.users + 1));
        });
    }

    private boolean conflict() {
        return linked != null && linked.holders > 0 && !binding.allowsHold();
    }

    private boolean valid(UiKit.InputField name) {
        return !conflict() && (mode != Mode.LINK || linked != null)
            && (mode != Mode.CREATE || !name.getTrimmed().isEmpty());
    }

    private void buildTriggers() {
        UiKit.FlowLayout triggers = row();
        chip(triggers, t(S.pad_button_tap), () -> !hold, () -> hold = false);
        TextView held = chip(triggers, t(S.pad_button_hold), () -> hold, () -> hold = true);
        renderers.add(() -> enable(held, binding.allowsHold()));
        visible(note(S.pad_button_wheel), () -> !binding.allowsHold());
        TextView result = UiKit.text(activity, "", 14, colors.accentText, UiKit.SANS_MED);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(result, UiKit.lpMatchWrap(activity, 8, 0));
        chip(triggers, t(S.pad_button_preview), () -> previewing, () -> previewing = !previewing);
        visible(result, () -> previewing);
        renderers.add(() -> {
            if (previewing) result.setText(previewText());
        });
    }

    private String previewText() {
        if (!binding.allowsHold()) return binding.label() + " × 1";
        String key = binding.kind == PhoneBinding.Kind.KEY
            ? PhoneBinding.key(binding.code, 0).label() : binding.label();
        String sequence = key + " ↓" + (hold ? " … " : "  ") + key + " ↑";
        for (int i = MODIFIERS.length - 1; i >= 0; i--) {
            int mask = MODIFIERS[i];
            if ((binding.modifiers & mask) == 0) continue;
            String mod = PhoneBinding.modifier(mask).label();
            sequence = mod + " ↓  " + sequence + "  " + mod + " ↑";
        }
        return sequence;
    }
}
