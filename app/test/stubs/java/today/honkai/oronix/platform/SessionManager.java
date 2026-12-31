package today.honkai.oronix.platform;

import android.content.Context;

/** Host-only session boundary around the production app and terminal managers. */
public final class SessionManager {
    static final InstanceLifecycleState<InstanceSession> SESSIONS = new InstanceLifecycleState<>();

    public static final class InstanceSession {
        final String id, label = "Terminal";
        final InstanceSession resources = this;
        final SessionTasks tasks = new SessionTasks(SESSIONS, this);
        final GuestLaunchSpec spec;

        InstanceSession(String id, GuestLaunchSpec spec) {
            this.id = id;
            this.spec = spec;
            if (SESSIONS.beginStart(id).existing != null || !SESSIONS.commitStart(id, this)) {
                throw new AssertionError("Session already running");
            }
        }

        boolean current() { return getRunningSession(id) == this; }
        private final WaylandSession display = new WaylandSession(
            WaylandSession.Binding.BUILTIN, this::current, () -> 1L, () -> 1L);
        WaylandSession display() { return display; }
        GuestLaunchSpec captureLaunchSpec(Context ctx) { return current() ? spec : null; }

        void stop() {
            if (SESSIONS.beginStop(id) != this) throw new AssertionError("Wrong stop owner");
            tasks.requestStop().close();
            SESSIONS.finishStop(id, this);
        }
    }

    public static InstanceSession getRunningSession(String id) { return SESSIONS.getRunningSession(id); }
    static void notifyStateChanged() {}
}

final class TerminalActivity {
    static final class DedicatedTerminalInfo {
        DedicatedTerminalInfo(int termId, String id, String key, String title, int pid) {}
    }
}

final class ReliabilityUi {
    static void maybeWarnHeavyWorkload(Context ctx) {}
}

final class ReliabilityMonitor {
    static final class Incident { ReliabilityLogic.Diagnosis diagnosis; }

    static void sampleIfStale(Context ctx) {}
    static void markUserKilledPid(int pid) {}
    static boolean wasRecentlyUserKilled(int pid) { return false; }
    static Incident recordSigkill(Context ctx, String label, String id, long status,
                                  boolean terminal, boolean userStop, String tail) { return null; }
}
