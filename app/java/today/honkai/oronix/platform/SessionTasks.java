package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** The members of one published session. Admission and detach share the lifecycle lock.
 * Never call process, transport or UI cleanup while holding it. */
final class SessionTasks {
    static class Request {
        final String instanceId;
        int token;

        Request(String instanceId) { this.instanceId = instanceId; }
    }

    abstract static class Task extends Request {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        SessionTasks owner;

        Task(String instanceId) { super(instanceId); }
        abstract void requestStop();
    }

    private final InstanceLifecycleState<?> lifecycle;
    private final Object session;
    private final List<Task> members = new ArrayList<>();

    SessionTasks(InstanceLifecycleState<?> lifecycle, Object session) {
        this.lifecycle = lifecycle;
        this.session = session;
    }

    /** A desktop host keeps its socket and WM worker until their queued close completes. */
    Runnable attachDesktop(String id, Runnable stop) {
        Task host = new Task(id) {
            @Override void requestStop() { stop.run(); }
        };
        if (!admit(host)) return null;
        return () -> {
            remove(host);
            host.done.complete(null);
        };
    }

    boolean admit(Task task) {
        synchronized (lifecycle) {
            if (lifecycle.getRunningSession(task.instanceId) != session || task.owner != null || task.done.isDone()) return false;
            if (task.token != 0 && !lifecycle.drop(task)) return false;
            task.owner = this;
            members.add(task);
            return true;
        }
    }

    boolean current(String id) { return lifecycle.getRunningSession(id) == session; }

    void remove(Task task) {
        synchronized (lifecycle) { members.remove(task); }
    }

    <R extends Task> List<R> snapshot(Class<R> type) {
        synchronized (lifecycle) {
            List<R> result = new ArrayList<>();
            for (Task task : members) if (type.isInstance(task)) result.add(type.cast(task));
            return result;
        }
    }

    /** Snapshot once after detach. Even an already stopping child or an unpublished fork
     * remains in the barrier until its reader or startup owner completes. */
    SessionResourceStack requestStop() {
        SessionResourceStack waits = new SessionResourceStack();
        for (Task task : snapshot(Task.class)) {
            try {
                task.requestStop();
                waits.pushCleanup(task.done::join);
            } catch (Throwable failure) {
                // A failed request may never produce a completion. Drain the
                // other tasks and report failure so the session stays busy.
                waits.pushCleanup(() -> { throw new IllegalStateException("Task stop failed", failure); });
            }
        }
        return waits;
    }
}
