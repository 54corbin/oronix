package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import java.util.function.Consumer;
import today.honkai.oronix.platform.SessionManager;

public class LinuxService {
    public static void ensureInstanceRunning(Context ctx, String id, Consumer<SessionManager.InstanceSession> callback) {
        SessionManager.InstanceSession captured = SessionManager.getRunningSession(id);
        ((Activity) ctx).runOnUiThread(() -> callback.accept(captured));
    }
}
