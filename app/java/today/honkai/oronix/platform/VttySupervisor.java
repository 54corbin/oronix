package today.honkai.oronix.platform;

import android.content.Context;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.usb.UsbToolsLogic;

/**
 * Per-instance {@code oronix-usb-serial --vtty-daemon /run/oronix/vtty} supervisor:
 * startup &amp; socket readiness wait, bounded exponential crash restart backoff
 * ({@code 250ms/500ms/1000ms/2000ms}), and immediate kill-switch / teardown cleanup.
 */
final class VttySupervisor {
    private static final String TAG = "Oronix";
    private static final String LOG_SOURCE = "vtty";
    private static final long CRASH_UPTIME_RESET_MS = 10_000L;
    private static final long[] RESTART_BACKOFF_MS = { 250L, 500L, 1000L, 2000L };
    private static final long READY_POLL_MS = 25L;

    private static final class ProcessState {
        final Context appCtx;
        final String instanceId;
        final int pid;
        final long startElapsedMs;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        final AtomicBoolean closed = new AtomicBoolean(false);
        volatile boolean exited;
        volatile boolean userStopped;

        ProcessState(Context appCtx, String instanceId, int pid) {
            this.appCtx = appCtx;
            this.instanceId = instanceId;
            this.pid = pid;
            this.startElapsedMs = SystemClock.elapsedRealtime();
        }

        void markUserStopped() {
            userStopped = true;
            if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        }

        boolean isDead() {
            return closed.get() || exited;
        }

        void close() {
            markUserStopped();
            if (!closed.compareAndSet(false, true)) return;
            exited = true;
            if (reaped.compareAndSet(false, true) && pid > 0) {
                PtyBridge.killGroup(pid, true);
            }
        }
    }

    private final Context appCtx;
    private final String instanceId;
    private final File rootfs;
    private final String shell;
    private final String janux;
    private final File vttyDir;
    private final String[] binds;
    private final Object lock = new Object();

    private volatile ProcessState current;
    private volatile boolean closed;
    private volatile boolean spawnedAny;
    private int consecutiveCrashes;
    private long nextRestartAllowedElapsedMs;

    VttySupervisor(Context ctx, String instanceId, File rootfs, String shell,
                   String janux, File vttyDir, String[] binds) {
        this.appCtx = ctx != null ? ctx.getApplicationContext() : null;
        this.instanceId = instanceId;
        this.rootfs = rootfs;
        this.shell = shell;
        this.janux = janux;
        this.vttyDir = vttyDir;
        this.binds = binds != null ? binds.clone() : new String[0];
    }

    static void cleanVttyDirContents(File vttyDir) {
        if (vttyDir == null || !vttyDir.isDirectory() || PosixFs.isSymlink(vttyDir)) return;
        File[] children = vttyDir.listFiles();
        if (children == null) return;
        for (File c : children) {
            PosixFs.deleteRecursive(c);
        }
    }

