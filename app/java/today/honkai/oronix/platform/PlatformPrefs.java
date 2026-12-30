package today.honkai.oronix.platform;

import android.content.Context;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.SystemSettingsIntents;

/** Audio and diagnostic preferences. LinuxService applies live audio changes. */
public final class PlatformPrefs {
    private static final String DEFAULT_DIAG_UPLOAD_URL = "https://oronix-doctor.honkai.today/diag";

    private PlatformPrefs() {}

    public static String getAudioFocusPolicy(Context ctx) {
        return ctx != null
            ? AudioFocusLogic.normalizePolicy(
                PrefsStore.prefs(ctx).getString(PrefsStore.KEY_AUDIO_FOCUS_POLICY, AudioFocusLogic.POLICY_STANDARD))
            : AudioFocusLogic.POLICY_STANDARD;
    }

    public static void setAudioFocusPolicy(Context ctx, String policy) {
        if (ctx == null) return;
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_AUDIO_FOCUS_POLICY, AudioFocusLogic.normalizePolicy(policy)).apply();
    }

    public static String audioFocusPolicyLabel(String policy) {
        String norm = AudioFocusLogic.normalizePolicy(policy);
        if (AudioFocusLogic.POLICY_DUCK_ONLY.equals(norm)) return I18n.t(S.setsec_audio_focus_duck_short);
        if (AudioFocusLogic.POLICY_IGNORE.equals(norm)) return I18n.t(S.setsec_audio_focus_ignore_short);
        return I18n.t(S.setsec_audio_focus_std_short);
    }

    public static String getMicPreset(Context ctx) {
        return ctx != null
            ? AudioFocusLogic.normalizeMicPreset(
                PrefsStore.prefs(ctx).getString(PrefsStore.KEY_MIC_PRESET, AudioFocusLogic.MIC_PRESET_VOICE_COMM))
            : AudioFocusLogic.MIC_PRESET_VOICE_COMM;
    }

    public static void setMicPreset(Context ctx, String preset) {
        if (ctx == null) return;
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_MIC_PRESET, AudioFocusLogic.normalizeMicPreset(preset)).apply();
    }

    public static boolean isMicEffectivelyEnabled(Context ctx) {
        return ctx != null && AudioFocusLogic.isEffectiveMicEnabled(
            PrefsStore.isMicEnabled(ctx), SystemSettingsIntents.hasRecordAudioPermission(ctx));
    }

    public static String audioSettingsSummary(Context ctx) {
        String focus = audioFocusPolicyLabel(getAudioFocusPolicy(ctx));
        if (isMicEffectivelyEnabled(ctx)) {
            return focus + " · " + I18n.t(S.setsec_audio_mic_short_on);
        }
        return focus;
    }

    public static String getDiagUploadUrl(Context ctx) {
        String saved = ctx != null ? PrefsStore.prefs(ctx).getString(PrefsStore.KEY_DIAG_UPLOAD_URL, "") : "";
        String norm = DiagnosticsLogic.resolveDiagEndpointUrl(saved);
        return !norm.isEmpty() ? norm : DiagnosticsLogic.resolveDiagEndpointUrl(DEFAULT_DIAG_UPLOAD_URL);
    }

    public static void setDiagUploadUrl(Context ctx, String url) {
        if (ctx == null) return;
        String norm = DiagnosticsLogic.resolveDiagEndpointUrl(url);
        PrefsStore.prefs(ctx).edit().putString(PrefsStore.KEY_DIAG_UPLOAD_URL, norm).apply();
    }
}
