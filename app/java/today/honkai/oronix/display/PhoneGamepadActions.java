package today.honkai.oronix.display;

import static today.honkai.oronix.display.DimWakeContainer.dp;
import static today.honkai.oronix.display.TouchpadTopBarView.COLOR_BTN_OFF;
import static today.honkai.oronix.display.TouchpadTopBarView.COLOR_BTN_STROKE;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;

/** Shared overlay actions. Projection supplies its denser sizing and label budget. */
final class PhoneGamepadActions extends LinearLayout {
    private final ImageButton collapseBtn;
    private final TextView minecraftBtn;
    private final TextView layoutBtn;
    private int labelBudget = Integer.MAX_VALUE;

    PhoneGamepadActions(Context ctx, Runnable collapse, Runnable toggleMinecraft, Runnable editLayout) {
        super(ctx);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setClickable(true); // Consume touches between buttons instead of sending them to the game.
        setFocusable(false);
        setFocusableInTouchMode(false);

        collapseBtn = TouchpadTopBarView.buildIconButton(ctx, R.drawable.ic_chevron_right,
            I18n.t(S.ext_gamepad_collapse));
        collapseBtn.setRotation(-90f);
        collapseBtn.setOnClickListener(v -> collapse.run());
        addView(collapseBtn);

        minecraftBtn = addPill(ctx, I18n.t(S.ext_minecraft), toggleMinecraft);
        minecraftBtn.setContentDescription(I18n.t(S.ext_minecraft_toggle));
        layoutBtn = addPill(ctx, I18n.t(S.ext_gamepad_layout), editLayout);
        int target = dp(ctx, 48);
        syncDensity(target, dp(ctx, 10), dp(ctx, 4), dp(ctx, 8), dp(ctx, 2), target);
    }

    private TextView addPill(Context ctx, String label, Runnable action) {
        TextView pill = TouchpadTopBarView.buildPill(ctx, label, COLOR_BTN_OFF, COLOR_BTN_STROKE, Color.WHITE);
        pill.setEllipsize(TextUtils.TruncateAt.END);
        pill.setOnClickListener(v -> action.run());
        addView(pill);
        return pill;
    }

    void syncDensity(int iconSize, int iconPad, int gap, int padH, int padV, int height) {
        collapseBtn.setPadding(iconPad, iconPad, iconPad, iconPad);
        LayoutParams icon = new LayoutParams(iconSize, iconSize);
        icon.setMarginEnd(gap);
        collapseBtn.setLayoutParams(icon);
        for (TextView pill : new TextView[] { minecraftBtn, layoutBtn }) {
            pill.setPadding(padH, padV, padH, padV);
            LayoutParams params = new LayoutParams(LayoutParams.WRAP_CONTENT, height);
            if (pill == minecraftBtn) params.setMarginEnd(gap);
            pill.setLayoutParams(params);
        }
    }

    void setLabelBudget(int pixels) {
        if (labelBudget == pixels) return;
        labelBudget = pixels;
        forceLayout();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        LayoutParams icon = (LayoutParams) collapseBtn.getLayoutParams();
        int available = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
            ? Integer.MAX_VALUE : MeasureSpec.getSize(widthSpec) - icon.width - 2 * icon.getMarginEnd();
        int space = Math.max(0, Math.min(available, labelBudget));
        int layout = (int) (space * 2L / 5);
        limitWidth(layoutBtn, layout);
        limitWidth(minecraftBtn, space - layout);
        super.onMeasure(widthSpec, heightSpec);
    }

    private static void limitWidth(TextView pill, int max) {
        int min = Math.min(pill.getLayoutParams().height, max);
        if (pill.getMinWidth() != min) pill.setMinWidth(min);
        if (pill.getMaxWidth() != max) pill.setMaxWidth(max);
    }

    void syncMinecraft(boolean enabled, boolean hasWindow) {
        minecraftBtn.setEnabled(hasWindow);
        minecraftBtn.setSelected(enabled);
        minecraftBtn.setAlpha(hasWindow ? 1f : 0.45f);
        GradientDrawable bg = (GradientDrawable) minecraftBtn.getBackground();
        bg.setColor(enabled ? 0xFF76DBF6 : COLOR_BTN_OFF);
        bg.setStroke(dp(getContext(), 1), enabled ? 0xFFA2EAFF : COLOR_BTN_STROKE);
        minecraftBtn.setTextColor(enabled ? 0xFF0D131C : 0xFFD1D5DB);
    }
}
