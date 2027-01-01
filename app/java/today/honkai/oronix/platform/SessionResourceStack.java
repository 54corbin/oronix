package today.honkai.oronix.platform;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Supplier;

/**
 * Single owner, from startup through rollback or stop. Collect host binds in acquisition order,
 * then push process cleanup before opening any guest daemons. The same LIFO drain handles both
 * phases, including a failure partway through either one.
 */
final class SessionResourceStack implements AutoCloseable {
    interface Resource extends AutoCloseable {
        void contributeBinds(List<String> sysBinds);
    }

    private final Deque<AutoCloseable> entries = new ArrayDeque<>();
    private IllegalStateException failure;

    <T extends AutoCloseable> T push(T entry) {
        entries.addLast(entry);
        return entry;
    }

    void pushCleanup(Runnable action) {
        push(action::run);
    }

    /**
     * An optional subsystem can push individual leases and directories as it acquires them.
     * A declined registration unwinds only these steps. An exception aborts startup and leaves
     * all outstanding steps to the session's normal rollback.
     */
    <T extends Resource> T openOptional(Supplier<T> acquire) {
        int checkpoint = entries.size();
        T resource = acquire.get();
        if (resource != null) return push(resource);
        drainTo(checkpoint);
        // Abort startup, retaining the aggregate for close() and the owner's failCleanup path.
        if (failure != null) throw new IllegalStateException("Optional subsystem rollback failed", failure.getCause());
        return null;
    }

    void collectBinds(List<String> sysBinds) {
        for (AutoCloseable entry : entries) {
            if (entry instanceof Resource) ((Resource) entry).contributeBinds(sysBinds);
        }
    }

    /** Reserve the winning user runtime before opening any services. It must survive the bind limit. */
    static boolean reserveUserRuntime(List<String> system, String[] user) {
        String runtime = firstBind(user, GuestLaunchSpec.RUNTIME_GUEST_DIR);
        if (runtime == null) return false;
        system.add(runtime);
        return true;
    }

    static boolean hasBindGuest(String[] binds, String guestPath) {
        return firstBind(binds, guestPath) != null;
    }

    private static String firstBind(String[] binds, String guestPath) {
        if (binds == null || guestPath == null || guestPath.isEmpty()) return null;
        for (String raw : binds) {
            GuestLaunchSpec.Bind bind = GuestLaunchSpec.Bind.parse(raw);
            if (bind != null && guestPath.equals(bind.guest)) return raw;
        }
        return null;
    }

    private void drainTo(int checkpoint) {
        while (entries.size() > checkpoint) {
            try {
                entries.removeLast().close();
            } catch (Throwable t) {
                if (failure == null) failure = new IllegalStateException("Instance cleanup failed", t);
                else failure.addSuppressed(t);
            }
        }
    }

    @Override public void close() {
        drainTo(0);
        IllegalStateException result = failure;
        failure = null;
        if (result != null) throw result;
    }
}
