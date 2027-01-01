package today.honkai.oronix.display;

import static today.honkai.oronix.display.DimWakeContainer.dp;
import static today.honkai.oronix.display.TouchpadTopBarView.COLOR_BTN_OFF;
import static today.honkai.oronix.display.TouchpadTopBarView.COLOR_BTN_STROKE;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GyroSpeed;
import today.honkai.oronix.core.PrefsStore;

/** Shared overlay actions. Projection supplies its denser sizing and label budget. */
final class PhoneGamepadActions extends LinearLayout {
    private final ImageButton collapseBtn;
    private final ImageButton gyroBtn;
    private final SharedPreferences.OnSharedPreferenceChangeListener gyroListener = (prefs, key) -> {
        if (PrefsStore.isGamepadGyroKey(key)) syncGyro();
    };
    private final TextView modeBtn;
    private final TextView speedBtn;
    private final TextView profileBtn;
    private final TextView layoutBtn;
    private int labelBudget = Integer.MAX_VALUE;
    private int speedSlot;

    PhoneGamepadActions(Context ctx, Runnable collapse, Runnable showSpeed, Runnable showProfiles, Runnable editLayout) {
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

        gyroBtn = TouchpadTopBarView.buildIconButton(ctx, R.drawable.ic_gyroscope,
            I18n.t(S.setsec_gamepad_gyro_title));
        gyroBtn.setOnClickListener(v -> {
            boolean current = PrefsStore.isGamepadGyroEnabled(ctx);
            PrefsStore.setGamepadGyroEnabled(ctx, !current);
            collapse.run();
        });
        addView(gyroBtn);

        Runnable adjustSpeed = () -> {
            // Track the dialog before collapsing so the sensor never starts behind it.
            showSpeed.run();
            collapse.run();
        };
        gyroBtn.setOnLongClickListener(v -> { adjustSpeed.run(); return true; });
        modeBtn = addPill(ctx, "", () ->
            PrefsStore.setGamepadGyroTilt(ctx, !PrefsStore.isGamepadGyroTilt(ctx)));
        speedBtn = addPill(ctx, "", adjustSpeed);
        speedBtn.setTextColor(0xFF67E8F9);
        syncGyro();

        profileBtn = addPill(ctx, "", showProfiles);
        // Keep the dropdown visible even when the name is ellipsized.
        Drawable arrow = ctx.getDrawable(android.R.drawable.arrow_down_float).mutate();
        arrow.setTint(Color.WHITE);
        arrow.setBounds(0, 0, dp(ctx, 12), dp(ctx, 12));
        profileBtn.setCompoundDrawablesRelative(null, null, arrow, null);
        layoutBtn = addPill(ctx, I18n.t(S.ext_gamepad_layout), editLayout);
        int target = dp(ctx, 48);
        syncDensity(target, dp(ctx, 10), dp(ctx, 4), dp(ctx, 8), dp(ctx, 2), target);
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        SharedPreferences prefs = PrefsStore.prefs(getContext());
        if (visible) {
            prefs.registerOnSharedPreferenceChangeListener(gyroListener);
            syncGyro();
        } else {
            prefs.unregisterOnSharedPreferenceChangeListener(gyroListener);
        }
    }

    private void syncGyro() {
        boolean enabled = PrefsStore.isGamepadGyroEnabled(getContext());
        gyroBtn.setSelected(enabled);
        gyroBtn.setColorFilter(enabled ? 0xFF67E8F9 : 0xFFE5E7EB);
        GradientDrawable bg = (GradientDrawable) gyroBtn.getBackground();
        bg.setColor(enabled ? 0xFF103047 : COLOR_BTN_OFF);
        bg.setStroke(dp(getContext(), 1), enabled ? 0xFF22D3EE : COLOR_BTN_STROKE);
        String speed = GyroSpeed.label(PrefsStore.getGamepadGyroSpeed(getContext()));
        speedBtn.setText(speed);
        String speedDescription = I18n.t(S.setsec_gamepad_gyro_speed) + ": " + speed;
        speedBtn.setContentDescription(speedDescription);
        speedBtn.setTooltipText(speedDescription);
        String description = I18n.t(S.setsec_gamepad_gyro_title) + ": "
            + I18n.t(enabled ? S.common_enabled : S.common_disabled) + " · " + speed
            + " · " + I18n.t(S.setsec_gamepad_gyro_hold);
        gyroBtn.setContentDescription(description);
        gyroBtn.setTooltipText(description);

        boolean tilt = PrefsStore.isGamepadGyroTilt(getContext());
        modeBtn.setText(I18n.t(tilt ? S.ext_gamepad_gyro_tilt : S.ext_gamepad_gyro_rel));
        modeBtn.setTextColor(tilt ? 0xFFC4B5FD : 0xFF93C5FD);
        String mode = I18n.t(S.setsec_gamepad_gyro_mode) + ": "
            + I18n.t(tilt ? S.setsec_gamepad_gyro_tilt : S.setsec_gamepad_gyro_relative);
        modeBtn.setContentDescription(mode);
        modeBtn.setTooltipText(mode);
    }

