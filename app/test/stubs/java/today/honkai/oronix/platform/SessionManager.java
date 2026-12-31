package today.honkai.oronix.platform;

import android.content.Context;
import today.honkai.oronix.distro.Instance;

/** Host-only session boundary around the real terminal manager, transport and JNI. */
final class SessionManager {
    static final class InstanceSession {
        final String id = new Instance().id, label = "Terminal";
        final InstanceSession resources = this;
        final GuestLaunchSpec spec;
        boolean closed;

        InstanceSession(GuestLaunchSpec spec) { this.spec = spec; }
        InstanceSession display() { return this; }
        boolean prepareTerminal() { return !closed; }
        GuestLaunchSpec captureLaunchSpec(Context ctx) { return spec; }
    }

    static InstanceSession running;
    static InstanceSession getRunningSession(String id) { return running; }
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
