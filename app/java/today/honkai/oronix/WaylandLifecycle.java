package today.honkai.oronix;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.function.Predicate;

/** One compositor loop at a time. Only the owner publishes readiness and retires the run. */
final class WaylandLifecycle {
    interface Driver {
        boolean prepare(long generation);
        void loop();
        void recovered(long generation);
        void requestStop();
        void finish(long generation);
        void startedOnMain();
        void stoppedOnMain(long generation);
    }

    private enum Phase { PREPARING, RUNNING, STOPPING }

    private static final class Run {
        final Driver driver;
        final CountDownLatch ready = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        Phase phase = Phase.PREPARING;
        long generation;
        Throwable failure;
        Throwable cleanupFailure;

        Run(Driver driver) { this.driver = driver; }
    }

    private static final class Lease {
        Run pending;
        Lease(Run pending) { this.pending = pending; }
    }

    private final Map<String, Lease> holders = new HashMap<>();
    private final Executor main;
    private final Predicate<String> activeSession;
    private Run tail;
    private long lastGeneration;
    private volatile long live;
    private long onMain;

    WaylandLifecycle(Executor main, Predicate<String> activeSession) {
        this.main = main;
        this.activeSession = activeSession;
    }

    synchronized boolean hasHolders() {
        for (String id : holders.keySet()) if (activeSession.test(id)) return true;
        return false;
    }
    synchronized long lastGeneration() { return lastGeneration; }
    long current() { return live; }
    boolean visibleOnMain() { return onMain != 0 && onMain == live; }

    // Only the single JNI consumer posts here. No successor can start until its loop returns.
    void post(Runnable task) {
        long source = live;
        if (source != 0) main.execute(() -> {
            if (source == live && source == onMain) task.run();
        });
    }

    /** Replace only the generation observed unhealthy by the caller, or join its replacement. */
    long demand(String holder, boolean acquire, long replace, Driver driver) {
        Run run, previous = null;
        Lease lease;
        boolean start = false, signal = false;
        synchronized (this) {
            lease = holders.get(holder);
            if (holder == null ? !hasHolders() : !activeSession.test(holder) || (!acquire && lease == null)) {
                return 0;
            }
            if (live != 0 && live == replace) {
                signal = retire(tail);
            }
            if (tail == null || tail.phase == Phase.STOPPING) {
                previous = tail;
                tail = new Run(driver);
                start = true;
            }
            run = tail;
            if (acquire && lease == null) {
                lease = new Lease(run.phase == Phase.PREPARING ? run : null);
                holders.put(holder, lease);
            }
        }
        if (start) {
            try {
                if (previous != null) stopAndWait(previous, signal);
                new Thread(() -> serve(run), "Wayland").start();
            } catch (Throwable t) {
                complete(run, t, previous == null ? null : previous.cleanupFailure);
            }
        }
        await(run.ready);
        // Filesystem and Xwayland refresh belong to the requesting worker, outside the loop.
        if (start && run.generation != 0 && run.generation == live) driver.recovered(run.generation);
        synchronized (this) {
            if (run.failure != null) throw new IllegalStateException("Wayland startup failed", run.failure);
            if (holder != null && holders.get(holder) != lease) return 0;
            // An acquired lease survives an exit immediately after the readiness commit.
            return acquire || run.generation == live ? run.generation : 0;
        }
    }

    void release(String holder) {
        Run run;
        boolean signal;
        synchronized (this) {
            if (holders.remove(holder) == null || !holders.isEmpty() || tail == null) return;
            run = tail;
            signal = retire(run);
        }
        stopAndWait(run, signal);
    }

    private boolean retire(Run run) {
        boolean signal = run.phase == Phase.RUNNING;
        if (signal) live = 0;
        if (run.phase == Phase.PREPARING) holders.values().removeIf(l -> l.pending == run);
        run.phase = Phase.STOPPING;
        return signal;
    }

    private void stopAndWait(Run run, boolean signal) {
        // Serialize just the wake against teardown. A late stop must never reach a reused FD.
        if (signal) synchronized (run) {
            if (run.done.getCount() != 0) run.driver.requestStop();
        }
        await(run.done);
        if (run.cleanupFailure != null) throw new IllegalStateException("Wayland cleanup failed", run.cleanupFailure);
    }

    private void serve(Run run) {
        Throwable failure = null;
        try {
            long candidate;
            synchronized (this) {
                if (run.phase != Phase.PREPARING) return;
                candidate = lastGeneration + 1;
            }
            if (!run.driver.prepare(candidate)) return;
            synchronized (this) {
                // Service destruction detaches sessions before the worker can drain their leases.
                if (run.phase != Phase.PREPARING || !hasHolders()) return;
                // A rejected post must still roll back the provisional leases. MAIN can only
                // observe the commit after this short critical section.
                main.execute(() -> activate(run));
                for (Lease lease : holders.values()) lease.pending = null;
                run.phase = Phase.RUNNING;
                run.generation = lastGeneration = candidate;
                live = candidate;
                run.ready.countDown();
            }
            run.driver.loop();
        } catch (Throwable t) {
            failure = t;
        } finally {
            synchronized (this) { retire(run); }
            synchronized (run) {
                Throwable cleanupFailure = null;
                try {
                    run.driver.finish(run.generation);
                } catch (Throwable t) {
                    cleanupFailure = t;
                }
                try {
                    if (run.generation != 0) main.execute(() -> {
                        onMain = 0;
                        run.driver.stoppedOnMain(run.generation);
                    });
                } catch (Throwable t) {
                    cleanupFailure = t;
                }
                complete(run, failure, cleanupFailure);
            }
        }
    }

    private void activate(Run run) {
        synchronized (this) {
            if (run.phase != Phase.RUNNING) return;
            onMain = run.generation;
        }
        run.driver.startedOnMain();
    }

    private synchronized void complete(Run run, Throwable failure, Throwable cleanupFailure) {
        retire(run);
        if (tail == run && cleanupFailure == null) tail = null;
        if (run.ready.getCount() != 0) run.failure = failure != null ? failure : cleanupFailure;
        run.cleanupFailure = cleanupFailure;
        run.ready.countDown();
        run.done.countDown();
    }

    private static void await(CountDownLatch latch) {
        boolean interrupted = false;
        for (;;) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
