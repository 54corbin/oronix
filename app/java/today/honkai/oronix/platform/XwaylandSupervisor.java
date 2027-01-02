package today.honkai.oronix.platform;

import android.content.Context;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.x11.X11ImeBridge;

/**
 * Per-instance {@code xwayland-satellite} display server supervisor: startup, display discovery,
 * crash monitoring with bounded restart backoff, Wayland-restart recovery, and teardown.
 */
final class XwaylandSupervisor {
    private static final String TAG = "Oronix";
    private static final String XWL_READY_PREFIX = "Connected to Xwayland on ";
    private static final long CRASH_UPTIME_RESET_MS = 10_000L;
    private static final long[] RESTART_BACKOFF_MS = { 250L, 500L, 1000L, 2000L };

    private static final String[] BIN_DIRS = {
        "/usr/bin", "/bin", "/usr/local/bin", "/root/.nix-profile/bin",
        InstanceProvisioner.RUNTIME_STATE + "/bin", "/nix/var/nix/profiles/default/bin"
    };

    private enum Phase { STARTING, READY, STOPPING }

    // The reader owns the display and its files until retired completes. Replacement and
    // close wait on it under lock. The reader and compositor callbacks never take lock.
    private final class Run {
        final GuestProcess process;
        final long waylandGen;
        final long startElapsedMs = SystemClock.elapsedRealtime();
        final CountDownLatch ready = new CountDownLatch(1);
        final CompletableFuture<Void> retired = new CompletableFuture<>();
        volatile Phase phase = Phase.STARTING;
        volatile String display;
        long restartAfter;

        Run(GuestProcess process, long waylandGen) {
            this.process = process;
            this.waylandGen = waylandGen;
        }

        synchronized void discovered(String name) {
            display = name; // Even a late announcement identifies files we must clean.
            if (phase == Phase.STARTING) phase = Phase.READY;
            ready.countDown();
        }

        void stop() {
            synchronized (this) {
                phase = Phase.STOPPING;
                ready.countDown();
            }
            if (process.requestStop()) ReliabilityMonitor.markUserKilledPid(process.pid());
        }

        boolean awaitReady(long timeoutMs) {
            try {
                ready.await(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return phase == Phase.READY && current == this && !process.hasExited();
        }

        String socketPath() {
            return display == null ? null : new File(rootfs, "tmp/.X11-unix/X" + display.substring(1)).getAbsolutePath();
        }

        void cleanupFiles() {
            if (display != null) {
                File sock = new File(socketPath());
                X11ImeBridge.closeSocket(sock.getAbsolutePath());
                new File(rootfs, "tmp/.X" + display.substring(1) + "-lock").delete();
                sock.delete();
            }
            cleanStaleSockets(rtDir);
        }
    }

    private final Context appCtx;
    private final String instanceId;
    private final File rootfs;
    private final boolean fakeRoot;
    private final String username;
    private final File rtDir;
    private final String[] binds;
    private volatile WaylandSession session;
    private final Object lock = new Object();

    private volatile Run current;
    private int consecutiveCrashes;

    XwaylandSupervisor(Context ctx, String instanceId, File rootfs, boolean fakeRoot,
                       String username, File rtDir, String[] binds, WaylandSession session) {
        this.appCtx = ctx != null ? ctx.getApplicationContext() : null;
        this.instanceId = instanceId;
        this.rootfs = rootfs;
        this.fakeRoot = fakeRoot;
        this.username = username;
        this.rtDir = rtDir;
        this.binds = binds;
        this.session = session;
    }

    private static String findGuestBin(File rootfs, String name) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        for (String dir : BIN_DIRS) {
            String cand = dir + "/" + name;
            File f = GuestPathResolver.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) return cand;
        }
        return null;
    }

