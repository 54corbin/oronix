package today.honkai.oronix.display;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.function.IntConsumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.input.PhoneGamepadLayout;

/** Overlay only: moving the editor never resizes the underlying gamepad. */
final class PhoneGamepadEditorBar extends LinearLayout {
    interface Host {
        void onSize(int percent);
        void onOpacity(int percent);
        void onNext();
        void onButton(boolean add);
        void onMore();
        void onCopy();
        void onFront();
        void onDelete();
        void onReset();
        void onResetAll();
        void onFinish(boolean save);
    }

    private static final int ACCENT = 0xFFA2EAFF;
    private static final int TEXT = 0xFFE5E7EB;
    private final TextView selection;
    private final TextView edit, copy, delete, front;
    private final TextView reset;
    private final Adjustment sizeControl;
    private final Adjustment opacityControl;

    PhoneGamepadEditorBar(Context ctx, Host host) {
        super(ctx);
        setOrientation(VERTICAL);
        setBackgroundColor(0xFA090C12);
        setPadding(dp(4), 0, dp(4), 0);
        setClickable(true);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        LinearLayout header = new LinearLayout(ctx);
        header.setGravity(Gravity.CENTER_VERTICAL);
        addView(header, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        ImageButton move = icon(header, R.drawable.ic_chevron_right, S.ext_gamepad_move_bar,
                ACCENT, this::moveBar);
        move.setRotation(90);
        selection = new TextView(ctx);
        selection.setTextSize(13);
        selection.setMaxLines(2);
        selection.setEllipsize(TextUtils.TruncateAt.END);
        selection.setPadding(dp(6), 0, dp(4), 0);
        selection.setMinHeight(dp(44));
        selection.setGravity(Gravity.CENTER_VERTICAL);
        selection.setOnClickListener(v -> host.onMore());
        selection.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        header.addView(selection, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        icon(header, R.drawable.ic_chevron_right, S.ext_gamepad_next, TEXT, v -> host.onNext());
        icon(header, R.drawable.ic_close, S.common_cancel, 0xFFFCA5A5, v -> host.onFinish(false));
        icon(header, R.drawable.ic_check, S.common_save, ACCENT, v -> host.onFinish(true));

        // Keep the labels available as scroll handles. Only the tracks capture horizontal drags.
        HorizontalScrollView scroll = new HorizontalScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setFocusable(false);
        scroll.setScrollbarFadingEnabled(false);
        scroll.setScrollBarSize(dp(2));
        LinearLayout controls = new LinearLayout(ctx);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(controls);
        addView(scroll, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        pill(controls, S.pad_editor_add, ACCENT, v -> host.onButton(true));
        edit = pill(controls, S.pad_editor_edit, TEXT, v -> host.onButton(false));
        pill(controls, S.pad_editor_tools, TEXT, v -> host.onMore());
        copy = pill(controls, S.pad_editor_copy, TEXT, v -> host.onCopy());
        front = pill(controls, S.pad_editor_front, TEXT, v -> host.onFront());
        delete = pill(controls, S.common_delete, 0xFFFCA5A5, v -> host.onDelete());
        sizeControl = new Adjustment(ctx, S.ext_gamepad_size,
            PhoneGamepadLayout.MIN_SIZE, PhoneGamepadLayout.MAX_SIZE, host::onSize);
        opacityControl = new Adjustment(ctx, S.ext_gamepad_opacity,
            PhoneGamepadLayout.MIN_OPACITY, PhoneGamepadLayout.MAX_OPACITY, host::onOpacity);
        controls.addView(sizeControl, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 1));
        controls.addView(opacityControl, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 1));
        reset = pill(controls, S.common_reset, TEXT, v -> host.onReset());
        pill(controls, S.ext_gamepad_reset_all, 0xFFFCA5A5, v -> host.onResetAll());
        sync(null, false, 100, 100);
    }

    private void moveBar(View arrow) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
        boolean toBottom = (lp.gravity & Gravity.VERTICAL_GRAVITY_MASK) != Gravity.BOTTOM;
        lp.gravity = toBottom ? Gravity.BOTTOM : Gravity.TOP;
        setLayoutParams(lp);
        arrow.setRotation(toBottom ? -90 : 90);
    }

