package today.honkai.oronix.platform;

import android.content.Context;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.usb.UsbToolsLogic;

/**
 * Per-instance {@code oronix-usb-serial --vtty-daemon /run/oronix/vtty} supervisor with a
 * serialized single-owner lifecycle ({@link #startAndAwait(long)}, {@link #stop()},
 * {@link #restartIfAllowed(long)}, {@link #close()}), bounded exponential crash restart backoff
 * ({@code 250ms/500ms/1000ms/2000ms}), and kill-switch pause vs. permanent teardown isolation.
 *
 * <p>Lock order: {@code lifecycleLock} -&gt; {@code stateLock}. {@code stateLock} is a non-blocking
 * leaf lock safe on the main thread ({@link #markStopping()}, {@link #markClosing()});
 * {@code readLoop} signals {@code readerDone} before acquiring {@code lifecycleLock} so
 * {@link #stop()} and {@link #close()} waiting for process reap and reader exit can never deadlock.
 */
final class VttySupervisor {
    private static final String TAG = "Oronix";
    private static final String LOG_SOURCE = "vtty";
    private static final long CRASH_UPTIME_RESET_MS = 10_000L;
    private static final long[] RESTART_BACKOFF_MS = { 250L, 500L, 1000L, 2000L };
    private static final long READY_POLL_MS = 25L;
    private static final long NATURAL_REAP_GRACE_MS = 200L;
    private static final long READER_JOIN_TIMEOUT_MS = 2_000L;

    private static final class ProcessState {
        final Context appCtx;
        final String instanceId;
        final int pid;
        final long startElapsedMs;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        final AtomicBoolean terminated = new AtomicBoolean(false);
        final CountDownLatch readerDone = new CountDownLatch(1);
        volatile boolean reapFinished;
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
            return terminated.get() || exited;
        }

        boolean awaitReaderDone(long timeoutMs) {
            try {
                return readerDone.await(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return readerDone.getCount() == 0L;
            }
        }

        void terminateAndAwaitReader() {
            markUserStopped();
            terminated.set(true);
            if (pid > 0) {
                if (reaped.compareAndSet(false, true)) {
                    PtyBridge.killGroup(pid, true);
                } else if (!reapFinished) {
                    /* readLoop saw pipe EOF and entered waitPidDetailed(); allow brief natural exit,
                     * otherwise terminate the process group without double-reaping the PID. */
                    if (!awaitReaderDone(NATURAL_REAP_GRACE_MS) && !reapFinished) {
                        PtyBridge.killGroup(pid, false);
                    }
                }
            }
            awaitReaderDone(READER_JOIN_TIMEOUT_MS);
        }
    }

    private final Context appCtx;
    private final String instanceId;
    private final File rootfs;
    private final String shell;
    private final String janux;
    private final File vttyDir;
    private final String[] binds;
    private final Object lifecycleLock = new Object();
    private final Object stateLock = new Object();