    static void cleanStaleSockets(File rtDir) {
        if (rtDir == null) return;
        File[] files = rtDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().startsWith("xwls-")) f.delete();
        }
    }

    private static String parseDisplay(String line) {
        int idx = line.indexOf(XWL_READY_PREFIX);
        if (idx < 0) return null;
        int p = idx + XWL_READY_PREFIX.length();
        if (p >= line.length() || line.charAt(p) != ':') return null;
        int end = p + 1;
        while (end < line.length() && Character.isDigit(line.charAt(end)) && end - p <= 5) end++;
        return end > p + 1 ? line.substring(p, end) : null;
    }

    private boolean canStart(long generation, BooleanSupplier active) {
        WaylandSession owner = session;
        return owner != null && active.getAsBoolean() && owner.sameRun(generation);
    }

    boolean ensureReady(long generation, BooleanSupplier active) {
        if (!canStart(generation, active)) return false;
        long remainingMs = 1500;
        Run cur = current;
        Run missing = null;
        if (cur != null && cur.waylandGen == generation && !cur.process.hasExited()) {
            if (!cur.awaitReady(remainingMs) || !canStart(generation, active)) return false;
            if (PosixFs.isSocketNoFollow(new File(cur.socketPath()))) {
                return current == cur && cur.phase == Phase.READY && !cur.process.hasExited()
                    && canStart(generation, active);
            }
            missing = cur;
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "xwayland",
                "Xwayland socket missing on host; respawning xwayland-satellite");
        } else if (cur != null && cur.waylandGen == generation) {
            cur.retired.join();
            long delay = Math.min(cur.restartAfter - SystemClock.elapsedRealtime(), remainingMs / 2);
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                remainingMs -= delay;
            }
        }

        Run started;
        synchronized (lock) {
            if (!canStart(generation, active)) return false;
            if (current != null && (current == missing || current.waylandGen != generation)) {
                retireLocked();
                consecutiveCrashes = 0;
            }
            if (current != null && current.process.hasExited()) {
                current.retired.join();
                current = null;
            }
            if (current == null && canStart(generation, active)) {
                spawnLocked(generation, active);
                if (current != null && !canStart(generation, active)) retireLocked();
            }
            started = current;
        }
        return started != null && started.awaitReady(remainingMs) && canStart(generation, active);
    }

    private void retireLocked() {
        Run old = current;
        current = null;
        if (old == null) return;
        old.stop();
        old.retired.join();
    }

    private void spawnLocked(long waylandGen, BooleanSupplier active) {
        String sat = findGuestBin(rootfs, "xwayland-satellite");
        String xwl = sat != null ? findGuestBin(rootfs, "Xwayland") : null;
        if (sat == null || xwl == null) return;

        if (!rtDir.isDirectory()) {
            rtDir.mkdirs();
            try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
        }
        cleanStaleSockets(rtDir);
        File x11Dir = new File(rootfs, "tmp/.X11-unix");
        x11Dir.mkdirs();
        try { Os.chmod(x11Dir.getPath(), 01777); } catch (Throwable ignored) {}

        String xwlDir = xwl.substring(0, xwl.lastIndexOf('/'));
        String prependPath = ("/usr/bin".equals(xwlDir) || "/bin".equals(xwlDir)) ? null : xwlDir;
        Map<String, String> env = new LinkedHashMap<>();
        env.put("WAYLAND_DISPLAY", "wayland-0");
        env.put("RUST_LOG", "info");
        if (!canStart(waylandGen, active)) return;
        GuestLaunchSpec spec = GuestLaunchSpec.forDirect(rootfs.getAbsolutePath(), binds, fakeRoot, username);
        GuestProcess proc = null;
        try {
            proc = GuestProcessLauncher.spawnDirectPipe(
                appCtx, spec, new String[] { sat, "-glamor", "none", "-nolisten", "tcp" }, prependPath, env);
            if (proc == null) {
                Log.w(TAG, "Failed to spawn xwayland-satellite for " + instanceId);
                return;
            }
            Run run = new Run(proc, waylandGen);
            Thread reader = new Thread(() -> readLoop(run), "Xwl-" + instanceId);
            reader.setDaemon(true);
            reader.start();
            current = run;
        } catch (Throwable failure) {
            if (proc != null) proc.close();
            cleanStaleSockets(rtDir);
            throw failure;
        }
    }

    private void readLoop(Run run) {
        StringBuilder tail = new StringBuilder();
        try {
            run.process.readLines(line -> {
                if (run.display == null) {
                    String parsed = parseDisplay(line);
                    if (parsed != null) run.discovered(parsed);
                }
                AppLogStore.append(instanceId, AppLogStore.CAT_APP, "xwayland", line);
                if (tail.length() > 1500) tail.delete(0, tail.length() - 900);
                if (tail.length() > 0) tail.append('\n');
                tail.append(line);
            });
        } finally {
            try {
                long detailed = run.process.awaitExit();
                run.ready.countDown();
                run.cleanupFiles();
                WaylandSession owner = session;
                if (run.phase != Phase.STOPPING && owner != null && owner.sameRun(run.waylandGen)) {
                    recordCrash(run, detailed, tail);
                }
            } finally {
                run.retired.complete(null);
            }
        }
    }

    private void recordCrash(Run run, long detailed, StringBuilder tail) {
        long now = SystemClock.elapsedRealtime();
        consecutiveCrashes = now - run.startElapsedMs >= CRASH_UPTIME_RESET_MS
            ? 1 : Math.min(consecutiveCrashes + 1, RESTART_BACKOFF_MS.length);
        run.restartAfter = now + RESTART_BACKOFF_MS[consecutiveCrashes - 1];
        int rc = PtyBridge.exitCodeOf(detailed);
        Log.w(TAG, "xwayland-satellite exited unexpectedly for " + instanceId
            + " (code=" + rc + ", crashes=" + consecutiveCrashes + ")");
        AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "xwayland",
            "xwayland-satellite exited unexpectedly (code=" + rc + ")");
        if (rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(run.process.pid())) {
            ReliabilityMonitor.recordSigkill(appCtx, "xwayland-satellite", instanceId,
                detailed, false, false, tail.toString());
        }
    }

    void markUserStoppedBeforeWaylandRestart() {
        // The compositor must not take the lock held across spawn/kill. In-flight spawns
        // recheck their generation before releasing the lock.
        Run cur = current;
        if (cur != null) cur.stop();
    }

    int activePid() {
        Run cur = activeProcess();
        return cur != null ? cur.process.pid() : -1;
    }

    private Run activeProcess() {
        Run cur = current;
        WaylandSession owner = session;
        return cur != null && cur.phase != Phase.STOPPING && !cur.process.hasExited()
            && owner != null && owner.isCurrent(cur.waylandGen) ? cur : null;
    }

    String display() {
        Run cur = activeProcess();
        return cur != null ? cur.display : null;
    }

    String socketPath() {
        Run cur = activeProcess();
        return cur != null ? cur.socketPath() : null;
    }

    void close() {
        synchronized (lock) {
            session = null;
            retireLocked();
        }
    }
}
