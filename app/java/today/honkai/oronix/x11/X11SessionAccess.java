package today.honkai.oronix.x11;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Read-only session lookups for drops and IME. Before installation no instance is available. */
public interface X11SessionAccess {
    String instanceIdForPid(int pid);
    String soleRunningInstanceId();
    File sessionRtDir(String instanceId);
    String[] sessionBinds(String instanceId);
    List<String> xwaylandSocketPathsForInstance(String instanceId);

    static void install(X11SessionAccess access) {
        Holder.current = Objects.requireNonNull(access);
    }

    static X11SessionAccess current() {
        return Holder.current;
    }

    final class Holder {
        private Holder() {}

        private static volatile X11SessionAccess current = new X11SessionAccess() {
            @Override public String instanceIdForPid(int pid) { return ""; }
            @Override public String soleRunningInstanceId() { return ""; }
            @Override public File sessionRtDir(String instanceId) { return null; }
            @Override public String[] sessionBinds(String instanceId) { return null; }
            @Override public List<String> xwaylandSocketPathsForInstance(String instanceId) {
                return Collections.emptyList();
            }
        };
    }
}
