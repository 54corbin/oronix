package today.honkai.oronix.display;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/** Visibility only: each screen owns its IME, padding and edge-to-edge layout. */
public final class SystemBars {
    private SystemBars() {}

    public static void apply(Activity activity) {
        apply(activity, activity.getResources().getConfiguration(), activity.isInMultiWindowMode());
    }

    @SuppressWarnings("deprecation")
    static void apply(Activity activity, Configuration config, boolean multiWindow) {
        Window window = activity.getWindow();
        if (window == null || activity.isFinishing() || activity.isDestroyed()) return;
        boolean hide = ViewportLayoutLogic.shouldHideSystemBars(DisplayPrefs.getStatusBarMode(activity),
            config.orientation == Configuration.ORIENTATION_LANDSCAPE, multiWindow);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller == null) return; // Focus gain reapplies after attachment.
            controller.setSystemBarsBehavior(hide
                ? WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                : WindowInsetsController.BEHAVIOR_SHOW_BARS_BY_SWIPE);
            int bars = WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars();
            if (hide) controller.hide(bars);
            else controller.show(bars);
        } else {
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility();
            int mask = View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            int next = hide ? flags | mask : flags & ~mask;
            if (next != flags) decor.setSystemUiVisibility(next);
        }
    }

    /** Guest surfaces consume cutout insets themselves on Android 11 and later. */
    @SuppressWarnings("deprecation")
    public static void configureGuestLayout(Activity activity) {
        Window window = activity.getWindow();
        if (window == null) return;
        int mode;
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            mode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else {
            mode = DisplayPrefs.getCutoutMaxDp(activity) != 0
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
        }
        WindowManager.LayoutParams lp = window.getAttributes();
        if (lp.layoutInDisplayCutoutMode != mode) {
            lp.layoutInDisplayCutoutMode = mode;
            window.setAttributes(lp);
        }
    }
}
