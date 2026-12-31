package today.honkai.oronix.display;

import today.honkai.oronix.input.ImeEditor;

/**
 * Abstraction for the active display host of a Wayland window (either a local
 * WaylandActivity on Display 0 or ExternalDisplayController projecting via Presentation).
 */
interface WaylandWindowHost {
    boolean isHostAlive();

    void onHostTitleChanged(int winId, String title);
    void onHostClientSizeChanged(int winId, int w, int h);
    void onHostRequestVsync(int winId);

    void onHostPopupOpen(int winId, int popupId, int x, int y, int w, int h);
    void onHostPopupClose(int winId, int popupId);

    void onHostEditorChanged(int winId, ImeEditor editor);

    void onHostPointerLockChanged(int winId, boolean locked);
}
