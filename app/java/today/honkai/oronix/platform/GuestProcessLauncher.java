package today.honkai.oronix.platform;

import android.content.Context;
import today.honkai.oronix.PtyBridge;

/** Launches guest processes. Callers own the returned fd and child process. */
public final class GuestProcessLauncher {
    private GuestProcessLauncher() {}

    public static final class SpawnedProcess {
        public final int fd;
        public final int pid;

        SpawnedProcess(int fd, int pid) {
            this.fd = fd;
            this.pid = pid;
        }
    }

    public static boolean isAvailable(Context ctx) {
        return JanuxBinary.file(ctx) != null;
    }

    public static SpawnedProcess spawnPty(Context ctx, String rootfsPath, String shellPath, String cmd,
                                         String[] binds, boolean fakeRoot, String username, int cols, int rows) {
        String janux = JanuxBinary.path(ctx);
        if (janux.isEmpty()) return null;
        String[] launchBinds = JanuxArgvBuilder.prepareBinds(binds);
        if (launchBinds == null) return null;
        String[] argv = JanuxArgvBuilder.build(janux, rootfsPath, shellPath, cmd, launchBinds, fakeRoot, username);
        if (argv == null) return null;
        String[] envp = GuestEnvProbe.buildLaunchEnv(rootfsPath, launchBinds);
        if (envp == null) return null;
        return normalize(PtyBridge.spawn(janux, argv, envp, cols, rows));
    }

    public static SpawnedProcess spawnPipe(Context ctx, String rootfsPath, String shellPath, String cmd,
                                          String[] binds, boolean fakeRoot, String username) {
        if (cmd == null) return null;
        String janux = JanuxBinary.path(ctx);
        if (janux.isEmpty()) return null;
        String[] launchBinds = JanuxArgvBuilder.prepareBinds(binds);
        if (launchBinds == null) return null;
        String[] argv = JanuxArgvBuilder.build(janux, rootfsPath, shellPath, cmd, launchBinds, fakeRoot, username);
        if (argv == null) return null;
        String[] envp = GuestEnvProbe.buildLaunchEnv(rootfsPath, launchBinds);
        if (envp == null) return null;
        return normalize(PtyBridge.spawnPipe(janux, argv, envp));
    }

    private static SpawnedProcess normalize(int[] pair) {
        if (pair == null || pair.length == 0 || pair[0] < 0) return null;
        if (pair.length < 2 || pair[1] <= 0) {
            PtyBridge.closeFd(pair[0]);
            return null;
        }
        return new SpawnedProcess(pair[0], pair[1]);
    }
}
