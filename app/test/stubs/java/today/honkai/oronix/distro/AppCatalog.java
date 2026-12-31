package today.honkai.oronix.distro;

import android.content.Context;

public class AppCatalog {
    public static final class LinuxApp {
        public final String key = "test.desktop", name = "Test";
        public final String execClean;

        public LinuxApp(String command) { execClean = command; }
    }

    public static String buildLaunchScript(Context ctx, Instance inst, LinuxApp app) {
        return app.execClean;
    }
}
