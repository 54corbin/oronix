package today.honkai.oronix.widget;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Declarative, chainable Micro UI DSL over {@link UiKit} primitives.
 * Targets a vertical {@link LinearLayout} container and auto-inserts dividers between card rows.
 *
 * <p>{@link #render} can run repeatedly: cards, rows and inline forms are updated in place, matching rows by
 * kind and title. Everything else is replaced.
 */
public final class FormBuilder {
    private final Context ctx;
    private final UiKit.Palette p;
    private final RetainedChildren<View> children;
    private final List<CardBuilder> cards = new ArrayList<>();
    private String sectionTitle = "";

    private FormBuilder(Context ctx, UiKit.Palette p, LinearLayout container) {
        this.ctx = ctx;
        this.p = p;
        this.children = retainedChildren(container);
    }

    public static FormBuilder into(Activity act, UiKit.Palette p, LinearLayout container) {
        return new FormBuilder(act, p, container);
    }

    public static FormBuilder into(Context ctx, UiKit.Palette p, LinearLayout container) {
        return new FormBuilder(ctx, p, container);
    }

    /** Runs {@code page} to describe the whole container again. */
    public void render(Consumer<FormBuilder> page) {
        try {
            page.accept(this);
        } finally {
            for (CardBuilder card : cards) card.finish();
            cards.clear();
            children.finish();
            sectionTitle = "";
        }
    }

    private static RetainedChildren<View> retainedChildren(LinearLayout parent) {
        return new RetainedChildren<>(new RetainedChildren.Container<View>() {
            @Override public int size() { return parent.getChildCount(); }
            @Override public View get(int index) { return parent.getChildAt(index); }
            @Override public void insert(View view, int index) { parent.addView(view, index); }
            @Override public void remove(int from, int count) { parent.removeViews(from, count); }
        });
    }

    private void place(View view, LinearLayout.LayoutParams lp) {
        view.setLayoutParams(lp);
        children.place(view);
    }

    public FormBuilder header(String title) {
        return header(title, 18);
    }

    public FormBuilder header(String title, int topMarginDp) {
        if (title != null && !title.isEmpty()) {
            sectionTitle = title;
            TextView hdr = UiKit.sectionHeader(ctx, p, title);
            ViewGroup.LayoutParams lp = hdr.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) lp).topMargin = UiKit.dp(ctx, topMarginDp);
            }
            children.place(hdr);
        }
        return this;
    }

    public FormBuilder section(String title, Consumer<CardBuilder> block) {
        header(title);
        return card(0, block);
    }

    public FormBuilder section(String title, int headerTopMarginDp, Consumer<CardBuilder> block) {
        header(title, headerTopMarginDp);
        return card(0, block);
    }

    public FormBuilder card(Consumer<CardBuilder> block) {
        return card(6, block);
    }

    public FormBuilder card(int topMarginDp, Consumer<CardBuilder> block) {
        CardBuilder cb = addCard(topMarginDp);
        if (block != null) block.accept(cb);
        return this;
    }

    /** Appends a grouped card and returns its {@link CardBuilder} directly (avoids lambda capture overhead). */
    public CardBuilder addCard(int topMarginDp) {
        CardBuilder card = children.item(CardBuilder.class, sectionTitle,
            () -> new CardBuilder(ctx, p, UiKit.groupedCard(ctx, p)));
        cards.add(card);
        place(card.card, UiKit.lpMatchWrap(ctx, topMarginDp, 0));
        return card;
    }

    /** Appends a section header + grouped card and returns its {@link CardBuilder} directly. */
    public CardBuilder addSectionCard(String title) {
        header(title);
        return addCard(0);
    }

    FormBuilder surfaceCard(Consumer<LinearLayout> block) {
        return surfaceCard(6, block);
    }

    public FormBuilder surfaceCard(int topMarginDp, Consumer<LinearLayout> block) {
        LinearLayout card = UiKit.surfaceCard(ctx, p);
        if (block != null) block.accept(card);
        place(card, UiKit.lpMatchWrap(ctx, topMarginDp, 0));
        return this;
    }

    public FormBuilder radioSection(String title, List<RadioOption> options, String selectedKey,
                             Consumer<String> onSelect) {
        return section(title, card -> addRadioOptions(card, options, selectedKey, onSelect));
    }

    public FormBuilder radioCard(int topMarginDp, List<RadioOption> options, String selectedKey,
                          Consumer<String> onSelect) {
        return card(topMarginDp, card -> addRadioOptions(card, options, selectedKey, onSelect));
    }

    private static void addRadioOptions(CardBuilder card, List<RadioOption> options,
                                        String selectedKey, Consumer<String> onSelect) {
        if (options == null) return;
        for (RadioOption opt : options) {
            boolean selected = Objects.equals(opt.key, selectedKey);
            card.option(opt.title, opt.subtitle, selected, () -> {
                if (!selected && onSelect != null) onSelect.accept(opt.key);
            });
        }
    }

    public FormBuilder inlineCustomForm(Consumer<CustomFormSpec> configurer) {
        CustomFormSpec spec = new CustomFormSpec();
        configurer.accept(spec);
        InlineForm form = children.item(InlineForm.class, spec.label, () -> new InlineForm(ctx, p, spec));
        form.bind(spec);
        place(form.card, UiKit.lpMatchWrap(ctx, spec.topMarginDp, 0));
        return this;
    }

    public FormBuilder banner(String text, int bg, int fg) {
        return banner(text, bg, fg, 6, 4);
    }

    public FormBuilder banner(String text, int bg, int fg, int topMarginDp, int bottomMarginDp) {
        place(UiKit.bannerBox(ctx, text, bg, fg), UiKit.lpMatchWrap(ctx, topMarginDp, bottomMarginDp));
        return this;
    }

    public FormBuilder footer(String text) {
        if (text != null && !text.isEmpty()) {
            children.place(UiKit.footerNote(ctx, p, text));
        }
        return this;
    }

    public FormBuilder addView(View view, int topMarginDp) {
        return addView(view, topMarginDp, 0);
    }

    public FormBuilder addView(View view, int topMarginDp, int bottomMarginDp) {
        if (view != null) place(view, UiKit.lpMatchWrap(ctx, topMarginDp, bottomMarginDp));
        return this;
    }

    public FormBuilder addWrapView(View view, int topMarginDp) {
        if (view != null) place(view, UiKit.lpWrap(ctx, 0, topMarginDp, 0, 0));
        return this;
    }

    public static final class RadioOption {
        final String key;
        final String title;
        final String subtitle;

        RadioOption(String key, String title, String subtitle) {
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
        }

        public static RadioOption of(String key, String title, String subtitle) {
            return new RadioOption(key, title, subtitle);
        }
    }

    public static final class CustomFormSpec {
        String label;
        String hint;
        String initialValue;
        int inputType;
        boolean monospace;
        Consumer<String> onDraftChanged;
        Function<String, String> liveValidator;
        String primaryLabel;
        Function<String, String> onSubmit;
        String secondaryLabel;
        Runnable onSecondary;
        int topMarginDp = 10;

        public CustomFormSpec label(String v) { this.label = v; return this; }
        public CustomFormSpec hint(String v) { this.hint = v; return this; }
        public CustomFormSpec value(String v) { this.initialValue = v; return this; }
        public CustomFormSpec inputType(int v) { this.inputType = v; return this; }
        public CustomFormSpec monospace() { this.monospace = true; return this; }
        public CustomFormSpec topMargin(int dp) { this.topMarginDp = dp; return this; }
        public CustomFormSpec onDraftChanged(Consumer<String> cb) { this.onDraftChanged = cb; return this; }
        public CustomFormSpec liveValidator(Function<String, String> fn) { this.liveValidator = fn; return this; }

        public CustomFormSpec primary(String label, Function<String, String> onSubmit) {
            this.primaryLabel = label;
            this.onSubmit = onSubmit;
            return this;
        }

        public CustomFormSpec secondary(String label, Runnable onSecondary) {
            this.secondaryLabel = label;
            this.onSecondary = onSecondary;
            return this;
        }
    }

    /** The field owns its text; {@code onDraftChanged} keeps the caller's value equal to it. */
    private static final class InlineForm {
        final LinearLayout card;
        private final UiKit.InputField field;
        private CustomFormSpec spec;

        InlineForm(Context ctx, UiKit.Palette p, CustomFormSpec initial) {
            spec = initial;
            card = UiKit.surfaceCard(ctx, p);
            field = UiKit.inputField(ctx, p, spec.label, spec.hint, spec.initialValue, false);
            if (spec.inputType != 0) field.edit.setInputType(spec.inputType);
            if (spec.monospace) field.setMonospace();
            field.onTextChanged(text -> {
                spec.onDraftChanged.accept(text);
                if (spec.liveValidator != null) field.setError(spec.liveValidator.apply(text));
            });
            card.addView(field.root, UiKit.lpMatchWrap(ctx, 0, 0));

            LinearLayout btns = UiKit.buttonRow(ctx);
            LinearLayout primaryBtn = UiKit.tonalButton(
                ctx, spec.primaryLabel, 0, p.accentSoft, p.accentText, p.accentPressed);
            primaryBtn.setOnClickListener(v -> field.setError(spec.onSubmit.apply(field.getTrimmed())));
            btns.addView(primaryBtn);
            if (spec.secondaryLabel != null) {
                LinearLayout secondaryBtn = UiKit.tonalButton(
                    ctx, spec.secondaryLabel, 0, p.surfaceMuted, p.textSecondary, p.surfacePressed);
                secondaryBtn.setOnClickListener(v -> spec.onSecondary.run());
                btns.addView(secondaryBtn, UiKit.lpWrap(ctx, 8, 0, 0, 0));
            }
            card.addView(btns, UiKit.lpMatchWrap(ctx, 12, 0));
        }

        void bind(CustomFormSpec next) {
            spec = next;
            field.edit.setHint(next.hint);
            /* Setting equal text would end the IME composition and move the cursor. */
            if (!field.getText().equals(next.initialValue)) field.setText(next.initialValue);
        }
    }

    public static final class CardBuilder {
        private final Context ctx;
        private final UiKit.Palette p;
        private final LinearLayout card;
        private final RetainedChildren<View> children;
        private final Runnable beforeClick;
        private boolean hasRows;
        private UiKit.SettingsRowViews lastRow;

        public CardBuilder(Context ctx, UiKit.Palette p, LinearLayout card) {
            this(ctx, p, card, null);
        }

        public CardBuilder(Context ctx, UiKit.Palette p, LinearLayout card, Runnable beforeClick) {
            this.ctx = ctx;
            this.p = p;
            this.card = card;
            this.children = retainedChildren(card);
            this.beforeClick = beforeClick;
        }

        private void finish() {
            children.finish();
            hasRows = false;
        }

        private UiKit.SettingsRowViews row(String kind, String title) {
            return children.item(UiKit.SettingsRowViews.class, kind + ':' + title,
                () -> new UiKit.SettingsRowViews(ctx, p));
        }

        private CardBuilder place(UiKit.SettingsRowViews row) {
            /* A row keeps its own divider so that inserting rows does not detach the ones around them. */
            if (row.dividerView == null) row.dividerView = UiKit.hairline(ctx, p, 18);
            if (hasRows) children.place(row.dividerView);
            children.place(row.row);
            hasRows = true;
            lastRow = row;
            return this;
        }

        private void placeDivider() {
            if (hasRows) children.place(UiKit.hairline(ctx, p, 18));
            hasRows = true;
        }

        private View.OnClickListener wrapClick(Runnable onClick) {
            if (onClick == null) return null;
            return v -> {
                if (beforeClick != null) beforeClick.run();
                onClick.run();
            };
        }

        public CardBuilder toggle(String title, String subtitle, boolean checked, Consumer<Boolean> onChanged) {
            return toggle(title, subtitle, checked,
                onChanged != null ? (row, on) -> onChanged.accept(on) : null);
        }

        public CardBuilder toggle(String title, String subtitle, boolean checked,
                                  BiConsumer<UiKit.SettingsRowViews, Boolean> onChanged) {
            return place(row("toggle", title).bindToggle(title, subtitle, checked, onChanged));
        }

        public CardBuilder nav(String title, String subtitle, Runnable onClick) {
            return nav(title, subtitle, null, onClick);
        }

        public CardBuilder nav(String title, String subtitle, String valueOrNull, Runnable onClick) {
            View trailing = (valueOrNull != null && !valueOrNull.isEmpty())
                ? UiKit.valueChevron(ctx, p, valueOrNull)
                : UiKit.chevron(ctx, p);
            return place(row("nav", title).bind(title, subtitle, trailing, wrapClick(onClick)));
        }

        public CardBuilder info(String title, String subtitle) {
            return info(title, subtitle, null);
        }

        public CardBuilder info(String title, String subtitle, View trailing) {
            return row(title, subtitle, trailing, null);
        }

        public CardBuilder action(String title, String subtitle, boolean danger, Runnable onClick) {
            return action(title, subtitle, danger, null, onClick);
        }

        public CardBuilder action(String title, String subtitle, boolean danger, View trailing, Runnable onClick) {
            row(title, subtitle, trailing, onClick);
            if (danger) lastRow.setTitleColor(p.danger);
            return this;
        }

        public CardBuilder segmented(String title, String[] labels, int selectedIdx, IntConsumer onSelect) {
            return segmented(title, null, labels, selectedIdx, onSelect);
        }

        public CardBuilder segmented(String title, String subtitle, String[] labels, int selectedIdx, IntConsumer onSelect) {
            placeDivider();
            children.place(UiKit.segmentedRow(ctx, p, title, labels, selectedIdx, onSelect));
            if (subtitle != null && !subtitle.isEmpty()) {
                TextView cap = UiKit.text(ctx, subtitle, 12f, p.textSecondary, UiKit.SANS);
                cap.setPadding(UiKit.dp(ctx, 18), 0, UiKit.dp(ctx, 16), UiKit.dp(ctx, 12));
                children.place(cap);
            }
            lastRow = null;
            return this;
        }

        public CardBuilder option(String title, String subtitle, boolean selected, Runnable onClick) {
            return option(title, subtitle, selected, null, onClick);
        }

        public CardBuilder option(String title, String subtitle, boolean selected, View extraTrailing, Runnable onClick) {
            Runnable wrapped = (beforeClick != null && onClick != null)
                ? () -> { beforeClick.run(); onClick.run(); }
                : onClick;
            return place(row("option", title).bindOption(title, subtitle, selected, extraTrailing, wrapped));
        }

        public CardBuilder row(String title, String subtitle, View trailing, Runnable onClick) {
            return place(row("row", title).bind(title, subtitle, trailing, wrapClick(onClick)));
        }

        public CardBuilder custom(View view) {
            return custom(view, true);
        }

        public CardBuilder custom(View view, boolean withDivider) {
            if (view == null) return this;
            if (withDivider) placeDivider();
            children.place(view);
            lastRow = null;
            return this;
        }

        public UiKit.SettingsRowViews lastRow() {
            return lastRow;
        }

        public CardBuilder onLastLongClick(Runnable onLongClick) {
            if (lastRow != null) lastRow.setOnLongClick(onLongClick);
            return this;
        }
    }
}
