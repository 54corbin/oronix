package today.honkai.oronix.widget;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GyroSpeed;
import today.honkai.oronix.core.PrefsStore;

/** Both the in-game shortcut and Settings edit one draft. Dismissal never commits a drag. */
public final class GyroSpeedDialog {
    private GyroSpeedDialog() {}

    public static UiKit.StyledDialog show(Activity activity, Runnable onSaved) {
        UiKit.Palette p = new UiKit.Palette(UiKit.isDark(activity));
        String title = I18n.t(S.setsec_gamepad_gyro_speed);
        UiKit.StyledDialog dialog = UiKit.detailDialog(activity, p, title, .56f);
        SeekBar slider = new SeekBar(activity);
        slider.setMax(GyroSpeed.MAX_STEP);
        slider.setKeyProgressIncrement(1);
        slider.setThumbTintList(ColorStateList.valueOf(p.accent));
        slider.setProgressTintList(ColorStateList.valueOf(p.accent));
        slider.setProgressBackgroundTintList(ColorStateList.valueOf(p.stroke));
        slider.setProgress(GyroSpeed.toStep(PrefsStore.getGamepadGyroSpeed(activity)));

        LinearLayout controls = new LinearLayout(activity);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        TextView value = UiKit.text(activity, "", 26, p.accentText, UiKit.SANS_BOLD);
        value.setGravity(Gravity.CENTER);
        value.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView slower = stepButton(activity, p, "−", S.setsec_gamepad_gyro_slower);
        TextView faster = stepButton(activity, p, "+", S.setsec_gamepad_gyro_faster);
        int size = UiKit.dp(activity, 48);
        controls.addView(slower, size, size);
        controls.addView(value, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        controls.addView(faster, size, size);
        slower.setOnClickListener(v -> slider.incrementProgressBy(-1));
        faster.setOnClickListener(v -> slider.incrementProgressBy(1));
        dialog.addBodyView(controls, 0, 0);
        // Some SeekBar themes measure only the 18 dp track even with a minimum height.
        dialog.body().addView(slider, LinearLayout.LayoutParams.MATCH_PARENT, size);

        LinearLayout range = new LinearLayout(activity);
        range.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout reset = UiKit.tonalButton(activity, I18n.t(S.common_reset_default), 0,
            p.surfaceMuted, p.textSecondary, p.surfacePressed);
        reset.setOnClickListener(v -> slider.setProgress(GyroSpeed.DEFAULT_STEP));
        addLimit(range, p, 0, Gravity.START);
        range.addView(reset);
        addLimit(range, p, GyroSpeed.MAX_STEP, Gravity.END);
        dialog.addBodyView(range, 0, 12);
        dialog.addInfoText(p, I18n.t(S.setsec_gamepad_gyro_speed_sub));

        Runnable refresh = () -> {
            int step = slider.getProgress();
            String label = GyroSpeed.label(GyroSpeed.fromStep(step));
            value.setText(label);
            if (Build.VERSION.SDK_INT >= 30) {
                slider.setContentDescription(title);
                slider.setStateDescription(label);
            } else slider.setContentDescription(title + ": " + label);
            setAvailable(slower, step > 0);
            setAvailable(faster, step < GyroSpeed.MAX_STEP);
            setAvailable(reset, step != GyroSpeed.DEFAULT_STEP);
        };
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) { refresh.run(); }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        refresh.run();
        dialog.addCancelAction(p);
        dialog.addPrimaryActionDismiss(p, I18n.t(S.common_save), () -> {
            PrefsStore.setGamepadGyroSpeed(activity, GyroSpeed.fromStep(slider.getProgress()));
            if (onSaved != null) onSaved.run();
        });
        dialog.show();
        return dialog;
    }

    private static TextView stepButton(Activity activity, UiKit.Palette p, String text, int description) {
        TextView button = UiKit.text(activity, text, 24, p.accentText, UiKit.SANS_MED);
        button.setGravity(Gravity.CENTER);
        button.setBackground(UiKit.rippleRound(activity, p.accentSoft, p.accentPressed, 24));
        button.setContentDescription(I18n.t(description));
        button.setFocusable(true);
        return button;
    }

    private static void setAvailable(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : .4f);
    }

    private static void addLimit(LinearLayout row, UiKit.Palette p, int step, int gravity) {
        TextView label = UiKit.text(row.getContext(), GyroSpeed.label(GyroSpeed.fromStep(step)),
            13, p.textSecondary, UiKit.SANS_MED);
        label.setGravity(gravity);
        row.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
    }
}
