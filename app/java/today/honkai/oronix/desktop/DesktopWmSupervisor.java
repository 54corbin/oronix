package today.honkai.oronix.desktop;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.util.function.Supplier;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.platform.GuestLaunchSpec;
import today.honkai.oronix.platform.GuestProcess;
import today.honkai.oronix.platform.GuestProcessLauncher;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.SessionManager;

/**
 * Per-instance external desktop WM process supervisor: spawns the configured Linux WM binary
 * inside {@code instanceId} via {@link GuestProcessLauncher#preparePipe}, pipes logs to {@link AppLogStore},
 * applies bounded crash-restart backoff (max 3 rapid crashes), and supports {@code manual}
 * socket attach mode without spawning a child process.
 */
final class DesktopWmSupervisor {
    private static final String TAG = "OronixDesktopWM";

    enum State {
        IDLE,
        STARTING,
        RUNNING,
        WAITING_MANUAL,
        RESTARTING,
        CRASHED,
        FAILED
    }

    interface Listener {
        void onStatusChanged(State state, String detail);
    }

    private final Context appCtx;
    private final SessionManager.InstanceSession session;
    private final long generation;
    private final String instanceId;
    private final String desktopWm;
    private final Listener listener;
    // MAIN replaces attempts. The serial desktop worker owns each child from
    // preparation through rollback or retirement, ahead of the next fork.
    private volatile Attempt current;

    DesktopWmSupervisor(Context ctx, SessionManager.InstanceSession session, long generation,
                        String desktopWm, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.session = session;
        this.generation = generation;
        this.instanceId = session.id;
        this.desktopWm = DesktopWmLogic.normalizeDesktopWm(desktopWm);
        this.listener = listener;
    }

    String getHostSocketPath() {
        File rtDir = session.acceptsDesktop(generation) ? session.runtimeDir() : null;
        if (rtDir == null || !rtDir.isDirectory()) return null;
        return new File(rtDir, DesktopWmLogic.SOCKET_NAME).getAbsolutePath();
    }

    void start() {
        stop();
        Attempt attempt = new Attempt(0);
        current = attempt;
        if (DesktopWmLogic.isManual(desktopWm)) {
            attempt.notifyStatus(State.WAITING_MANUAL, DesktopWmLogic.GUEST_SOCKET_PATH);
        } else if (!DesktopWmLogic.isEnabled(desktopWm)) {
            attempt.notifyStatus(State.FAILED, "wm_disabled");
        } else {
            attempt.run();
        }
    }

    void retry() {
        start();
    }

    void stop() {
        Attempt old = current;
        current = null;
        if (old == null) return;
        WaylandServer.MAIN.removeCallbacks(old);
        DesktopHostActivity.DESKTOP_EXEC.execute(old::stop);
    }

    private final class Attempt implements Runnable {
        final int priorCrashes;
        GuestProcess process;
        String lastLine = "";

        Attempt(int priorCrashes) {
            this.priorCrashes = priorCrashes;
        }

        private boolean active() {
            return current == this && session.acceptsDesktop(generation);
        }

        @Override public void run() {
            if (!active()) return;
            notifyStatus(State.STARTING, desktopWm);
            DesktopHostActivity.DESKTOP_EXEC.execute(this::spawn);
        }

        void stop() {
            GuestProcess old = process;
            process = null;
            if (old == null) return;
            if (old.requestStop()) ReliabilityMonitor.markUserKilledPid(old.pid());
            old.awaitCompletion();
        }

        private void spawn() {
            if (!active()) return;
            GuestLaunchSpec spec = session.captureLaunchSpec(appCtx);
            if (spec == null || getHostSocketPath() == null) {
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                    "Cannot start WM '" + desktopWm + "': instance session not running");
                notifyStatus(State.FAILED, "instance_not_running");
                return;
            }
            String cmd = DesktopWmLogic.buildLaunchCommand(desktopWm, DesktopWmLogic.GUEST_SOCKET_PATH);
            if (cmd.isEmpty()) {
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                    "Invalid WM launch command: " + desktopWm);
                notifyStatus(State.FAILED, "invalid_command");
                return;
            }
            try {
                Supplier<GuestProcess> launch = GuestProcessLauncher.preparePipe(appCtx, spec, cmd);
                if (!active()) return;
                GuestProcess child = launch == null ? null : launch.get();
                if (child == null) throw new IllegalStateException("Cannot launch WM");
                try {
                    if (!active()) {
                        child.close();
                        return;
                    }
                    long start = SystemClock.elapsedRealtime();
                    Thread reader = new Thread(() -> readLoop(child, start), "OronixWM-" + instanceId);
                    reader.setDaemon(true);
                    reader.start();
                    process = child;
                } catch (Throwable failure) {
                    child.close();
                    throw failure;
                }
            } catch (Throwable failure) {
                Log.w(TAG, "Failed to spawn WM '" + desktopWm + "' for instance " + instanceId, failure);
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                    "Failed to spawn WM: " + desktopWm);
                notifyStatus(State.FAILED, "spawn_failed");
                return;
            }
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                "Started WM (pid=" + process.pid() + "): " + desktopWm);
            notifyStatus(State.RUNNING, desktopWm);
        }

        private void readLoop(GuestProcess child, long start) {
            try {
                child.readLines(line -> {
                    lastLine = line;
                    AppLogStore.append(instanceId, AppLogStore.CAT_APP, "wm", line);
                });
            } finally {
                long detailed = child.awaitExit();
                long uptime = Math.max(0L, SystemClock.elapsedRealtime() - start);
                DesktopHostActivity.DESKTOP_EXEC.execute(() -> {
                    if (process != child || !active()) return;
                    process = null;
                    onExit(PtyBridge.exitCodeOf(detailed), uptime);
                });
            }
        }

        private void onExit(int rc, long uptime) {
            int crashes = DesktopWmLogic.updateCrashCount(priorCrashes, uptime);
            String detail = "exit " + rc + (lastLine.isEmpty() ? "" : (" · " + truncate(lastLine, 96)));
            Log.w(TAG, "WM '" + desktopWm + "' exited for " + instanceId + " (" + detail + ", crashes=" + crashes + ")");
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                "WM exited unexpectedly (" + detail + ", crashes=" + crashes + ")");
            WaylandServer.MAIN.post(() -> {
                if (!active()) return;
                long delay = DesktopWmLogic.nextBackoffMs(crashes);
                if (delay == 0) {
                    listener.onStatusChanged(State.CRASHED, detail);
                    return;
                }
                Attempt next = new Attempt(crashes);
                current = next;
                WaylandServer.MAIN.postDelayed(next, delay);
                listener.onStatusChanged(State.RESTARTING, detail);
            });
        }

        private void notifyStatus(State state, String detail) {
            WaylandServer.MAIN.post(() -> {
                if (active()) listener.onStatusChanged(state, detail);
            });
        }
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? (s.substring(0, max) + "\u2026") : s;
    }
}
