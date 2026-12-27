package today.honkai.oronix.core;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * One lease per instance, retained across native service restarts. Lifecycle callbacks run
 * under the lease monitor. Input, audio and display hot paths only read the volatile state.
 */
public final class SharedServiceLease {
    private final LinkedHashSet<String> holders = new LinkedHashSet<>();
    private volatile boolean running;

    public synchronized boolean acquire(String holderId, BooleanSupplier starter) {
        boolean added = holders.add(Objects.requireNonNull(holderId));
        if (running) return true;
        boolean started = false;
        try {
            started = starter.getAsBoolean();
            return started;
        } finally {
            running = started;
            if (!started && added) holders.remove(holderId);
        }
    }

    public synchronized void release(String holderId, Runnable stopper) {
        if (!holders.remove(holderId) || !holders.isEmpty() || !running) return;
        running = false;
        stopper.run();
    }

    public synchronized void markStopped() { running = false; }
    public synchronized void markStarted() { running = true; }
    public synchronized boolean hasHolders() { return !holders.isEmpty(); }
    public synchronized int holderCount() { return holders.size(); }
    public boolean isRunning() { return running; }
}