    private TextView addPill(Context ctx, String label, Runnable action) {
        TextView pill = TouchpadTopBarView.buildPill(ctx, label, COLOR_BTN_OFF, COLOR_BTN_STROKE, Color.WHITE);
        pill.setEllipsize(TextUtils.TruncateAt.END);
        pill.setOnClickListener(v -> action.run());
        addView(pill);
        return pill;
    }

    void syncDensity(int iconSize, int iconPad, int gap, int padH, int padV, int height) {
        // Both mode labels share a fixed slot so toggling never shifts neighboring targets.
        LayoutParams mode = new LayoutParams(Math.max(height, dp(getContext(), 40)), height);
        mode.setMarginEnd(gap);
        modeBtn.setPadding(0, 0, 0, 0);
        modeBtn.setLayoutParams(mode);
        int speedWidth = (int) Math.ceil(speedBtn.getPaint().measureText("0.00×")) + dp(getContext(), 10);
        LayoutParams speed = new LayoutParams(Math.max(speedWidth, dp(getContext(), 48)), height);
        speed.setMarginEnd(gap);
        speedSlot = speed.width + gap;
        speedBtn.setPadding(0, 0, 0, 0);
        speedBtn.setLayoutParams(speed);
        profileBtn.setCompoundDrawablePadding(gap);
        for (ImageButton button : new ImageButton[] { collapseBtn, gyroBtn }) {
            button.setPadding(iconPad, iconPad, iconPad, iconPad);
            LayoutParams icon = new LayoutParams(iconSize, iconSize);
            icon.setMarginEnd(gap);
            button.setLayoutParams(icon);
        }
        for (TextView pill : new TextView[] { profileBtn, layoutBtn }) {
            pill.setPadding(padH, padV, padH, padV);
            LayoutParams params = new LayoutParams(LayoutParams.WRAP_CONTENT, height);
            if (pill == profileBtn) params.setMarginEnd(gap);
            pill.setLayoutParams(params);
        }
    }

    /** Split the remaining width with the projected touchpad button, reserving the speed shortcut first. */
    int setProjectedWidth(int pixels) {
        int space = Math.max(0, pixels - fixedWidth());
        int shortcut = space >= speedSlot + dp(getContext(), 160) ? speedSlot : 0;
        int touchpad = (space - shortcut) * 3 / 8;
        if (labelBudget != space - touchpad) {
            labelBudget = space - touchpad;
            forceLayout();
        }
        return touchpad;
    }

    private int fixedWidth() {
        LayoutParams icon = (LayoutParams) collapseBtn.getLayoutParams();
        return 2 * icon.width + modeBtn.getLayoutParams().width + 4 * icon.getMarginEnd();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int available = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
            ? Integer.MAX_VALUE : MeasureSpec.getSize(widthSpec) - fixedWidth();
        int space = Math.max(0, Math.min(available, labelBudget));
        // Long-pressing the gyro remains available even on a narrow split-screen toolbar.
        boolean showSpeed = space >= speedSlot + dp(getContext(), 100);
        speedBtn.setVisibility(showSpeed ? VISIBLE : GONE);
        if (showSpeed) space -= speedSlot;
        int layout = Math.max((int) (space * 2L / 5), Math.min(space / 2, layoutBtn.getLayoutParams().height));
        limitWidth(layoutBtn, layout);
        limitWidth(profileBtn, space - layout);
        super.onMeasure(widthSpec, heightSpec);
    }

    private static void limitWidth(TextView pill, int max) {
        int min = Math.min(pill.getLayoutParams().height, max);
        if (pill.getMinWidth() != min) pill.setMinWidth(min);
        if (pill.getMaxWidth() != max) pill.setMaxWidth(max);
    }

    void syncProfile(String name) {
        if (TextUtils.equals(profileBtn.getText(), name)) return;
        profileBtn.setText(name);
        profileBtn.setContentDescription(I18n.t(S.ext_gamepad_profile_cd, name));
    }

    void syncTarget(int winId) {
        profileBtn.setEnabled(winId > 0);
        profileBtn.setAlpha(winId > 0 ? 1f : 0.45f);
    }
}