    private int dp(int value) {
        return DimWakeContainer.dp(getContext(), value);
    }

    private ImageButton icon(LinearLayout row, int drawable, int label, int tint, OnClickListener click) {
        ImageButton button = new ImageButton(getContext());
        button.setImageResource(drawable);
        button.setColorFilter(tint);
        button.setContentDescription(I18n.t(label));
        button.setTooltipText(I18n.t(label));
        button.setPadding(dp(10), dp(10), dp(10), dp(10));
        boolean accent = tint == ACCENT;
        button.setBackground(DimWakeContainer.makeRoundBg(getContext(),
                accent ? 0xFF103047 : 0xFF161A22, accent ? 0xFF4589AC : 0xFF2B3140, 14));
        action(row, button, dp(44), click);
        return button;
    }

    private TextView pill(LinearLayout row, int label, int tint, OnClickListener click) {
        TextView button = TouchpadTopBarView.buildPill(getContext(), I18n.t(label),
                0xFF161A22, 0xFF2B3140, tint);
        button.setMinHeight(dp(44));
        action(row, button, LayoutParams.WRAP_CONTENT, click);
        return button;
    }

    private void action(LinearLayout row, View button, int width, OnClickListener click) {
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), button.getBackground(), null));
        button.setOnClickListener(click);
        button.setFocusable(false);
        LayoutParams lp = new LayoutParams(width, LayoutParams.WRAP_CONTENT);
        if (width > 0) lp.height = width;
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        row.addView(button, lp);
    }

    private static void enable(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : .45f);
    }

    void sync(String name, boolean button, int size, int opacity) {
        boolean selected = name != null;
        selection.setText(selected ? name : I18n.t(S.ext_gamepad_drag));
        selection.setTextColor(selected ? ACCENT : TEXT);
        enable(edit, button);
        enable(copy, button);
        enable(front, selected);
        enable(delete, selected);
        enable(reset, selected);
        sizeControl.sync(selected, size);
        opacityControl.sync(selected, opacity);
    }

    private final class Adjustment extends LinearLayout {
        private final String label;
        private final TextView caption;
        private final SeekBar track;

        Adjustment(Context ctx, int key, int min, int max, IntConsumer change) {
            super(ctx);
            setOrientation(VERTICAL);
            setMinimumWidth(dp(150));
            label = I18n.t(key);
            caption = new TextView(ctx);
            caption.setTextSize(12);
            caption.setMinHeight(dp(24));
            caption.setTextColor(TEXT);
            caption.setGravity(Gravity.CENTER);
            caption.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(caption, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            track = new SeekBar(ctx) {
                @Override public boolean onTouchEvent(MotionEvent event) {
                    if (isEnabled() && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return super.onTouchEvent(event);
                }
            };
            track.setMin(min);
            track.setMax(max);
            track.setFocusable(false);
            track.setThumbTintList(ColorStateList.valueOf(ACCENT));
            track.setProgressTintList(ColorStateList.valueOf(ACCENT));
            track.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF414C60));
            track.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    if (!fromUser) return;
                    showValue();
                    change.accept(value);
                }
                @Override public void onStartTrackingTouch(SeekBar bar) {}
                @Override public void onStopTrackingTouch(SeekBar bar) {}
            });
            addView(track, LayoutParams.MATCH_PARENT, dp(40));
        }

        void sync(boolean selected, int value) {
            track.setEnabled(selected);
            track.setProgress(selected ? value : 100);
            setAlpha(selected ? 1f : 0.5f);
            showValue();
        }

        private void showValue() {
            String text = track.isEnabled() ? label + "  " + track.getProgress() + "%" : label;
            caption.setText(text);
            track.setContentDescription(text);
        }
    }
}
