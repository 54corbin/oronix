package today.honkai.oronix.platform;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.usb.UsbToolsLogic;

/**
 * Serializes vtty launches and directory cleanup on lifecycleLock. A USB toggle can
 * revoke a launch under stateLock without waiting for fork, exit or filesystem I/O.
 * Readers release process I/O before competing for lifecycleLock to handle a crash.
 */
final class VttySupervisor {
    private static final String TAG = "Oronix";
    private static final String LOG_SOURCE = "vtty";
    private static final long CRASH_UPTIME_RESET_MS = 10_000L;
    private static final long[] RESTART_BACKOFF_MS = { 250L, 500L, 1000L, 2000L };
    private static final long READY_POLL_MS = 25L;

    private enum Phase { PAUSED, ACTIVE, PAUSING, CLOSED }

    private final Context appCtx;
    private final String instanceId;
    private final File rootfs;
    private final File vttyDir;
    private final String[] binds;
    private final Object lifecycleLock = new Object();
    private final Object stateLock = new Object();

    private GuestProcess current;
    private Phase phase = Phase.PAUSED;
    private long generation;
    private int consecutiveCrashes;

    VttySupervisor(Context ctx, String instanceId, File rootfs, File vttyDir, String[] binds) {
        this.appCtx = ctx != null ? ctx.getApplicationContext() : null;
        this.instanceId = instanceId;
        this.rootfs = rootfs;
        this.vttyDir = vttyDir;
        this.binds = binds != null ? binds.clone() : new String[0];
    }

    private void cleanVttyDirContents() {
        if (vttyDir == null || !vttyDir.isDirectory() || PosixFs.isSymlink(vttyDir)) return;
        File[] children = vttyDir.listFiles();
        if (children == null) return;
        for (File c : children) {
            PosixFs.deleteRecursive(c);
        }
    }

    private boolean areSocketsReady() {
        return PosixFs.isSocketNoFollow(new File(vttyDir, "ctl"))
            && PosixFs.isSocketNoFollow(new File(vttyDir, "data"));
    }

    int activePid() {
        synchronized (stateLock) {
            return current != null && active(current) ? current.pid() : -1;
        }
    }

    boolean startAndAwait(long timeoutMs) {
        return startOrRestart(timeoutMs, false);
    }

    boolean restartIfAllowed(long timeoutMs) {
        return startOrRestart(timeoutMs, true);
    }

    private boolean startOrRestart(long timeoutMs, boolean resetBackoff) {
        long deadline = SystemClock.elapsedRealtime() + Math.max(0L, timeoutMs);
        GuestProcess process;
        synchronized (lifecycleLock) {
            if (vttyDir == null || rootfs == null || !rootfs.isDirectory()
                    || !PrefsStore.isUsbBridgeEnabled(appCtx)) return false;
            long attempt;
            GuestProcess stale;
            synchronized (stateLock) {
                if (phase == Phase.CLOSED) return false;
                process = current != null && active(current) ? current : null;
                if (process == null) {
                    phase = Phase.ACTIVE;
                    generation++;
                    stale = detachLocked();
                } else {
                    stale = null;
                }
                attempt = generation;
            }
            if (process == null) {
                retire(stale);
                if (resetBackoff) consecutiveCrashes = 0;
                process = spawnLocked(attempt);
            }
        }
        return process != null && awaitSockets(process, deadline);
    }

    private boolean active(GuestProcess process) {
        return phase == Phase.ACTIVE && current == process && !process.hasExited();
    }

