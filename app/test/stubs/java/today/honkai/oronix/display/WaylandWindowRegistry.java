package today.honkai.oronix.display;

import android.graphics.Bitmap;
import today.honkai.oronix.platform.SessionManager;

public final class WaylandWindowRegistry {
    public static WindowTaskMatcher.PendingRegistration registerPendingLaunch(
            long generation, SessionManager.InstanceSession session, String appKey,
            String wmClass, String execBase, String title, Bitmap icon) {
        return () -> {};
    }
}
