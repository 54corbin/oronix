package today.honkai.oronix.input;

import android.app.Activity;
import android.graphics.Rect;
import android.view.View;
import today.honkai.oronix.display.ExternalDisplayLogic;

/**
 * Minimal host contract allowing WaylandImeController to drive Android IME,
 * zwp_text_input_v3, and hardware-keyboard X11 IME coexistence identically for
 * both WaylandActivity and TouchpadControllerActivity.
 */
public interface WaylandImeHost {
    Activity getHostActivity();
    int getImeWinId();
    View getImeTargetView();
    void sendSyntheticKey(int evdev, boolean shift);

    /** Sends a plain evdev key without inheriting or consuming virtual rail modifiers. */
    default void sendPlainKey(int evdev, boolean shift) {
        sendSyntheticKey(evdev, shift);
    }

    /** Sends an isolated evdev chord without consuming virtual rail modifiers (for deferred X11 ordering). */
    default void sendIsolatedChordNoConsume(int evdev, int chordMods) {
        sendSyntheticKey(evdev, (chordMods & ModifierRailLogic.MOD_SHIFT) != 0);
    }

    /** Consumes one-shot/held virtual rail modifiers immediately after scheduling a shortcut key. */
    default void consumeVirtualModifiersAfterKey() {}

    /** Optional callback for hosts using an integrated toolbar keyboard button instead of a floating button. */
    default void onImeButtonStateChanged(boolean active) {}

    /** Optional floating-button viewport hooks (implemented only by WaylandActivity). */
    default int getImeGestureInsetLeft() { return 0; }
    default int getImeGestureInsetRight() { return 0; }
    default int getImeOverlayBottomInset() { return 0; }
    default void setImeButtonExclusionRect(Rect rect) {}

    /** Host hook for physical-keyboard IME suppression policy ("direct" or "android_ime"). */
    default String getHwKbdMode() { return ExternalDisplayLogic.HW_KBD_ANDROID_IME; }

    /** Host hook for single-screen physical-keyboard IME window policy ("off", "manual", or "auto"). */
    default String getHwKbdImeWindowMode() { return ImePolicyLogic.HW_KBD_IME_WIN_OFF; }

    /** False when the guest is drawn on another display, where the caret means nothing to the IME. */
    default boolean reportsCursorAnchor() { return true; }

    /** Active virtual modifier bitmask (ModifierRailLogic.MOD_*) for soft-IME shortcut routing. */
    default int getActiveVirtualModMask() { return 0; }
}
