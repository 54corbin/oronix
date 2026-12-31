package today.honkai.oronix.platform;

import android.content.Context;
import java.util.Map;
import java.util.function.Supplier;
import today.honkai.oronix.PtyBridge;

/** Prepares launch inputs before the caller commits to creating a child. */
public final class GuestProcessLauncher {
    private final String janux;
    private final String[] argv, envp;

    private GuestProcessLauncher(String janux, String[] argv, String[] envp) {
        this.janux = janux;
        this.argv = argv;
        this.envp = envp;
    }

    private static GuestProcessLauncher shell(Context ctx, GuestLaunchSpec spec, String cmd) {
        String janux = JanuxBinary.path(ctx);
        String[] argv = JanuxArgvBuilder.build(janux, spec, cmd);
        if (argv == null) return null;
        String[] envp = GuestEnvProbe.buildLaunchEnv(spec);
        return envp == null ? null : new GuestProcessLauncher(janux, argv, envp);
    }

    static Supplier<GuestProcess> preparePty(Context ctx, GuestLaunchSpec spec, String cmd, int cols, int rows) {
        GuestProcessLauncher launch = shell(ctx, spec, cmd);
        return launch == null ? null : () -> GuestProcess.adopt(
            PtyBridge.spawn(launch.janux, launch.argv, launch.envp, cols, rows));
    }

    /** Probe the filesystem and display now so cancellation can be checked just before fork. */
    static Supplier<GuestProcess> preparePipe(Context ctx, GuestLaunchSpec spec, String cmd) {
        GuestProcessLauncher launch = cmd == null ? null : shell(ctx, spec, cmd);
        return launch == null ? null : () -> GuestProcess.adopt(launch.forkPipe());
    }

    private int[] forkPipe() {
        return PtyBridge.spawnPipe(janux, argv, envp);
    }

    static SpawnedProcess spawnPty(Context ctx, GuestLaunchSpec spec, String cmd, int cols, int rows) {
        GuestProcessLauncher launch = shell(ctx, spec, cmd);
        return launch == null ? null : normalize(PtyBridge.spawn(launch.janux, launch.argv, launch.envp, cols, rows));
    }

    public static final class SpawnedProcess {
        public final int fd;
        public final int pid;

        private SpawnedProcess(int[] pair) {
            this.fd = pair[0];
            this.pid = pair[1];
        }
    }

    public static SpawnedProcess spawnPipe(Context ctx, GuestLaunchSpec spec, String cmd) {
        GuestProcessLauncher launch = cmd == null ? null : shell(ctx, spec, cmd);
        return launch == null ? null : normalize(launch.forkPipe());
    }

    public static SpawnedProcess spawnDirectPipe(Context ctx, GuestLaunchSpec spec,
                                                 String[] guestArgv, String prependPath,
                                                 Map<String, String> extraEnv) {
        String janux = JanuxBinary.path(ctx);
        String[] argv = JanuxArgvBuilder.buildDirect(janux, spec, guestArgv);
        if (argv == null) return null;
        String[] envp = GuestEnvBuilder.buildMinimalEnv(spec, prependPath, extraEnv);
        if (envp == null) return null;
        return normalize(PtyBridge.spawnPipe(janux, argv, envp));
    }

    private static SpawnedProcess normalize(int[] pair) {
        return pair == null ? null : new SpawnedProcess(pair);
    }
}
