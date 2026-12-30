package today.honkai.oronix.core;

import android.content.Context;
import android.content.res.AssetManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Android asset bridge and atomic rootfs synchronization for {@link GuestScriptAssets}.
 */
public final class GuestScriptSync {
    private static final String TAG = "Oronix.Scripts";

    private GuestScriptSync() {}

    /** Wires {@link GuestScriptAssets} to Android {@link AssetManager} with zero cold-start I/O. */
    public static void init(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        AssetManager am = (app != null ? app : ctx).getAssets();
        GuestScriptAssets.init(new GuestScriptAssets.AssetSource() {
            @Override
            public InputStream open(String relPath) throws IOException {
                return am.open("scripts/" + relPath);
            }

            @Override
            public List<String> list(String subdir) throws IOException {
                String[] names = am.list("scripts/" + subdir);
                if (names == null || names.length == 0) return Collections.emptyList();
                return Arrays.asList(names);
            }
        });
    }

    /**
     * Atomically syncs all {@code bin/*.sh} script assets into {@code <rootfs>/etc/oronix/scripts/}
     * with mode {@code 0755} and prunes stale {@code *.sh} regular files or symlinks.
     */
    public static void ensureGuestScriptsSynced(Context ctx, File rootfs) {
        if (!GuestScriptAssets.isInitialized() && ctx != null) {
            init(ctx);
        }
        if (rootfs == null || PosixFs.isSymlink(rootfs) || !rootfs.isDirectory()) return;
        try {
            String canonRoot = rootfs.getCanonicalPath();
            String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + File.separator);
            File etcDir = new File(rootfs, "etc");
            File oronixDir = new File(etcDir, "oronix");
            File scriptsDir = new File(oronixDir, "scripts");
            if (!PosixFs.ensureSafeSubdir(etcDir, rootPrefix, 0755)
                    || !PosixFs.ensureSafeSubdir(oronixDir, rootPrefix, 0755)
                    || !PosixFs.ensureSafeSubdir(scriptsDir, rootPrefix, 0755)) {
                return;
            }
            try { Os.chmod(oronixDir.getPath(), 0755); } catch (Throwable ignored) {}
            try { Os.chmod(scriptsDir.getPath(), 0755); } catch (Throwable ignored) {}

            List<String> binScripts = GuestScriptAssets.listBinScripts();
            for (String name : binScripts) {
                syncSingleScript(scriptsDir, name);
            }

            Set<String> expected = new HashSet<>(binScripts);
            File[] entries = scriptsDir.listFiles();
            if (entries != null) {
                for (File entry : entries) {
                    if (entry == null) continue;
                    String entryName = entry.getName();
                    if (!entryName.endsWith(".sh") || expected.contains(entryName)) continue;
                    PosixFs.removeIfFileOrSymlink(entry);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed syncing guest scripts", t);
        }
    }

    private static void syncSingleScript(File scriptsDir, String name) {
        String content = GuestScriptAssets.load(GuestScriptAssets.SUBDIR_BIN + "/" + name);
        byte[] want = content.getBytes(StandardCharsets.UTF_8);
        File dst = new File(scriptsDir, name);
        try {
            StructStat st = Os.lstat(dst.getPath());
            if (OsConstants.S_ISREG(st.st_mode)) {
                if (st.st_size == want.length) {
                    byte[] cur = Files.readAllBytes(dst.toPath());
                    if (Arrays.equals(cur, want)) {
                        if ((st.st_mode & 0777) != 0755) {
                            try { Os.chmod(dst.getPath(), 0755); } catch (Throwable ignored) {}
                        }
                        return;
                    }
                }
            } else if (OsConstants.S_ISLNK(st.st_mode)) {
                try {
                    Os.remove(dst.getPath());
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.ENOENT) return;
                }
            } else {
                return;
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) return;
        } catch (Throwable t) {
            Log.w(TAG, "Failed inspecting guest script " + name, t);
            return;
        }

        File tmp = new File(scriptsDir, "." + name + ".oronix."
            + PosixFs.TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
        boolean created = false;
        try {
            try (OutputStream out = Files.newOutputStream(tmp.toPath(),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                out.write(want);
            }
            Os.chmod(tmp.getPath(), 0755);
            Os.rename(tmp.getPath(), dst.getPath());
        } catch (Throwable t) {
            if (created) PosixFs.removeIfFileOrSymlink(tmp);
            Log.w(TAG, "Failed writing guest script " + name, t);
        }
    }
}
