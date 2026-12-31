package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Per-instance ownership. The starter owns rollback until commit, then exactly one stopper
 * owns teardown. The session identity protects the next generation from stale completions.
 */
public final class InstanceLifecycleState<T> {
    public enum State { STOPPED, STARTING, RUNNING, STOPPING, MUTATING }

    private static final class Slot<T> {
        State state;
        T session;
        CompletableFuture<Void> mutationWaiter;

        Slot(State state) { this.state = state; }
    }

    public static final class Start<T> {
        public final T existing;
        private Start(T existing) { this.existing = existing; }
    }

    private final Map<String, Slot<T>> slots = new LinkedHashMap<>();

    // Only unbound commands live here. An intent identifies its own request, never a
    // bucket of waiters for the same ID. Binding moves the entry into one SessionTasks.
    private final Map<Integer, SessionTasks.Request> pending = new LinkedHashMap<>();
    private int nextToken = 1;

    synchronized <R extends SessionTasks.Request> R submit(R request) {
        if (request.token != 0) throw new IllegalStateException("Request already submitted");
        request.token = nextToken++;
        pending.put(request.token, request);
        return request;
    }

    synchronized boolean drop(SessionTasks.Request request) {
        return pending.remove(request.token, request);
    }

    synchronized <R extends SessionTasks.Request> R pending(int token, Class<R> type) {
        SessionTasks.Request r = pending.get(token);
        return type.isInstance(r) ? type.cast(r) : null;
    }

    synchronized <R extends SessionTasks.Task> List<R> waiting(Class<R> type) {
        List<R> result = new ArrayList<>();
        for (SessionTasks.Request r : pending.values()) if (type.isInstance(r)) result.add(type.cast(r));
        return result;
    }

    /** Includes detached owners until teardown finishes, e.g. to protect their PTY PIDs. */
    synchronized List<T> snapshotOwned() {
        List<T> owned = new ArrayList<>();
        for (Slot<T> slot : slots.values()) if (slot.session != null) owned.add(slot.session);
        return owned;
    }

    public synchronized State state(String id) {
        Slot<T> slot = slots.get(id);
        return slot == null ? State.STOPPED : slot.state;
    }

    public synchronized boolean isStoppingOrActive(String id) {
        State state = state(id);
        return state == State.STARTING || state == State.RUNNING || state == State.STOPPING;
    }

    /** Null means busy. A start with no existing session owns the new STARTING slot. */
    public synchronized Start<T> beginStart(String id) {
        Slot<T> slot = slots.get(id);
        if (slot == null) {
            slots.put(id, new Slot<>(State.STARTING));
            return new Start<>(null);
        }
        return slot.state == State.RUNNING && slot.mutationWaiter == null
            ? new Start<>(slot.session) : null;
    }

    /** A stop during startup transfers no resources. The starter must roll back and abort. */
    public synchronized boolean commitStart(String id, T session) {
        Slot<T> slot = slots.get(id);
        if (slot == null || slot.state != State.STARTING) return false;
        slot.session = Objects.requireNonNull(session);
        slot.state = State.RUNNING;
        return true;
    }

    public synchronized void abortStart(String id) {
        Slot<T> slot = slots.get(id);
        if (slot != null && slot.session == null
                && (slot.state == State.STARTING || slot.state == State.STOPPING)) {
            stopped(id, slot);
        }
    }

    public synchronized T getRunningSession(String id) {
        Slot<T> slot = slots.get(id);
        return slot != null && slot.state == State.RUNNING ? slot.session : null;
    }

    public synchronized int runningCount() {
        int count = 0;
        for (Slot<T> slot : slots.values()) if (slot.state == State.RUNNING) count++;
        return count;
    }

    public synchronized List<T> snapshotRunning() {
        List<T> running = new ArrayList<>();
        for (Slot<T> slot : slots.values()) {
            if (slot.state == State.RUNNING) running.add(slot.session);
        }
        return running;
    }

    public synchronized T beginStop(String id) {
        Slot<T> slot = slots.get(id);
        if (slot == null || (slot.state != State.RUNNING && slot.state != State.STARTING)) return null;
        slot.state = State.STOPPING;
        return slot.session;
    }

    public synchronized List<T> beginStopAll() {
        List<T> detached = new ArrayList<>();
        for (String id : slots.keySet()) {
            T session = beginStop(id);
            if (session != null) detached.add(session);
        }
        return detached;
    }

