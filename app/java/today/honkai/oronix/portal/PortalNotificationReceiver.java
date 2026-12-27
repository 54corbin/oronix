package today.honkai.oronix.portal;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import today.honkai.oronix.MainActivity;

/**
 * Non-exported {@link BroadcastReceiver} handling action-button and swipe-dismiss callbacks
 * for desktop notifications posted by {@link PortalNotification}, plus a static activity-safe
 * click handler invoked from {@link PortalActivity} to avoid Android 12+ notification trampolines.
 *
 * Every callback is authenticated with the live session's 128-bit {@code callbackNonce} before
 * emitting D-Bus {@code ActionInvoked} / {@code NotificationClosed} signals off the main thread.
 */
public final class PortalNotificationReceiver extends BroadcastReceiver {
    static final String ACTION_CLICK = "today.honkai.oronix.portal.NOTIF_CLICK";
    static final String ACTION_BUTTON = "today.honkai.oronix.portal.NOTIF_BUTTON";
    static final String ACTION_DISMISS = "today.honkai.oronix.portal.NOTIF_DISMISS";

    static final String EXTRA_INSTANCE_ID = "instance_id";
    static final String EXTRA_NONCE = "nonce";
    static final String EXTRA_ENTRY_KEY = "entry_key";
    static final String EXTRA_GENERATION = "generation";
    static final String EXTRA_BUTTON_INDEX = "button_index";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (action == null) return;
        String instanceId = intent.getStringExtra(EXTRA_INSTANCE_ID);
        String nonce = intent.getStringExtra(EXTRA_NONCE);
        long entryId = intent.getLongExtra(EXTRA_ENTRY_KEY, 0L);
        int generation = intent.getIntExtra(EXTRA_GENERATION, -1);
        if (instanceId == null || instanceId.isEmpty() || nonce == null || entryId <= 0L || generation < 0) {
            return;
        }
        PortalNotification mgr = PortalNotification.findInstance(instanceId);
        if (mgr == null || !mgr.verifyNonce(nonce)) {
            return;
        }
        if (ACTION_CLICK.equals(action)) {
            mgr.handleClick(entryId, generation);
        } else if (ACTION_BUTTON.equals(action)) {
            int btnIdx = intent.getIntExtra(EXTRA_BUTTON_INDEX, -1);
            if (btnIdx >= 0) {
                mgr.handleButton(entryId, generation, btnIdx);
            }
        } else if (ACTION_DISMISS.equals(action)) {
            mgr.handleDismiss(entryId, generation);
        }
    }

    /** Android 12+ compliant notification click dispatch invoked directly from {@link PortalActivity}. */
    static void handleNotificationClick(Activity host, Intent intent) {
        if (host == null || intent == null) return;
        String instanceId = intent.getStringExtra(EXTRA_INSTANCE_ID);
        String nonce = intent.getStringExtra(EXTRA_NONCE);
        long entryId = intent.getLongExtra(EXTRA_ENTRY_KEY, 0L);
        int generation = intent.getIntExtra(EXTRA_GENERATION, -1);
        if (instanceId == null || instanceId.isEmpty() || nonce == null || entryId <= 0L || generation < 0) {
            return;
        }
        PortalNotification mgr = PortalNotification.findInstance(instanceId);
        if (mgr == null || !mgr.verifyNonce(nonce)) {
            return;
        }
        if (mgr.handleClick(entryId, generation)) {
            bringMainForward(host);
        }
    }

    private static void bringMainForward(Activity host) {
        try {
            Intent i = new Intent(host, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            host.startActivity(i);
        } catch (Throwable ignored) {}
    }
}
