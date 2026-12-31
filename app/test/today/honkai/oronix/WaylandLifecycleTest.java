package today.honkai.oronix;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class WaylandLifecycleTest {
    private static void check(boolean value, String msg) {
        if (!value) throw new AssertionError(msg);
    }

    private static void await(CountDownLatch gate) {
        try {
            check(gate.await(5, TimeUnit.SECONDS), "lifecycle deadlock");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private final Queue<Runnable> main = new ConcurrentLinkedQueue<>();
    private final List<String> events = new ArrayList<>();
    private volatile boolean attached = true;
    private final WaylandLifecycle runs = new WaylandLifecycle(main::add, id -> attached);

    private void drain() {
        for (Runnable r; (r = main.poll()) != null;) r.run();
    }

    private class Driver implements WaylandLifecycle.Driver {
        final CountDownLatch entered = new CountDownLatch(1), exit = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        int prepares, closes, refreshes;
        boolean success = true;
        Throwable failure;
        @Override public void failed(String phase, Throwable error) { failure = error; }

        @Override public boolean prepare(long generation) {
            prepares++;
            check(runs.current() == 0 && generation == runs.lastGeneration() + 1, "preparing is invisible");
            return success;
        }
        @Override public void loop() { entered.countDown(); await(exit); }
        @Override public void recovered(long generation) { refreshes++; }
        @Override public void requestStop() { exit.countDown(); }
        @Override public void finish(long generation) {
            check(runs.current() == 0, "withdraw before closing");
            closes++;
            finished.countDown();
        }
        @Override public void startedOnMain() { events.add("start"); }
        @Override public void stoppedOnMain(long generation) { events.add("stop" + generation); }
    }

    private void recovery() {
        Driver failed = new Driver();
        failed.success = false;
        check(runs.demand("A", true, 0, failed) == 0 && !runs.hasHolders(), "rollback first failure");
        check(runs.lastGeneration() == 0 && failed.closes == 1, "release partial resources");
        Driver first = new Driver();
        check(runs.demand("A", true, 0, first) == 1, "commit");
        await(first.entered);
        check(runs.demand("A", true, 0, first) == 1 && first.prepares == 1, "idempotent acquire");
        runs.post(() -> events.add("open1"));
        drain();
        runs.post(() -> events.add("late title"));
        first.exit.countDown();
        await(first.finished);
        check(runs.hasHolders() && runs.current() == 0, "loop died, lease survived");
        check(runs.demand("B", true, 0, failed) == 0, "rollback new holder on failed recovery");
        check(runs.demand("B", false, 0, failed) == 0 && failed.prepares == 2, "B never acquired");
        Driver next = new Driver();
        check(runs.demand("B", true, 0, next) == 2 && next.refreshes == 1, "new lease recovers A");
        check(runs.current() == 2 && !runs.visibleOnMain(), "service available before UI handoff");
        main.remove().run();
        check(!runs.visibleOnMain(), "cleanup of A cannot activate B");
        runs.post(() -> events.add("open2"));
        runs.post(() -> events.add("close2"));
        drain();
        check(runs.visibleOnMain() && events.equals(List.of("start", "open1", "stop1", "start", "open2", "close2")),
              "MAIN delivery " + events);
        runs.release("B");
        check(runs.current() == 2, "A still owns the lease");
        runs.release("A");
        runs.release("A");
        check(next.closes == 1 && runs.demand(null, false, 0, failed) == 0, "no empty restart");
    }

    private void sharedAttempt(boolean shouldStart) throws Exception {
        CountDownLatch preparing = new CountDownLatch(1), joined = new CountDownLatch(1);
        WaylandLifecycle shared = new WaylandLifecycle(main::add, id -> {
            if ("B".equals(id)) joined.countDown();
            return true;
        });
        Driver a = new Driver() {
            @Override public boolean prepare(long generation) {
                preparing.countDown();
                await(joined);
                return shouldStart;
            }
        };
        Driver b = new Driver();
        CompletableFuture<Long> first = CompletableFuture.supplyAsync(() -> shared.demand("A", true, 0, a));
        await(preparing);
        long second = shared.demand("B", true, 0, b);
        check(first.get(5, TimeUnit.SECONDS) == second && second == (shouldStart ? 1 : 0),
            "concurrent demand shares readiness or failure");
        check(b.prepares == 0 && shared.hasHolders() == shouldStart, "one owner, no automatic retry");
        shared.release("A");
        shared.release("B");
        check(a.closes == 1, "shared resources released once");
    }

    private void concurrentRestart() throws Exception {
        Driver a = new Driver();
        runs.demand("A", true, 0, a);
        CountDownLatch preparing = new CountDownLatch(1), submit = new CountDownLatch(1);
        Driver b = new Driver() {
            @Override public boolean prepare(long generation) {
                preparing.countDown();
                await(submit);
                return super.prepare(generation);
            }
        };
        CompletableFuture<Long> restart = CompletableFuture.supplyAsync(() -> runs.demand(null, false, 1, b));
        await(preparing);
        check(a.closes == 1 && runs.current() == 0, "no overlapping runs");
        CompletableFuture<Void> release = CompletableFuture.runAsync(() -> runs.release("A"));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (runs.hasHolders() && System.nanoTime() < end) Thread.yield();
        check(!runs.hasHolders(), "release can revoke while preparing");
        submit.countDown();
        check(restart.get(5, TimeUnit.SECONDS) == 0L, "cancelled restart");
        release.get(5, TimeUnit.SECONDS);
        check(b.closes == 1 && b.entered.getCount() == 1 && runs.lastGeneration() == 1, "no resurrection");
        drain();
        check(events.equals(List.of("stop1")), "cancelled startup on MAIN");
    }

    private void immediateExit() {
        Driver driver = new Driver() {
            @Override public void recovered(long generation) {
                exit.countDown();
                await(finished);
            }
        };
        check(runs.demand("A", true, 0, driver) == 1, "ready committed before death");
        check(runs.current() == 0 && runs.hasHolders(), "caller cannot write back dead run");
        runs.release("A");
    }

    private void staleRestartAndCleanupFailure() {
        Driver a = new Driver();
        runs.demand("A", true, 0, a);
        Driver b = new Driver() {
            @Override public void finish(long generation) {
                super.finish(generation);
                throw new IllegalStateException("unfinished cleanup");
            }
        };
        check(runs.demand(null, false, 1, b) == 2, "restart replaces observed run");
        Driver c = new Driver();
        check(runs.demand(null, false, 1, c) == 2 && c.prepares == 0, "late restart joins replacement");
        runs.release("A");
        check(runs.current() == 0 && b.closes == 1 && b.failure instanceof IllegalStateException,
            "shared cleanup failure reported without failing instance teardown");
        check(runs.demand("A", true, 0, c) == 3 && c.prepares == 1,
            "same instance can recover on the next demand");
        runs.release("A");
    }

    private void publicationFailures() {
        Driver unavailable = new Driver() {
            @Override public boolean prepare(long generation) {
                throw new UnsatisfiedLinkError("no compositor");
            }
        };
        check(runs.demand("A", true, 0, unavailable) == 0 && unavailable.closes == 1
            && unavailable.failure instanceof UnsatisfiedLinkError && !runs.hasHolders(),
            "optional graphics failure leaves CLI available without a lease");
        WaylandLifecycle rejecting = new WaylandLifecycle(task -> {
            throw new java.util.concurrent.RejectedExecutionException();
        }, id -> true);
        Driver failed = new Driver();
        check(rejecting.demand("A", true, 0, failed) == 0 && !rejecting.hasHolders()
            && rejecting.lastGeneration() == 0 && failed.closes == 1
            && failed.failure instanceof java.util.concurrent.RejectedExecutionException,
            "rejected activation rolls back the provisional lease");

        Driver cancelled = new Driver() {
            @Override public boolean prepare(long generation) {
                attached = false;
                return super.prepare(generation);
            }
        };
        check(runs.demand("A", true, 0, cancelled) == 0, "destroy cancels preparation before worker drain");
        attached = true;
        check(!runs.hasHolders() && runs.lastGeneration() == 0 && cancelled.closes == 1,
            "cancelled session cannot leave a provisional lease");
    }

    public static void main(String[] args) throws Exception {
        new WaylandLifecycleTest().recovery();
        new WaylandLifecycleTest().sharedAttempt(false);
        new WaylandLifecycleTest().sharedAttempt(true);
        new WaylandLifecycleTest().concurrentRestart();
        new WaylandLifecycleTest().immediateExit();
        new WaylandLifecycleTest().publicationFailures();
        new WaylandLifecycleTest().staleRestartAndCleanupFailure();
        System.out.println("Wayland lifecycle and MAIN ordering passed");
    }
}
