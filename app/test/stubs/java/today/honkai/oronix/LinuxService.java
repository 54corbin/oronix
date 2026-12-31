package today.honkai.oronix;

import android.content.Context;
import java.util.function.Consumer;

public class LinuxService {
    public static void ensureInstanceRunning(Context ctx, String id, Consumer<Boolean> callback) {
        callback.accept(true);
    }
}
