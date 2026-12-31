package today.honkai.oronix.platform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import today.honkai.oronix.platform.InstanceLifecycleState.State;

public final class InstanceLifecycleStateTest {
    private static int passed;
    private static final String ID = "A";
    private static final Runnable NO_DISPATCH = () -> { throw new AssertionError("unexpected stop request"); };

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }

    private static Object start(InstanceLifecycleState<Object> state, String id) {
        Object session = new Object();
        check(state.beginStart(id).existing == null, "new start");
        check(state.commitStart(id, session), "commit");
        return session;
    }

    private static void testStartAndAbort() throws Exception {
        InstanceLifecycleState<Object> state = new InstanceLifecycleState<>();
        check(state.state(ID) == State.STOPPED && !state.isStoppingOrActive(ID), "initially stopped");
        check(state.beginStart(ID).existing == null, "startup reserved");
        check(state.isStoppingOrActive(ID) && state.state(ID) == State.STARTING, "starting is busy");
        check(state.beginStart(ID) == null && !state.tryBeginMutation(ID), "duplicate start and delete blocked");
        check(state.runningCount() == 0 && state.getRunningSession(ID) == null, "unpublished start");
        state.abortStart(ID);
        check(state.state(ID) == State.STOPPED, "failed startup releases slot");
        state.beginStart(ID);
        check(state.beginStop(ID) == null, "starter retains cleanup ownership");
        check(state.state(ID) == State.STOPPING && !state.commitStart(ID, new Object()), "cancel wins commit");
        state.finishStop(ID, null);
        check(!state.tryBeginMutation(ID), "stop cannot finish rollback");
        state.abortStart(ID);
        check(state.state(ID) == State.STOPPED, "rollback completed");

        state.beginStart(ID);
        check(!state.awaitStoppedAndBeginMutation(ID, NO_DISPATCH, 1), "mutation waits for startup rollback");
        check(!state.commitStart(ID, new Object()), "cancelled start stays cancelled after timeout");
        state.abortStart(ID);
        check(state.awaitStoppedAndBeginMutation(ID, NO_DISPATCH, 0), "stopped enters immediately");
        check(!state.isStoppingOrActive(ID) && state.state(ID) == State.MUTATING, "mutating exclusively");
        check(state.beginStart(ID) == null && !state.commitStart(ID, new Object()), "start blocked by mutation");
        check(!state.awaitStoppedAndBeginMutation(ID, NO_DISPATCH, 0), "second mutation denied");
        check(state.beginStopAll().isEmpty() && state.state(ID) == State.MUTATING, "stopAll ignores mutation");
        state.endMutation(ID);
        Object session = start(state, ID);
        check(state.beginStart(ID).existing == session, "queued starts reuse the published session");
        state.abortStart(ID);
        check(state.getRunningSession(ID) == session, "late abort ignored");
    }

    private static void testStopAndDestroy(ExecutorService pool, boolean destroy) throws Exception {
        InstanceLifecycleState<Object> state = new InstanceLifecycleState<>();
        Object a = start(state, ID);
        Object b = start(state, "B");
        state.beginStart("C");
        check(state.snapshotRunning().equals(List.of(a, b)) && state.runningCount() == 2, "published order");
        check(state.detachAllForDestroy(() -> false).isEmpty() && state.runningCount() == 2, "stale destroy");

        CountDownLatch dispatched = new CountDownLatch(1);
        Future<Boolean> deleting = pool.submit(() ->
            state.awaitStoppedAndBeginMutation(ID, () -> {
                if (Thread.holdsLock(state)) throw new AssertionError("stop dispatched under registry lock");
                dispatched.countDown();
            }, 10_000));
        check(dispatched.await(5, TimeUnit.SECONDS), "mutation requested stop");
        check(state.beginStart(ID) == null, "reservation excludes restart before dispatch completes");
        check(!state.awaitStoppedAndBeginMutation(ID, NO_DISPATCH, 0), "only one waiter");
        if (destroy) {
            List<Object> leftover = state.detachAllForDestroy(() -> true);
            check(leftover.equals(List.of(a, b)), "destroy owns published sessions exactly once");
            check(!state.commitStart("C", new Object()), "destroy cancels unpublished start");
            state.abortStart("C");
            state.finishStop("B", b);
            check(state.runningCount() == 0 && state.snapshotRunning().isEmpty(), "destroy hides sessions");
        } else {
            check(state.beginStop(ID) == a && state.beginStop(ID) == null, "one stop owner");
            check(state.runningCount() == 1 && state.snapshotRunning().equals(List.of(b)), "only B visible");
        }
        check(state.getRunningSession(ID) == null && state.isStoppingOrActive(ID), "teardown hidden but busy");
        check(state.beginStart(ID) == null && !state.tryBeginMutation(ID), "cleanup owns rootfs");
        state.finishStop(ID, b);
        check(!deleting.isDone() && state.state(ID) == State.STOPPING, "only matching completion can wake delete");
        state.finishStop(ID, a);
        check(deleting.get(5, TimeUnit.SECONDS), "delete unblocked");
        check(state.state(ID) == State.MUTATING && state.beginStart(ID) == null, "exclusive handoff");
        state.endMutation(ID);
        Object next = start(state, ID);
        state.beginStop(ID);
        state.finishStop(ID, a);
        check(state.state(ID) == State.STOPPING, "stale completion cannot retire next session");
        state.finishStop(ID, next);
        check(state.state(ID) == State.STOPPED, "next generation stopped");
    }

    private static void testTimeoutAndInterruption(ExecutorService pool) throws Exception {
        InstanceLifecycleState<Object> state = new InstanceLifecycleState<>();
        Object session = start(state, ID);
        state.beginStop(ID);
        check(!state.awaitStoppedAndBeginMutation(ID, NO_DISPATCH, 1), "unfinished stop times out");
        check(state.state(ID) == State.STOPPING && state.beginStart(ID) == null, "timeout never mutates");
        state.finishStop(ID, session);
        check(state.tryBeginMutation(ID), "timeout released reservation");
        state.endMutation(ID);

        Object next = start(state, ID);
        CompletableFuture<Thread> waiting = new CompletableFuture<>();
        Future<Boolean> interrupted = pool.submit(() -> {
            try {
                return state.awaitStoppedAndBeginMutation(ID, () -> waiting.complete(Thread.currentThread()), 10_000);
            } catch (InterruptedException expected) {
                return false;
            }
        });
        waiting.get(5, TimeUnit.SECONDS).interrupt();
        check(!interrupted.get(5, TimeUnit.SECONDS), "interrupt aborts mutation");
        check(state.beginStart(ID).existing == next, "interrupt releases reservation");

        try {
            state.awaitStoppedAndBeginMutation(ID, () -> { throw new IllegalStateException(); }, 10_000);
            throw new AssertionError("dispatch failure swallowed");
        } catch (IllegalStateException expected) {
            check(state.beginStart(ID).existing == next, "dispatch exception releases reservation");
        }
        check(state.awaitStoppedAndBeginMutation(ID, () -> {
            state.finishStop(ID, state.beginStop(ID));
            check(state.beginStart(ID) == null, "no restart between completion and wakeup");
        }, 10_000), "synchronous finish is remembered");
        state.endMutation(ID);
    }

    private static void testFailedCleanup() throws Exception {
        InstanceLifecycleState<Object> state = new InstanceLifecycleState<>();
        Object session = start(state, ID);
        check(!state.awaitStoppedAndBeginMutation(ID, () -> {
            state.beginStop(ID);
            state.failCleanup(ID, session, new IllegalStateException("teardown failed"));
            state.finishStop(ID, session);
        }, 10_000), "exceptional completion aborts the waiting mutation");
        check(state.state(ID) == State.STOPPING && state.beginStart(ID) == null, "failed teardown stays busy");
        check(!state.awaitStoppedAndBeginMutation(ID, NO_DISPATCH, 0), "later delete cannot bypass failure");
        state.beginStart("B");
        state.failCleanup("B", null, new IllegalStateException("rollback failed"));
        state.abortStart("B");
        check(!state.tryBeginMutation("B"), "failed startup rollback protects rootfs");
    }

    private static void testConcurrentStopAll(ExecutorService pool) throws Exception {
        InstanceLifecycleState<Object> state = new InstanceLifecycleState<>();
        Object a = start(state, ID);
        Object b = start(state, "B");
        CountDownLatch gate = new CountDownLatch(1);
        Future<Object> single = pool.submit(() -> { gate.await(); return state.beginStop(ID); });
        Future<List<Object>> all = pool.submit(() -> { gate.await(); return state.beginStopAll(); });
        gate.countDown();
        List<Object> batch = all.get(5, TimeUnit.SECONDS);
        Object individual = single.get(5, TimeUnit.SECONDS);
        check((individual == a && batch.equals(List.of(b))) ||
            (individual == null && batch.equals(List.of(a, b))), "one owner per instance");
        check(state.beginStopAll().isEmpty() && state.beginStop("B") == null, "repeat stop idempotent");
        check(state.detachAllForDestroy(() -> true).isEmpty(), "destroy skips in-flight cleanup");
        state.finishStop(ID, a);
        state.finishStop("B", b);
        check(!state.isStoppingOrActive(ID) && !state.isStoppingOrActive("B"), "both retired");
    }

    private static void testScheduledStop() {
        InstanceLifecycleState<Object> state = new InstanceLifecycleState<>();
        ArrayDeque<Runnable> worker = new ArrayDeque<>();
        List<Object> signals = new ArrayList<>();
        class Batch implements InstanceLifecycleState.StopBatch<Object> {
            final List<Object> owned = new ArrayList<>();
            @Override public void signal(Object session) {
                check(!Thread.holdsLock(state), "stop signal under lifecycle lock");
                owned.add(session);
                signals.add(session);
            }
            @Override public void run() {
                check(!Thread.holdsLock(state), "wait under lifecycle lock");
                for (Object s : owned) state.finishStop(ID, s);
            }
        }

        // RESTART detaches on receipt. STOP arrives while the old generation is
        // draining and must execute after the restart's queued start.
        Object old = start(state, ID);
        state.scheduleStop(ID, worker::add, () -> true, new Batch());
        worker.add(() -> start(state, ID));
        check(state.state(ID) == State.STOPPING && signals.equals(List.of(old)), "deferred initial stop");
        state.scheduleStop(ID, worker::add, () -> true, new Batch());
        check(signals.equals(List.of(old)), "second stop took old teardown");
        worker.remove().run();
        worker.remove().run();
        Object replacement = state.getRunningSession(ID);
        check(replacement != null && replacement != old, "restart did not publish");
        worker.remove().run();
        check(signals.equals(List.of(old, replacement)) && state.state(ID) == State.STOPPED,
            "STOP following RESTART left the replacement running");

        state.beginStart(ID);
        worker.add(() -> start(state, ID)); // second START already queued
        state.scheduleStop(ID, worker::add, () -> true, new Batch());
        worker.add(() -> start(state, ID)); // third START submitted after STOP
        check(!state.commitStart(ID, new Object()), "stop during startup allowed publication");
        state.abortStart(ID);
        worker.remove().run();
        Object earlier = state.getRunningSession(ID);
        worker.remove().run();
        check(earlier != null && state.state(ID) == State.STOPPED, "queued start survived STOP");
        worker.remove().run();
        Object fresh = state.getRunningSession(ID);
        check(fresh != null && fresh != earlier, "later start cancelled by earlier STOP");

        state.scheduleStop(null, worker::add, () -> false, new Batch());
        Object other = start(state, "B");
        worker.remove().run();
        check(state.state(ID) == State.STOPPED && state.getRunningSession("B") == other,
            "destroyed worker lost its detached owner or stopped another service's session");

        state.scheduleStop(ID, worker::add, () -> true, new Batch());
        Object queued = start(state, ID);
        worker.remove().run();
        check(signals.equals(List.of(old, replacement, earlier, fresh, queued)), "queued start escaped FIFO stop");
    }

    public static void main(String[] args) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            testStartAndAbort();
            testStopAndDestroy(pool, false);
            testStopAndDestroy(pool, true);
            testTimeoutAndInterruption(pool);
            testFailedCleanup();
            testConcurrentStopAll(pool);
            testScheduledStop();
        } finally {
            pool.shutdownNow();
        }
        System.out.println("InstanceLifecycleStateTest: all " + passed + " checks passed");
    }
}