    private volatile ProcessState current;
    private volatile boolean stopped = true;
    private volatile boolean closed;
    private volatile boolean spawnedAny;
    private boolean closeCompleted;
    private long generation;
    private int consecutiveCrashes;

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
        return startOrRestart(timeoutMs, false);
    }

    /**
     * Re-starts {@code vtty-daemon} after a global USB pause ({@link #stop()}) if this supervisor
     * has not been permanently {@link #close()}d and global USB Bridge is currently enabled.
     */
    boolean restartIfAllowed(long timeoutMs) {
        return startOrRestart(timeoutMs, true);
    }

    private boolean startOrRestart(long timeoutMs, boolean resetBackoff) {
        if (closed || vttyDir == null || rootfs == null || !rootfs.isDirectory()) return false;
        long deadline = SystemClock.elapsedRealtime() + Math.max(0L, timeoutMs);
        ProcessState ps;
        long myGen;
        synchronized (lifecycleLock) {
            if (closed) return false;
            if (appCtx != null && !PrefsStore.isUsbBridgeEnabled(appCtx)) return false;

            ProcessState existing = null;
            long existingGen = 0L;
            ProcessState stale = null;
            synchronized (stateLock) {
                if (closed) return false;
                if (!stopped && current != null && !current.isDead() && !current.userStopped) {
                    existing = current;
                    existingGen = generation;
                } else {
                    stale = current;
                    current = null;
                    if (stale != null) stale.markUserStopped();
                }
            }

            if (existing != null) {
                ps = existing;
                myGen = existingGen;
            } else {
                if (stale != null) {
                    stale.terminateAndAwaitReader();
                    cleanVttyDirContents(vttyDir);
                }
                synchronized (stateLock) {
                    if (closed) return false;
                    if (appCtx != null && !PrefsStore.isUsbBridgeEnabled(appCtx)) return false;
                    stopped = false;
                    if (resetBackoff) {
                        consecutiveCrashes = 0;
                    }
                    myGen = ++generation;
                }
                ps = spawnLocked(myGen);
            }
        }
        return ps != null && awaitSockets(ps, myGen, deadline);
    }

    private boolean awaitSockets(ProcessState ps, long expectedGen, long deadlineElapsedMs) {
        while (true) {
            synchronized (stateLock) {
                if (closed || stopped || generation != expectedGen || ps.isDead()) {
                    return false;
                }
            }
            if (areSocketsReady(vttyDir)) {
                synchronized (stateLock) {
                    return !closed && !stopped && generation == expectedGen && !ps.isDead();
                }
            }
            long rem = deadlineElapsedMs - SystemClock.elapsedRealtime();
            if (rem <= 0L) return false;
            long waitMs = Math.min(READY_POLL_MS, rem);
            synchronized (stateLock) {
                if (closed || stopped || generation != expectedGen || ps.isDead()) {
                    return false;
                }
                try {
                    stateLock.wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return !closed && !stopped && generation == expectedGen && !ps.isDead()
                        && areSocketsReady(vttyDir);
                }
            }
        }
    }

    private ProcessState spawnLocked(long expectedGen) {
        synchronized (stateLock) {
            if (closed || stopped || generation != expectedGen) return null;
        }
        if (vttyDir == null || rootfs == null || !rootfs.isDirectory()) return null;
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
        boolean aborted;
        synchronized (stateLock) {
            aborted = closed || stopped || generation != expectedGen;
            if (aborted) {
                ps.markUserStopped();
                ps.terminated.set(true);
            } else {
                current = ps;
            }
        }
        if (aborted) {
            PtyBridge.closeFd(pipeFd);
            if (ps.pid > 0 && ps.reaped.compareAndSet(false, true)) {
                PtyBridge.killGroup(ps.pid, true);
            }
            ps.reapFinished = true;
            ps.exited = true;
            ps.readerDone.countDown();
            cleanVttyDirContents(vttyDir);
            return null;
        }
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
        long detailed = 0L;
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
            if (ps.pid > 0 && ps.reaped.compareAndSet(false, true)) {
                detailed = PtyBridge.waitPidDetailed(ps.pid);
            }
            ps.reapFinished = true;
            ps.exited = true;
            synchronized (stateLock) {
                stateLock.notifyAll();
            }
            /* Release stop()/close() waiters BEFORE acquiring lifecycleLock below. */
            ps.readerDone.countDown();
        }

        int rc = PtyBridge.exitCodeOf(detailed);
        boolean unexpected;
        long restartDelayMs = -1L;
        long crashGen = 0L;
        synchronized (stateLock) {
            unexpected = !ps.userStopped && !ps.terminated.get()
                && !stopped && !closed && current == ps;
            if (unexpected) {
                restartDelayMs = recordCrashBackoffLocked(ps, rc);
                crashGen = generation;
            }
        }

        if (unexpected && rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(ps.pid)) {
            ReliabilityMonitor.recordSigkill(ps.appCtx, "oronix-usb-serial", instanceId,
                detailed, false, false, tail.toString());
        }

        if (!unexpected) return;

        synchronized (lifecycleLock) {
            boolean stillCurrent;
            synchronized (stateLock) {
                stillCurrent = !closed && !stopped && current == ps && generation == crashGen;
                if (stillCurrent) {
                    current = null;
                }
            }
            if (stillCurrent) {
                cleanVttyDirContents(vttyDir);
            }
        }

        if (restartDelayMs > 0L) {
            respawnAfterBackoff(crashGen, restartDelayMs);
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
            Log.w(TAG, "vtty-daemon exited unexpectedly for " + instanceId
                + " (code=" + rc + ", crashes=" + crashes + ", retryIn=" + backoff + "ms)");
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "vtty-daemon exited unexpectedly (code=" + rc + ", retrying in " + backoff + "ms)");
            return backoff;
        }
        Log.w(TAG, "vtty-daemon stopped auto-restarting for " + instanceId
            + " after " + crashes + " rapid crashes (code=" + rc + ")");
        AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, LOG_SOURCE,
            "vtty-daemon exited repeatedly (code=" + rc + "); auto-restart paused");
        return -1L;
    }

    private void respawnAfterBackoff(long crashGen, long delayMs) {
        long targetElapsed = SystemClock.elapsedRealtime() + delayMs;
        synchronized (stateLock) {
            while (!closed && !stopped && generation == crashGen) {
                long rem = targetElapsed - SystemClock.elapsedRealtime();
                if (rem <= 0L) break;
                try {
                    stateLock.wait(rem);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (closed || stopped || generation != crashGen) return;
        }
        synchronized (lifecycleLock) {
            synchronized (stateLock) {
                if (closed || stopped || generation != crashGen) return;
                if (current != null && !current.isDead()) return;
            }
            if (appCtx != null && !PrefsStore.isUsbBridgeEnabled(appCtx)) return;
            spawnLocked(crashGen);
        }
    }

    /** Non-blocking pause signal safe to invoke on the main thread before async {@link #stop()}. */
    long markStopping() {
        synchronized (stateLock) {
            if (closed) return generation;
            stopped = true;
            generation++;
            ProcessState cur = current;
            if (cur != null) cur.markUserStopped();
            stateLock.notifyAll();
            return generation;
        }
    }

    /**
     * Pauses {@code vtty-daemon} (global USB switch turned OFF while the instance keeps running):
     * waits for process reap, reader exit, and {@code <vttyDir>} cleanup before releasing
     * {@code lifecycleLock}, while allowing later {@link #restartIfAllowed(long)}.
     */
    void stop() {
        markStopping();
        synchronized (lifecycleLock) {
            if (closed) return;
            stopLocked(false);
        }
    }

    /** Completes a pause initiated by {@link #markStopping()} unless a newer start superseded it. */
    void stopIfGeneration(long expectedGen) {
        synchronized (lifecycleLock) {
            synchronized (stateLock) {
                if (closed || generation != expectedGen) return;
            }
            stopLocked(false);
        }
    }

    /** Non-blocking permanent pre-close signal safe on the main thread before {@link #close()}. */
    void markClosing() {
        synchronized (stateLock) {
            closed = true;
            stopped = true;
            generation++;
            ProcessState cur = current;
            if (cur != null) cur.markUserStopped();
            stateLock.notifyAll();
        }
    }

    /** Permanently terminates {@code vtty-daemon}, awaits reap/reader exit, and wipes {@code <vttyDir>}. */
    void close() {
        markClosing();
        synchronized (lifecycleLock) {
            if (closeCompleted) return;
            stopLocked(true);
            closeCompleted = true;
        }
    }

    private void stopLocked(boolean permanent) {
        ProcessState old;
        synchronized (stateLock) {
            stopped = true;
            if (permanent) closed = true;
            generation++;
            old = current;
            current = null;
            if (old != null) old.markUserStopped();
            stateLock.notifyAll();
        }
        if (old != null) {
            old.terminateAndAwaitReader();
        }
        cleanVttyDirContents(vttyDir);
    }
}
