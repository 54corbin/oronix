package today.honkai.oronix.platform;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import java.io.File;

public final class JanuxBinary {
    private JanuxBinary() {}

    public static File file(Context ctx) {
        if (ctx == null) return null;
        Context appCtx = ctx.getApplicationContext();
        ApplicationInfo info = (appCtx != null ? appCtx : ctx).getApplicationInfo();
        if (info == null) return null;
        String libDir = info.nativeLibraryDir;
        if (libDir == null || libDir.isEmpty()) return null;
        return new File(libDir, "libjanux.so");
    }

    public static String path(Context ctx) {
        File f = file(ctx);
        return f != null ? f.getPath() : "";
    }
}
