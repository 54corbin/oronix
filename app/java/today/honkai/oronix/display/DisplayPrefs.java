package today.honkai.oronix.display;

import android.content.Context;
import android.content.SharedPreferences;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;

/** Window layout, external display and file dialog preferences. */
public final class DisplayPrefs {
    private DisplayPrefs() {}

    public static String getStatusBarMode(Context ctx) {
        return ViewportLayoutLogic.normalizeStatusBarMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_STATUS_BAR_MODE, ViewportLayoutLogic.STATUS_BAR_LANDSCAPE));
    }

    public static void setStatusBarMode(Context ctx, String v) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_STATUS_BAR_MODE, ViewportLayoutLogic.normalizeStatusBarMode(v)).apply();
    }

    public static String statusBarModeLabel(String mode) {
        String m = ViewportLayoutLogic.normalizeStatusBarMode(mode);
        if (ViewportLayoutLogic.STATUS_BAR_SHOW.equals(m)) return I18n.t(S.distro_status_bar_show);
        if (ViewportLayoutLogic.STATUS_BAR_HIDE.equals(m)) return I18n.t(S.distro_status_bar_hide);
        return I18n.t(S.distro_status_bar_landscape);
    }

    public static int getCutoutMaxDp(Context ctx) {
        return ViewportLayoutLogic.normalizeCutoutMaxDp(
            PrefsStore.prefs(ctx).getInt(PrefsStore.KEY_CUTOUT_MAX_DP, 0));
    }

    public static void setCutoutMaxDp(Context ctx, int dp) {
        PrefsStore.prefs(ctx).edit().putInt(
            PrefsStore.KEY_CUTOUT_MAX_DP, ViewportLayoutLogic.normalizeCutoutMaxDp(dp)).apply();
    }

    public static String cutoutMaxDpLabel(int dp) {
        int v = ViewportLayoutLogic.normalizeCutoutMaxDp(dp);
        if (v == ViewportLayoutLogic.CUTOUT_IGNORE_ALL) return I18n.t(S.distro_cutout_ignore_all);
        if (v == 0) return I18n.t(S.distro_cutout_avoid);
        return I18n.t(S.distro_cutout_max_dp, v);
    }

    public static String getBackMode(Context ctx) {
        return ViewportLayoutLogic.normalizeBackMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_BACK_MODE, ViewportLayoutLogic.BACK_MODE_ESC));
    }

    public static void setBackMode(Context ctx, String v) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_BACK_MODE, ViewportLayoutLogic.normalizeBackMode(v)).apply();
    }

    public static String backModeLabel(String mode) {
        String m = ViewportLayoutLogic.normalizeBackMode(mode);
        if (ViewportLayoutLogic.BACK_MODE_NAV_BACK.equals(m)) return I18n.t(S.distro_back_nav_back);
        if (ViewportLayoutLogic.BACK_MODE_BACKGROUND.equals(m)) return I18n.t(S.distro_back_background);
        if (ViewportLayoutLogic.BACK_MODE_DOUBLE_CLOSE.equals(m)) return I18n.t(S.distro_back_double_close);
        if (ViewportLayoutLogic.BACK_MODE_IGNORE.equals(m)) return I18n.t(S.distro_back_ignore);
        return I18n.t(S.distro_back_esc);
    }

    public static String getHudPosition(Context ctx) {
        return HudLogic.normalizePosition(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_HUD_POSITION, HudLogic.POS_TOP_END));
    }

    public static void setHudPosition(Context ctx, String pos) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_HUD_POSITION, HudLogic.normalizePosition(pos)).apply();
    }

    public static String hudPositionLabel(String pos) {
        return HudLogic.POS_TOP_START.equals(HudLogic.normalizePosition(pos))
            ? I18n.t(S.distro_hud_pos_top_start)
            : I18n.t(S.distro_hud_pos_top_end);
    }

    public static String getExtDisplayMode(Context ctx) {
        return ExternalDisplayLogic.normalizeExtDisplayMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_EXT_DISPLAY_MODE, ExternalDisplayLogic.EXT_MODE_AUTO));
    }

    public static void setExtDisplayMode(Context ctx, String mode) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_EXT_DISPLAY_MODE, ExternalDisplayLogic.normalizeExtDisplayMode(mode)).apply();
    }

    public static String normalizeExtResolution(String raw) {
        return ExternalDisplayLogic.normalizeResMode(raw);
    }

    public static String getExtResolution(Context ctx) {
        return normalizeExtResolution(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_EXT_RESOLUTION, ExternalDisplayLogic.MODE_AUTO));
    }

    public static void setExtResolution(Context ctx, String mode) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_EXT_RESOLUTION, normalizeExtResolution(mode)).apply();
    }

    public static String getExtDockPos(Context ctx) {
        return ExternalDisplayLogic.normalizeDockPos(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_EXT_DOCK_POS, ExternalDisplayLogic.DOCK_POS_BOTTOM));
    }

    public static void setExtDockPos(Context ctx, String pos) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_EXT_DOCK_POS, ExternalDisplayLogic.normalizeDockPos(pos)).apply();
    }

    public static String getExtHwKbdMode(Context ctx) {
        return ExternalDisplayLogic.normalizeHwKbdMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_EXT_HW_KBD_MODE, ExternalDisplayLogic.HW_KBD_DIRECT));
    }

    public static void setExtHwKbdMode(Context ctx, String mode) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_EXT_HW_KBD_MODE, ExternalDisplayLogic.normalizeHwKbdMode(mode)).apply();
    }

    public static String getLocalHwKbdMode(Context ctx) {
        return ExternalDisplayLogic.normalizeHwKbdMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_LOCAL_HW_KBD_MODE, ExternalDisplayLogic.HW_KBD_ANDROID_IME));
    }

    public static void setLocalHwKbdMode(Context ctx, String mode) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_LOCAL_HW_KBD_MODE, ExternalDisplayLogic.normalizeHwKbdMode(mode)).apply();
    }

    public static String getFileDialogMode(Context ctx) {
        if (ctx == null) return ExternalDisplayLogic.DEFAULT_FILE_DIALOG_MODE;
        SharedPreferences sp = PrefsStore.prefs(ctx);
        return ExternalDisplayLogic.migrateFileDialogMode(
            sp.contains(PrefsStore.KEY_FILE_DIALOG_MODE),
            sp.getString(PrefsStore.KEY_FILE_DIALOG_MODE, ""),
            sp.contains(PrefsStore.KEY_EXT_FILE_DIALOG),
            sp.getString(PrefsStore.KEY_EXT_FILE_DIALOG, ""));
    }

    public static void setFileDialogMode(Context ctx, String mode) {
        if (ctx == null) return;
        String norm = ExternalDisplayLogic.normalizeFileDialogMode(mode);
        PrefsStore.prefs(ctx).edit()
            .putString(PrefsStore.KEY_FILE_DIALOG_MODE, norm)
            .remove(PrefsStore.KEY_EXT_FILE_DIALOG)
            .apply();
    }

    public static String fileDialogModeLabel(String mode) {
        return ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF.equals(ExternalDisplayLogic.normalizeFileDialogMode(mode))
            ? I18n.t(S.setsec_file_dialog_android_short)
            : I18n.t(S.setsec_file_dialog_linux_short);
    }
}
