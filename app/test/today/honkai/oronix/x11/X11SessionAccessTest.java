package today.honkai.oronix.x11;

import java.io.File;
import java.util.List;

public final class X11SessionAccessTest {
    public static void main(String[] args) {
        X11SessionAccess empty = X11SessionAccess.current();
        if (!empty.instanceIdForPid(123).isEmpty() || !empty.soleRunningInstanceId().isEmpty()) {
            throw new AssertionError("Uninitialized X11 must not select an instance");
        }
        if (empty.sessionRtDir("a") != null || empty.sessionBinds("a") != null
                || !empty.xwaylandSocketPathsForInstance("a").isEmpty()) {
            throw new AssertionError("Uninitialized X11 must not expose session resources");
        }

        X11SessionAccess sessions = new X11SessionAccess() {
            @Override public String instanceIdForPid(int pid) { return "a"; }
            @Override public String soleRunningInstanceId() { return "a"; }
            @Override public File sessionRtDir(String id) { return new File(id); }
            @Override public String[] sessionBinds(String id) { return new String[0]; }
            @Override public List<String> xwaylandSocketPathsForInstance(String id) { return List.of(id); }
        };
        X11SessionAccess.install(sessions);
        try {
            if (X11SessionAccess.current() != sessions) throw new AssertionError("Missing X11 session provider");
        } finally {
            X11SessionAccess.install(empty);
        }
    }
}
