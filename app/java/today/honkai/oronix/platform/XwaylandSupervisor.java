package today.honkai.oronix.platform;

import android.content.Context;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    private static final class ProcessState {
        final Context appCtx;
        final String instanceId;
        final File rootfs;
        final File rtDir;
        final int pid;
        final long waylandGen;
        final long startElapsedMs;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final CountDownLatch readyLatch = new CountDownLatch(1);
        volatile String display;
        volatile boolean exited;
        volatile boolean userStopped;

        ProcessState(Context appCtx, String instanceId, File rootfs, File rtDir,
                     int pid, long waylandGen) {
            this.appCtx = appCtx;
            this.instanceId = instanceId;
            this.rootfs = rootfs;
            this.rtDir = rtDir;
            this.pid = pid;
            this.waylandGen = waylandGen;
            this.startElapsedMs = SystemClock.elapsedRealtime();
        }

        void markUserStopped() {
            userStopped = true;
            readyLatch.countDown();
            if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        }

        boolean isDead() {
            return closed.get() || exited;
        }

        boolean awaitReady(long timeoutMs) {
            try {
                return readyLatch.await(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS)
                    && display != null && !isDead();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return display != null && !isDead();
            }
        }

        String socketPath() {
            String disp = display;
            if (isDead() || disp == null || !disp.startsWith(":")) return null;
            return new File(rootfs, "tmp/.X11-unix/X" + disp.substring(1)).getAbsolutePath();
        }

        void cleanupFiles() {
            String disp = display;
            display = null;
            if (disp != null && disp.startsWith(":")) {
                String num = disp.substring(1);
                File sock = new File(rootfs, "tmp/.X11-unix/X" + num);
                X11ImeBridge.closeSocket(sock.getAbsolutePath());
                new File(rootfs, "tmp/.X" + num + "-lock").delete();
                sock.delete();
            }
            cleanStaleSockets(rtDir);
        }

        void close() {
            markUserStopped();
            if (!closed.compareAndSet(false, true)) return;
            exited = true;
            readyLatch.countDown();
            if (reaped.compareAndSet(false, true) && pid > 0) PtyBridge.killGroup(pid, true);
            cleanupFiles();
        }
    }

    private final Context appCtx;
    private final String instanceId;
    private final File rootfs;
    private final boolean fakeRoot;
    private final String username;
    private final File rtDir;
    private final String[] binds;
    private final WaylandSession session;
    private final Object lock = new Object();

    private volatile ProcessState current;
    private volatile boolean closed;
    private int consecutiveCrashes;
    private long nextRestartAllowedElapsedMs;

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

    static String findGuestBin(File rootfs, String name) {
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
        return !closed && active.getAsBoolean() && session.sameRun(generation);
    }

    boolean ensureReady(long generation, BooleanSupplier active) {
        if (!canStart(generation, active)) return false;
        long remainingMs = 1500;
        ProcessState cur = current;
        ProcessState missing = null;
        if (cur != null && cur.waylandGen == generation && !cur.isDead()) {
            if (!cur.awaitReady(remainingMs) || cur != current || cur.userStopped
                    || !canStart(generation, active)) return false;
            String path = cur.socketPath();
            if (path != null && PosixFs.isSocketNoFollow(new File(path))) return true;
            missing = cur;
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "xwayland",
                "Xwayland socket missing on host; respawning xwayland-satellite");
        } else if (cur != null && cur.waylandGen == generation) {
            // Only a crash in this run incurs the existing backoff.
            long delay;
            synchronized (lock) {
                delay = Math.min(nextRestartAllowedElapsedMs - SystemClock.elapsedRealtime(), remainingMs / 2);
            }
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

        ProcessState started;
        synchronized (lock) {
            if (!canStart(generation, active)) return false;
            if (current != null && (current == missing || current.waylandGen != generation)) {
                current.close();
                current = null;
                consecutiveCrashes = 0;
                nextRestartAllowedElapsedMs = 0L;
            }
            if (current == null || current.isDead()) {
                current = spawnLocked(generation, active);
                if (current != null && !canStart(generation, active)) {
                    current.close();
                    current = null;
                }
            }
            started = current;
        }
        return started != null && started.awaitReady(remainingMs) && started == current
            && !started.userStopped && canStart(generation, active);
    }

    private ProcessState spawnLocked(long waylandGen, BooleanSupplier active) {
        String sat = findGuestBin(rootfs, "xwayland-satellite");
        String xwl = sat != null ? findGuestBin(rootfs, "Xwayland") : null;
        if (sat == null || xwl == null) return null;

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
        if (!canStart(waylandGen, active)) return null;
        GuestLaunchSpec spec = GuestLaunchSpec.forDirect(rootfs.getAbsolutePath(), binds, fakeRoot, username);
        GuestProcessLauncher.SpawnedProcess proc = GuestProcessLauncher.spawnDirectPipe(
            appCtx, spec, new String[] { sat, "-glamor", "none", "-nolisten", "tcp" }, prependPath, env);
        if (proc == null) {
            Log.w(TAG, "Failed to spawn xwayland-satellite for " + instanceId);
            return null;
        }
        try {
            ProcessState ps = new ProcessState(appCtx, instanceId, rootfs, rtDir, proc.pid, waylandGen);
            Thread reader = new Thread(() -> readLoop(ps, proc.fd), "Xwl-" + instanceId);
            reader.setDaemon(true);
            reader.start();
            return ps;
        } catch (Throwable failure) {
            // No reader took ownership, and current has not been published yet.
            PtyBridge.closeFd(proc.fd);
            PtyBridge.killGroup(proc.pid, true);
            throw failure;
        }
    }

    private void readLoop(ProcessState ps, int pipeFd) {
        byte[] buf = new byte[2048];
        StringBuilder lineBuf = new StringBuilder();
        StringBuilder tail = new StringBuilder();
        try {
            int n;
            while ((n = PtyBridge.readFd(pipeFd, buf)) > 0) {
                lineBuf.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                int nl;
                while ((nl = lineBuf.indexOf("\n")) >= 0) {
                    String line = lineBuf.substring(0, nl).trim();
                    lineBuf.delete(0, nl + 1);
                    if (line.isEmpty()) continue;
                    if (ps.display == null) {
                        String parsed = parseDisplay(line);
                        if (parsed != null && !ps.closed.get()) {
                            ps.display = parsed;
                            ps.readyLatch.countDown();
                        }
                    }
                    AppLogStore.append(instanceId, AppLogStore.CAT_APP, "xwayland", line);
                    if (tail.length() > 1500) tail.delete(0, tail.length() - 900);
                    if (tail.length() > 0) tail.append('\n');
                    tail.append(line);
                }
            }
        } finally {
            PtyBridge.closeFd(pipeFd);
            long detailed = (ps.reaped.compareAndSet(false, true) && ps.pid > 0)
                ? PtyBridge.waitPidDetailed(ps.pid) : 0L;
            int rc = PtyBridge.exitCodeOf(detailed);
            int crashes = 0;
            synchronized (lock) {
                // A late reader must not clear its successor's sockets.
                if (current == ps) {
                    if (!ps.userStopped && session.sameRun(ps.waylandGen)) crashes = recordCrashBackoff(ps);
                    ps.cleanupFiles();
                    ps.exited = true;
                    ps.readyLatch.countDown();
                }
            }
            if (crashes > 0) {
                Log.w(TAG, "xwayland-satellite exited unexpectedly for " + instanceId
                    + " (code=" + rc + ", crashes=" + crashes + ")");
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "xwayland",
                    "xwayland-satellite exited unexpectedly (code=" + rc + ")");
                if (rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(ps.pid)) {
                    ReliabilityMonitor.recordSigkill(ps.appCtx, "xwayland-satellite", instanceId,
                        detailed, false, false, tail.toString());
                }
            }
        }
    }

    private int recordCrashBackoff(ProcessState ps) {
        long now = SystemClock.elapsedRealtime();
        consecutiveCrashes = now - ps.startElapsedMs >= CRASH_UPTIME_RESET_MS
            ? 1 : Math.min(consecutiveCrashes + 1, RESTART_BACKOFF_MS.length);
        nextRestartAllowedElapsedMs = now + RESTART_BACKOFF_MS[consecutiveCrashes - 1];
        return consecutiveCrashes;
    }

    void markUserStoppedBeforeWaylandRestart() {
        // The compositor must not take the lock held across spawn/kill. In-flight spawns
        // recheck their generation before releasing the lock.
        ProcessState cur = current;
        if (cur != null && !cur.isDead()) cur.markUserStopped();
    }

    int activePid() {
        ProcessState cur = activeProcess();
        return cur != null ? cur.pid : -1;
    }

    private ProcessState activeProcess() {
        ProcessState cur = current;
        return !closed && cur != null && !cur.isDead() && !cur.userStopped
            && session.isCurrent(cur.waylandGen) ? cur : null;
    }

    String display() {
        ProcessState cur = activeProcess();
        return cur != null ? cur.display : null;
    }

    String socketPath() {
        ProcessState cur = activeProcess();
        return cur != null ? cur.socketPath() : null;
    }

    void close() {
        ProcessState old;
        synchronized (lock) {
            closed = true;
            old = current;
            current = null;
        }
        if (old != null) old.close();
    }
}