    private boolean awaitSockets(GuestProcess process, long deadline) {
        while (true) {
            boolean ready = areSocketsReady();
            synchronized (stateLock) {
                if (!active(process)) return false;
                if (ready) return true;
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) return false;
                try {
                    stateLock.wait(Math.min(READY_POLL_MS, remaining));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    private GuestProcess spawnLocked(long attempt) {
        synchronized (stateLock) {
            if (phase != Phase.ACTIVE || generation != attempt) return null;
        }
        if (!PrefsStore.isUsbBridgeEnabled(appCtx)) return null;
        if (!PosixFs.ensurePrivateDirNoFollow(vttyDir, 0700)) {
            Log.w(TAG, "Failed to prepare vtty directory for " + instanceId);
            return null;
        }
        cleanVttyDirContents();

        // Only the daemon gets fake root. The bind stays read-only in non-root guest apps.
        GuestLaunchSpec spec = GuestLaunchSpec.forDirect(rootfs.getAbsolutePath(), binds, true, "");
        GuestProcess child = null;
        try {
            child = GuestProcessLauncher.spawnDirectPipe(
                appCtx, spec, UsbToolsLogic.buildVttyDaemonArgv(), null, null);
            if (child == null) {
                Log.w(TAG, "Failed to spawn vtty-daemon for " + instanceId);
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                    "Failed to spawn vtty-daemon");
                return null;
            }
            GuestProcess process = child;
            long start = SystemClock.elapsedRealtime();
            Thread reader = new Thread(() -> readLoop(process, start), "Vtty-" + instanceId);
            reader.setDaemon(true);
            reader.start();
        } catch (Throwable failure) {
            if (child != null) child.close();
            cleanVttyDirContents();
            throw failure;
        }
        // The reader owns I/O now. A pause can revoke this attempt during fork
        // or reader startup, before the child becomes visible to PID lookups.
        try {
            if (!PrefsStore.isUsbBridgeEnabled(appCtx)) return null;
            synchronized (stateLock) {
                if (phase != Phase.ACTIVE || generation != attempt) return null;
                current = child;
                return child;
            }
        } finally {
            if (current != child) retire(child);
        }
    }

    private void readLoop(GuestProcess process, long start) {
        StringBuilder tail = new StringBuilder();
        try {
            process.readLines(line -> {
                AppLogStore.append(instanceId, AppLogStore.CAT_APP, LOG_SOURCE, line);
                if (tail.length() > 1500) tail.delete(0, tail.length() - 900);
                if (tail.length() > 0) tail.append('\n');
                tail.append(line);
            });
        } finally {
            long detailed = process.awaitExit();
            onExit(process, start, detailed, tail);
        }
    }

    private void onExit(GuestProcess process, long start, long detailed, StringBuilder tail) {
        long attempt;
        long delay;
        int rc = PtyBridge.exitCodeOf(detailed);
        synchronized (lifecycleLock) {
            synchronized (stateLock) {
                if (current != process || phase != Phase.ACTIVE) return;
                detachLocked();
                attempt = generation;
            }
            cleanVttyDirContents();
            delay = recordCrashBackoffLocked(start, rc);
        }
        if (rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(process.pid())) {
            ReliabilityMonitor.recordSigkill(appCtx, "oronix-usb-serial", instanceId,
                detailed, false, false, tail.toString());
        }
        if (delay > 0) respawnAfterBackoff(attempt, delay);
    }

    private long recordCrashBackoffLocked(long start, int rc) {
        long now = SystemClock.elapsedRealtime();
        long uptimeMs = Math.max(0L, now - start);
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

    private void respawnAfterBackoff(long attempt, long delayMs) {
        long target = SystemClock.elapsedRealtime() + delayMs;
        synchronized (stateLock) {
            while (phase == Phase.ACTIVE && generation == attempt) {
                long remaining = target - SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                try {
                    stateLock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (phase != Phase.ACTIVE || generation != attempt) return;
        }
        synchronized (lifecycleLock) {
            spawnLocked(attempt);
        }
    }

    long markStopping() {
        synchronized (stateLock) {
            if (phase == Phase.ACTIVE) {
                phase = Phase.PAUSING;
                generation++;
                stateLock.notifyAll();
            }
            return generation;
        }
    }

    void stopIfGeneration(long attempt) {
        synchronized (lifecycleLock) {
            GuestProcess old;
            synchronized (stateLock) {
                if (phase != Phase.PAUSING || generation != attempt) return;
                phase = Phase.PAUSED;
                old = detachLocked();
            }
            if (old == null) cleanVttyDirContents();
            else retire(old);
        }
    }

    void close() {
        synchronized (stateLock) {
            phase = Phase.CLOSED;
            stateLock.notifyAll();
        }
        synchronized (lifecycleLock) {
            GuestProcess old;
            synchronized (stateLock) { old = detachLocked(); }
            retire(old);
        }
    }

    private GuestProcess detachLocked() {
        GuestProcess old = current;
        current = null;
        stateLock.notifyAll();
        return old;
    }

    private void retire(GuestProcess old) {
        if (old == null) return;
        if (old.requestStop()) ReliabilityMonitor.markUserKilledPid(old.pid());
        old.awaitCompletion();
        cleanVttyDirContents();
    }
}