    interface StopBatch<T> extends Runnable {
        void signal(T session);
    }

    /** Close admission immediately, even if the worker is in a launch. A stop directed at
     * a starting or running generation never looks up that ID again. Unstarted commands
     * ahead of this stop in the FIFO can only be detached on the original service worker. */
    void scheduleStop(String id, Executor worker, BooleanSupplier active, StopBatch<T> batch) {
        List<T> now;
        Supplier<List<T>> queued;
        synchronized (this) {
            if (id == null) {
                now = beginStopAll();
                queued = this::beginStopAll;
            } else if (state(id) == State.STOPPED || state(id) == State.STOPPING) {
                // An earlier START or RESTART can still publish before our FIFO turn.
                // The prior stopper alone owns the session currently being drained.
                now = Collections.emptyList();
                queued = () -> detachOne(id);
            } else {
                now = detachOne(id);
                queued = Collections::emptyList;
            }
        }
        now.forEach(batch::signal);
        worker.execute(() -> {
            List<T> earlier;
            synchronized (this) {
                earlier = active.getAsBoolean() ? queued.get() : Collections.emptyList();
            }
            earlier.forEach(batch::signal);
            batch.run();
        });
    }

    private List<T> detachOne(String id) {
        T session = beginStop(id);
        return session == null ? Collections.emptyList() : Collections.singletonList(session);
    }

    /** Invalidate the service and its in-flight starts under the same lock as commitStart. */
    public synchronized List<T> detachAllForDestroy(BooleanSupplier detachOwner) {
        return detachOwner.getAsBoolean() ? beginStopAll() : Collections.emptyList();
    }

    public synchronized void finishStop(String id, T session) {
        Slot<T> slot = slots.get(id);
        if (slot != null && slot.state == State.STOPPING && session != null && slot.session == session) {
            stopped(id, slot);
        }
    }

    /** An exceptional teardown cannot certify the rootfs as idle, even for a later request. */
    public synchronized void failCleanup(String id, T session, Throwable failure) {
        Slot<T> slot = slots.get(id);
        if (slot == null || slot.session != session
                || (slot.state != State.STARTING && slot.state != State.STOPPING)) return;
        slot.state = State.STOPPING;
        if (slot.mutationWaiter == null) slot.mutationWaiter = new CompletableFuture<>();
        slot.mutationWaiter.completeExceptionally(failure);
    }

    private void stopped(String id, Slot<T> slot) {
        if (slot.mutationWaiter != null && slot.mutationWaiter.isCompletedExceptionally()) return;
        slot.session = null;
        slot.state = State.STOPPED;
        if (slot.mutationWaiter == null) slots.remove(id);
        else slot.mutationWaiter.complete(null);
    }

    public synchronized boolean tryBeginMutation(String id) {
        if (slots.containsKey(id)) return false;
        slots.put(id, new Slot<>(State.MUTATING));
        return true;
    }

    /**
     * Reserve the next STOPPED transition so a queued restart cannot slip in before the
     * waiter wakes. Dispatch and wait outside the registry lock, including on synchronous stop.
     */
    public boolean awaitStoppedAndBeginMutation(String id, Runnable triggerStop, long timeoutMs)
            throws InterruptedException {
        Slot<T> slot;
        boolean dispatch;
        synchronized (this) {
            if (tryBeginMutation(id)) return true;
            slot = slots.get(id);
            if (!isStoppingOrActive(id) || slot.mutationWaiter != null) return false;
            slot.mutationWaiter = new CompletableFuture<>();
            dispatch = slot.state == State.RUNNING;
            if (slot.state == State.STARTING) beginStop(id);
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            if (dispatch) triggerStop.run();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            slot.mutationWaiter.get(remaining, TimeUnit.NANOSECONDS);
            synchronized (this) {
                slot.state = State.MUTATING;
                return true;
            }
        } catch (ExecutionException | TimeoutException failed) {
            return false;
        } finally {
            synchronized (this) {
                if (!slot.mutationWaiter.isCompletedExceptionally()) slot.mutationWaiter = null;
                if (slot.state == State.STOPPED) slots.remove(id);
            }
        }
    }

    public synchronized void endMutation(String id) {
        if (state(id) != State.MUTATING) throw new IllegalStateException("No active mutation for " + id);
        slots.remove(id);
    }
}
