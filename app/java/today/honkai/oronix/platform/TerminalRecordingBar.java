package today.honkai.oronix.platform;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.InsetDrawable;
import android.view.Gravity;
import android.view.View;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.json.JSONObject;
import today.honkai.oronix.I18n;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.core.SystemSettingsIntents;
import today.honkai.oronix.widget.UiKit;

/** Foreground-only quick input. Never enables the shared Linux microphone source. */
final class TerminalRecordingBar extends FrameLayout {
    private static final int REQUEST_MIC = 410;
    private final Activity activity;
    private final String instanceId;
    private final Supplier<WebView> selected;
    private final LinearLayout shortcuts, controls;
    private final TextView status, send;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
        r -> new Thread(r, "TerminalRecording"));
    private boolean resumed, awaitingPermission;
    private Take current;

    // Both identities must survive permission dialogs, worker completion and WebView callbacks.
    private static final class Take {
        final WebView view;
        final SessionManager.InstanceSession session;
        final TerminalRecording clip = new TerminalRecording();

        Take(WebView view, SessionManager.InstanceSession session) {
            this.view = view;
            this.session = session;
        }
    }

    TerminalRecordingBar(Activity activity, String instanceId, Supplier<WebView> selected, View keys) {
        super(activity);
        this.activity = activity;
        this.instanceId = instanceId;
        this.selected = selected;
        setBackgroundColor(0xFF161B22);
        shortcuts = new LinearLayout(activity);
        shortcuts.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mic = new ImageView(activity);
        mic.setImageResource(R.drawable.ic_mic);
        mic.setImageTintList(ColorStateList.valueOf(0xFFE6EDF3));
        mic.setContentDescription(I18n.t(S.term_record_audio));
        mic.setTooltipText(mic.getContentDescription());
        mic.setBackground(new InsetDrawable(UiKit.rippleRound(activity, 0xFF21262D, 0xFF30363D, 8f),
            dp(6), dp(5), 0, dp(5)));
        mic.setPadding(dp(15), dp(11), dp(9), dp(11));
        mic.setOnClickListener(v -> requestRecording());
        mic.setFocusable(false);
        shortcuts.addView(mic, new LinearLayout.LayoutParams(dp(46), dp(42)));
        shortcuts.addView(keys, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        addView(shortcuts);

        controls = new LinearLayout(activity);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(dp(6), 0, dp(6), 0);
        TextView cancel = button(S.common_cancel, 0xFF30363D);
        cancel.setOnClickListener(v -> cancel());
        controls.addView(cancel);
        status = UiKit.text(activity, "", 13f, 0xFFE6EDF3, UiKit.SANS_MED);
        status.setGravity(Gravity.CENTER);
        UiKit.ellipsizeSingle(status);
        controls.addView(status, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        send = button(S.term_record_send, 0xFF2563EB);
        send.setContentDescription(I18n.t(S.term_record_send_hint));
        send.setTooltipText(send.getContentDescription());
        send.setOnClickListener(v -> send());
        controls.addView(send);
        controls.setVisibility(GONE);
        addView(controls);
    }

    private int dp(float n) { return UiKit.dp(activity, n); }

    private TextView button(int label, int color) {
        TextView button = UiKit.text(activity, I18n.t(label), 13f, 0xFFFFFFFF, UiKit.SANS_MED);
        button.setGravity(Gravity.CENTER);
        button.setFocusable(false);
        button.setBackground(UiKit.rippleRound(activity, color, 0xFF475569, 8f));
        button.setPadding(dp(16), dp(7), dp(16), dp(7));
        return button;
    }

    private void requestRecording() {
        if (!resumed || current != null) return;
        WebView view = selected.get();
        SessionManager.InstanceSession session = SessionManager.getRunningSession(instanceId);
        if (view == null || session == null) { toast(S.term_record_disconnected); return; }
        if (session.resources.rtDir() == null) { toast(S.term_record_unavailable); return; }
        current = new Take(view, session);
        if (SystemSettingsIntents.hasRecordAudioPermission(activity)) {
            prepare(current);
        } else {
            awaitingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
        }
    }

    void permissionResult(int requestCode, int[] grants) {
        if (requestCode != REQUEST_MIC || !awaitingPermission) return;
        awaitingPermission = false;
        if (grants.length != 1 || grants[0] != PackageManager.PERMISSION_GRANTED
                || !SystemSettingsIntents.hasRecordAudioPermission(activity)) {
            cancel();
            toast(activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                ? S.setsec_audio_mic_denied : S.setsec_audio_mic_denied_settings);
        } else if (resumed) {
            prepare(current);
        }
    }

    void resume() {
        resumed = true;
        // Only the permission request can survive pause. Its result may precede resume.
        if (current != null && !awaitingPermission) prepare(current);
    }

    void pause() {
        resumed = false;
        // The system permission sheet can pause the Activity before delivering its result.
        if (!awaitingPermission) cancel();
    }

    void cancelFor(WebView view) {
        if (current != null && current.view == view) cancel();
    }

    void cancel() {
        if (current == null) return;
        current.clip.cancel();
        current = null;
        awaitingPermission = false;
        controls.setVisibility(GONE);
        shortcuts.setVisibility(VISIBLE);
    }

    void destroy() {
        cancel();
        worker.shutdown();
    }

    private boolean active(Take take) {
        if (current != take) return false;
        if (resumed && !activity.isFinishing() && !activity.isDestroyed() && selected.get() == take.view
                && SessionManager.getRunningSession(instanceId) == take.session) return true;
        cancel();
        return false;
    }

    private void prepare(Take take) {
        if (!active(take)) return;
        shortcuts.setVisibility(INVISIBLE); // Retain the scroll offset and terminal viewport height.
        controls.setVisibility(VISIBLE);
        updateStatus(I18n.t(S.common_preparing), false, false);
        take.view.evaluateJavascript("window.terminalConnected && window.terminalConnected()", ok -> {
            if (!active(take)) return;
            if (!"true".equals(ok)) { fail(take, S.term_record_disconnected); return; }
            worker.execute(() -> capture(take));
        });
    }

    private void capture(Take take) {
        try {
            take.clip.capture(new TerminalMicrophone(), seconds ->
                activity.runOnUiThread(() -> progress(take, seconds)));
        } catch (IOException | RuntimeException e) {
            activity.runOnUiThread(() -> fail(take, S.term_record_failed));
        }
    }

    private void progress(Take take, int seconds) {
        if (!active(take) || take.clip.sending()) return;
        boolean live = seconds < TerminalRecording.MAX_SECONDS;
        String time = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
        updateStatus(I18n.t(live ? S.term_record_elapsed : S.term_record_ready, time), live, true);
    }

    private void updateStatus(String text, boolean live, boolean canSend) {
        status.setText(text);
        status.setTextColor(live ? 0xFFFF8484 : 0xFFE6EDF3);
        send.setEnabled(canSend);
        send.setAlpha(canSend ? 1f : 0.45f);
    }

    private void send() {
        Take take = current;
        if (take == null || !active(take) || !take.clip.requestSend()) return;
        updateStatus(I18n.t(S.term_record_sending), false, false);
        // Queued behind capture, so the microphone is released even if the write fails.
        worker.execute(() -> {
            if (SessionManager.getRunningSession(instanceId) != take.session) {
                activity.runOnUiThread(() -> fail(take, S.term_record_disconnected));
                return;
            }
            try {
                File wav = take.clip.publish(take.session.resources.rtDir());
                if (wav != null) activity.runOnUiThread(() -> paste(take, wav));
            } catch (IOException | RuntimeException e) {
                activity.runOnUiThread(() -> fail(take, S.term_record_send_failed));
            }
        });
    }

    private void paste(Take take, File wav) {
        if (!active(take)) {
            CompletableFuture.runAsync(wav::delete);
            return;
        }
        String path = GuestLaunchSpec.RUNTIME_GUEST_DIR + "/" + wav.getName();
        take.view.evaluateJavascript("window.pasteTerminal && window.pasteTerminal(" + JSONObject.quote(path) + ")", ok -> {
            if (!"true".equals(ok)) {
                CompletableFuture.runAsync(wav::delete);
                fail(take, S.term_record_send_failed);
            } else if (current == take) {
                cancel();
            }
        });
    }

    private void fail(Take take, int message) {
        if (!active(take)) return;
        cancel();
        toast(message);
    }

    private void toast(int message) {
        Toast.makeText(activity, I18n.t(message), Toast.LENGTH_SHORT).show();
    }
}
