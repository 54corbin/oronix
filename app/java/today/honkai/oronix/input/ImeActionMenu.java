package today.honkai.oronix.input;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The floating keyboard button's menu. It is a view inside the host's own window, so opening it
 * does not take window focus away from the Linux text field.
 */
final class ImeActionMenu {
    private FrameLayout scrim;
    private LinearLayout card;

    boolean isShowing() { return scrim != null; }

    void dismiss() {
        if (scrim == null) return;
        ((ViewGroup) scrim.getParent()).removeView(scrim);
        scrim = null;
        card = null;
    }

    /** Opens an empty menu next to {@code anchor}. Add rows before the next layout pass. */
    void show(FrameLayout root, View anchor) {
        dismiss();
        Context ctx = root.getContext();
        scrim = new FrameLayout(ctx);
        scrim.setElevation(dp(ctx, 16));
        scrim.setOnClickListener(v -> dismiss());

        card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setPadding(0, dp(ctx, 6), 0, dp(ctx, 6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2181B20);
        bg.setCornerRadius(dp(ctx, 14));
        bg.setStroke(dp(ctx, 1), 0x33FFFFFF);
        card.setBackground(bg);
        card.setMinimumWidth(dp(ctx, 224));

        scrim.addView(card, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scrim, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout area = scrim;
        card.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> place(area, anchor, v));
    }

    void addRow(String label, Runnable action) {
        Context ctx = card.getContext();
        TextView row = new TextView(ctx);
        row.setText(label);
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        row.setTextColor(0xFFF3F4F6);
        row.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(ctx, 44));
        row.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        row.setBackground(new RippleDrawable(
            ColorStateList.valueOf(0x28FFFFFF), null, new ColorDrawable(Color.WHITE)));
        row.setOnClickListener(v -> {
            dismiss();
            action.run();
        });
        card.addView(row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** Above the anchor when there is room, otherwise below, and always inside {@code area}. */
    private static void place(View area, View anchor, View card) {
        int margin = dp(area.getContext(), 12);
        int gap = dp(area.getContext(), 8);
        int[] areaAt = new int[2];
        int[] anchorAt = new int[2];
        area.getLocationInWindow(areaAt);
        anchor.getLocationInWindow(anchorAt);
        int left = anchorAt[0] - areaAt[0];
        int top = anchorAt[1] - areaAt[1];
        boolean anchorOnRight = left + anchor.getWidth() / 2 >= area.getWidth() / 2;
        int x = anchorOnRight ? left + anchor.getWidth() - card.getWidth() : left;
        int y = top - gap - card.getHeight();
        if (y < margin) y = top + anchor.getHeight() + gap;
        card.setTranslationX(Math.max(margin, Math.min(area.getWidth() - margin - card.getWidth(), x)));
        card.setTranslationY(Math.max(margin, Math.min(area.getHeight() - margin - card.getHeight(), y)));
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
