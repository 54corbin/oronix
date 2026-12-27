package today.honkai.oronix.platform;

import java.io.File;
import java.util.List;
import today.honkai.oronix.x11.X11SessionAccess;

/** Resolves every lookup against live sessions, including after instance restarts. */
public final class PlatformX11SessionAccess implements X11SessionAccess {
    @Override public String instanceIdForPid(int pid) {
        return ProcInstanceMapper.instanceIdForPid(pid);
    }

    @Override public String soleRunningInstanceId() {
        return SessionManager.soleRunningInstanceId();
    }

    @Override public File sessionRtDir(String instanceId) {
        return SessionManager.sessionRtDir(instanceId);
    }

    @Override public String[] sessionBinds(String instanceId) {
        return SessionManager.sessionBinds(instanceId);
    }

    @Override public List<String> xwaylandSocketPathsForInstance(String instanceId) {
        return SessionManager.xwaylandSocketPathsForInstance(instanceId);
    }
}