    private static boolean isUnixSocketPresent(File f) {
        if (f == null) return false;
        try {
            return OsConstants.S_ISSOCK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean areSocketsReady(File vttyDir) {
        if (vttyDir == null) return false;
        return isUnixSocketPresent(new File(vttyDir, "ctl"))
            && isUnixSocketPresent(new File(vttyDir, "data"));
    }

    boolean hadSpawnAttempt() {
        return spawnedAny;
    }

    boolean isClosed() {
        return closed;
    }

    int activePid() {
        ProcessState cur = current;
        return (cur != null && !cur.isDead() && cur.pid > 0) ? cur.pid : -1;
    }

    boolean startAndAwait(long timeoutMs) {
        return ensureReady(timeoutMs);
    }

    boolean ensureReady(long timeoutMs) {
        if (closed || vttyDir == null || rootfs == null || !rootfs.isDirectory()) return false;
        long deadline = SystemClock.elapsedRealtime() + Math.max(0L, timeoutMs);

        ProcessState cur = current;
        if (cur != null && !cur.isDead()) {
            if (awaitSockets(cur, deadline)) return true;
            if (!cur.isDead()) return false;
        }

        synchronized (lock) {
            if (closed) return false;
            long waitMs = nextRestartAllowedElapsedMs - SystemClock.elapsedRealtime();
            if (waitMs > 0L) {
                long remBudget = deadline - SystemClock.elapsedRealtime();
                long sleepMs = Math.min(waitMs, Math.max(0L, remBudget / 2L));
                if (sleepMs > 0L) {
                    try {
                        lock.wait(sleepMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            if (closed) return false;
            if (current != null && !current.isDead()) {
                cur = current;
            } else {
                cur = spawnLocked();
                current = cur;
            }
        }
        return cur != null && awaitSockets(cur, deadline);
    }

    private boolean awaitSockets(ProcessState ps, long deadlineElapsedMs) {
        while (!closed && !ps.isDead()) {
            if (areSocketsReady(vttyDir)) return true;
            long rem = deadlineElapsedMs - SystemClock.elapsedRealtime();
            if (rem <= 0L) return false;
            try {
                Thread.sleep(Math.min(READY_POLL_MS, rem));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return areSocketsReady(vttyDir) && !closed && !ps.isDead();
            }
        }
        return false;
    }

    private ProcessState spawnLocked() {
        if (closed || vttyDir == null || rootfs == null || !rootfs.isDirectory()) return null;
        if (!PosixFs.ensurePrivateDirNoFollow(vttyDir, 0700)) {
            Log.w(TAG, "Failed to prepare vtty directory for " + instanceId);
            return null;
        }
        cleanVttyDirContents(vttyDir);

        String execShell = (shell != null && !shell.isEmpty()) ? shell : "/bin/sh";
        String cmd = UsbToolsLogic.buildVttyDaemonCommand();
        /* Run vtty-daemon with fakeRoot=true so it can manage /run/oronix/vtty even in
         * non-root (--ro-root) instances while keeping /run/oronix/vtty unwritable to user apps. */
        int[] pair = PtyBridge.spawnPipe(
            janux, rootfs.getAbsolutePath(), execShell, cmd, binds, true, "");
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            Log.w(TAG, "Failed to spawn vtty-daemon for " + instanceId);
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to spawn vtty-daemon");
            return null;
        }
        spawnedAny = true;
        ProcessState ps = new ProcessState(appCtx, instanceId, pair[1]);
        int pipeFd = pair[0];
        String shortId = instanceId != null && instanceId.length() > 8
            ? instanceId.substring(0, 8) : (instanceId != null ? instanceId : "");
        Thread reader = new Thread(() -> readLoop(ps, pipeFd), "Vtty-" + shortId);
        reader.setDaemon(true);
        reader.start();
        return ps;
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
                    AppLogStore.append(instanceId, AppLogStore.CAT_APP, LOG_SOURCE, line);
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
            ps.exited = true;

            boolean unexpected = !ps.userStopped && !ps.closed.get() && !closed;
            long restartDelayMs = -1L;
            synchronized (lock) {
                if (current == ps) {
                    cleanVttyDirContents(vttyDir);
                }
                if (unexpected && current == ps && !closed) {
                    restartDelayMs = recordCrashBackoffLocked(ps, rc);
                }
            }

            if (unexpected && rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(ps.pid)) {
                ReliabilityMonitor.recordSigkill(ps.appCtx, "oronix-usb-serial", instanceId,
                    detailed, false, false, tail.toString());
            }

            if (restartDelayMs > 0L) {
                scheduleRespawnAfterBackoff(ps, restartDelayMs);
            }
        }
    }

    private long recordCrashBackoffLocked(ProcessState ps, int rc) {
        long now = SystemClock.elapsedRealtime();
        long uptimeMs = Math.max(0L, now - ps.startElapsedMs);
        if (uptimeMs >= CRASH_UPTIME_RESET_MS) {
            consecutiveCrashes = 1;
        } else {
            consecutiveCrashes++;
        }
        int crashes = consecutiveCrashes;
        if (crashes <= RESTART_BACKOFF_MS.length) {
            long backoff = RESTART_BACKOFF_MS[crashes - 1];
            nextRestartAllowedElapsedMs = now + backoff;
            Log.w(TAG, "vtty-daemon exited unexpectedly for " + instanceId
                + " (code=" + rc + ", crashes=" + crashes + ", retryIn=" + backoff + "ms)");
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "vtty-daemon exited unexpectedly (code=" + rc + ", retrying in " + backoff + "ms)");
            return backoff;
        }
        long maxBackoff = RESTART_BACKOFF_MS[RESTART_BACKOFF_MS.length - 1];
        nextRestartAllowedElapsedMs = now + maxBackoff;
        Log.w(TAG, "vtty-daemon stopped auto-restarting for " + instanceId
            + " after " + crashes + " rapid crashes (code=" + rc + ")");
        AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, LOG_SOURCE,
            "vtty-daemon exited repeatedly (code=" + rc + "); auto-restart paused");
        return -1L;
    }

    private void scheduleRespawnAfterBackoff(ProcessState exitedPs, long delayMs) {
        long targetElapsed = SystemClock.elapsedRealtime() + delayMs;
        synchronized (lock) {
            while (!closed && current == exitedPs) {
                long rem = targetElapsed - SystemClock.elapsedRealtime();
                if (rem <= 0L) break;
                try {
                    lock.wait(rem);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (closed || current != exitedPs) return;
            if (appCtx != null && !PrefsStore.isUsbBridgeEnabled(appCtx)) return;
            current = spawnLocked();
        }
    }

    /** Non-blocking pre-close signal safe to invoke on the main thread before async {@link #close()}. */
    void markClosing() {
        synchronized (lock) {
            closed = true;
            ProcessState cur = current;
            if (cur != null) cur.markUserStopped();
            lock.notifyAll();
        }
    }

    /** Terminates {@code vtty-daemon} ({@code SIGTERM} -> {@code SIGKILL}) and wipes {@code <vttyDir>} contents. */
    void close() {
        ProcessState old;
        synchronized (lock) {
            closed = true;
            old = current;
            current = null;
            lock.notifyAll();
        }
        if (old != null) old.close();
        synchronized (lock) {
            cleanVttyDirContents(vttyDir);
        }
    }
}
