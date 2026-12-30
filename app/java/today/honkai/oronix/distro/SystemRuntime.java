package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.TarGzExtractor;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.platform.GuestCommandRunner;
import today.honkai.oronix.platform.RuntimeAbiProbe;

/**
 * The device's Nix runtime: shared {@code /nix}, the core environment and the packages channel. It is set
 * up once, before any instance exists: the seed's Nix fetches the channel and installs core from it, then
 * the seed is deleted. Oronix runs its own Nix commands in the runner rootfs, which links core and binds
 * shared {@code /nix} as an instance does but is not one.
 */
public final class SystemRuntime {
    /** A run of {@link #initialize} on its own thread; at most one runs at a time in the process. */
    public static final class Setup {
        public final HttpClient.CancelToken cancel = new HttpClient.CancelToken();
        public volatile String stage = "";
        public volatile boolean running = true;
        /** Why the run stopped, unless it finished or was cancelled. */
        public volatile Throwable failure;
    }

    private static volatile Setup setup;

    private SystemRuntime() {}

    /** The last setup run, or {@code null} if none was started or the last one was cancelled. */
    public static Setup setup() {
        return setup;
    }

    /** Starts {@link #initialize} on a background thread unless a run is already going. */
    public static synchronized void startSetup(Context ctx) {
        if (setup != null && setup.running) return;
        Setup s = new Setup();
        setup = s;
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                initialize(app, s.cancel, (text, pct) -> s.stage = text);
            } catch (Throwable e) {
                if (s.cancel.isCancelled()) setup = null;
                else s.failure = e;
            } finally {
                s.running = false;
            }
        }, "OronixSetup");
        t.setDaemon(true);
        t.start();
    }

    /** Whether core is installed and the packages channel has a root. */
    public static boolean isReady(Context ctx) {
        try {
            return SharedNixStore.isCoreInstalled(ctx)
                && SharedNixStore.channel(ctx, ChannelLogic.PACKAGES).current() != null;
        } catch (IOException e) {
            return false;
        }
    }

    /** The runner rootfs with its links and configuration brought up to date. */
    public static File runner(Context ctx) throws IOException {
        File rootfs = new File(ctx.getApplicationContext().getFilesDir(), "runner");
        GuestFsSync.syncRunner(ctx, rootfs);
        return rootfs;
    }

    /** The proxy the runner's commands use: the global one. */
    public static String proxy(Context ctx) {
        return PrefsStore.getProxy(ctx);
    }

    /**
     * Installs core from the seed when it is absent, then moves the packages channel to its latest root.
     * Running it again repeats only what is missing.
     */
    public static void initialize(Context ctx, HttpClient.CancelToken cancel,
                                  InstanceProvisioner.InstallListener listener) throws IOException {
        InstanceProvisioner.ensureSupportedRuntimeAbi(ctx);
        SharedNixStore.ensureSharedNix(ctx);
        InstanceProvisioner.provisionRootfs(new File(ctx.getApplicationContext().getFilesDir(), "runner"));
        if (!SharedNixStore.isCoreInstalled(ctx)) {
            installCore(ctx, cancel, listener);
        } else {
            SharedNixStore.refreshPackages(ctx, cancel, listener);
        }
    }

    private static void installCore(Context ctx, HttpClient.CancelToken cancel,
                                    InstanceProvisioner.InstallListener listener) throws IOException {
        String abi = RuntimeAbiProbe.runtimeAbiStatus(ctx).effectiveAbi;
        File tar = new File(ctx.getApplicationContext().getCacheDir(), "oronix-seed.tar.gz");
        File seed = SharedNixStore.seedDir(ctx);
        try {
            downloadSeed(ctx, abi, tar, cancel, listener);
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    PosixFs.deleteRecursive(seed);
                    if (!seed.mkdirs()) throw new IOException(I18n.t(S.distro_err_save_cache));
                    TarGzExtractor.extract(tar, seed, (done, total, files) ->
                        listener.onStage(I18n.t(S.distro_stage_extracting_files, files), 35));
                    File manifest = new File(seed, CoreEnvLogic.SEED_MANIFEST_NAME);
                    if (!PosixFs.isValidRegularFile(manifest, CoreEnvLogic.MAX_SEED_MANIFEST_BYTES)) {
                        throw new IOException("Seed lacks " + CoreEnvLogic.SEED_MANIFEST_NAME);
                    }
                    CoreEnvLogic.validateSeedManifest(PosixFs.readTrimmed(manifest), MirrorLogic.nixSystemForAbi(abi));
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            PosixFs.removeIfFileOrSymlink(tar);
            ChannelStore.Channel channel = SharedNixStore.refreshPackages(ctx, cancel, listener);
            listener.onStage(I18n.t(S.distro_stage_install_core), 60);
            File rootfs = runner(ctx);
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    GuestCommandRunner.runGuestCmdChecked(ctx, rootfs, proxy(ctx),
                        ChannelLogic.buildLinkCmd(
                            Collections.singletonMap(CoreEnvLogic.CORE_GUEST_PATH, channel.output(CoreEnvLogic.CORE_ATTR)),
                            null, NixCommonLogic.FLAKE_FETCH_CONNECT_TIMEOUT_SEC,
                            NixCommonLogic.FLAKE_FETCH_STALLED_TIMEOUT_SEC),
                        cancel, line -> listener.onStage(line, 60));
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            if (!SharedNixStore.isCoreInstalled(ctx)) throw new IOException("Core environment missing after install");
        } finally {
            PosixFs.removeIfFileOrSymlink(tar);
            PosixFs.deleteRecursive(seed);
        }
        AppLogStore.append("system", AppLogStore.CAT_EVENT, "distro", "Core environment installed");
    }

    private static void downloadSeed(Context ctx, String abi, File dest, HttpClient.CancelToken cancel,
                                     InstanceProvisioner.InstallListener listener) throws IOException {
        String sha = MirrorLogic.seedSha256(abi);
        String url = MirrorLogic.seedUrl(abi);
        if (sha.isEmpty() || url.isEmpty()) throw new IOException(RuntimeAbiProbe.unsupportedAbiMessage(ctx));
        VerifiedFetch.downloadVerifiedFileWithMirrors(ctx, url, dest,
            new VerifiedFetch.MirrorOptions()
                .requireHttpsCandidate(true)
                .allFailedMessage(I18n.t(S.distro_err_seed_download)),
            new VerifiedFetch.DownloadOptions(MirrorLogic.MAX_SEED_TAR_BYTES)
                .expectedSha256(sha)
                .progress((done, total) -> listener.onStage(total > 0
                    ? I18n.t(S.distro_stage_dl_progress, done / 1048576.0, total / 1048576.0)
                    : I18n.t(S.distro_stage_dl_progress_unknown, done / 1048576.0),
                    total > 0 ? (int) Math.min(30L, (done * 30L) / total) : 15)),
            cancel);
    }
}
