package today.honkai.oronix.distro;

import android.content.Context;
import android.graphics.Bitmap;

public class AppCatalog {
    public static final class LinuxApp {
        public final String key = "test.desktop", name = "Test";
        public final String execClean, wmClass = "", execBase = "bash";
        public final boolean desktopWm = false;

        public LinuxApp(String command) { execClean = command; }
    }

    public static LinuxApp findApp(Instance inst, String key) {
        return inst.app != null && inst.app.key.equals(key) ? inst.app : null;
    }

    public static Bitmap getCachedIcon(Context ctx, Instance inst, LinuxApp app) { return null; }
    public static Bitmap makeMonogram(String name, int size) { return new Bitmap(); }

    public static String buildLaunchScript(Context ctx, Instance inst, LinuxApp app) {
        return app.execClean;
    }
}
