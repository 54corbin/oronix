package today.honkai.oronix.core;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One companion's connection. The main queue serializes binding, registration and timers.
 * Workers share only the handoff from waiting to using a session. Never call the driver,
 * perform IPC or deliver business results while holding the handoff lock.
 */
public final class CompanionLinkLifecycle<S> {
    interface Driver<S> {
        boolean permitted();
        boolean hasDemand();
        void bind(Binding binding);
        void unbind();
        void connected(S session);
        void retired(S old);
        void post(Runnable task);
        void delay(Runnable task, long ms);
        void cancel(Runnable task);
    }

    static final class Binding {}

    // Created on each connection, including reconnects on the same system binding.
    static final class Slot<S> {
        private S session;
        private int users;
    }

    public static final class Operation<S> implements AutoCloseable {
        private final CompanionLinkLifecycle<S> owner;
        private final CountDownLatch ready = new CountDownLatch(1);
        private Slot<S> slot;

        private Operation(CompanionLinkLifecycle<S> owner) { this.owner = owner; }

        private void assign(Slot<S> active) {
            slot = active;
            if (active != null) active.users++;
            ready.countDown();
        }

        /** Also used for synchronous calls without a pending result table. */
        public S session() {
            synchronized (owner) {
                return slot != null && slot == owner.current ? slot.session : null;
            }
        }

        /** Only insert into this session's local table here. No calls out or blocking work. */
        public boolean attach(Runnable insert) {
            synchronized (owner) {
                if (slot == null || slot != owner.current) return false;
                insert.run();
                return true;
            }
        }

        @Override public void close() {
            synchronized (owner) {
                if (slot != null) {
                    Slot<S> old = slot;
                    slot = null;
                    if (--old.users != 0 || old != owner.current) return;
                } else if (!owner.waiting.remove(this)) {
                    return;
                }
            }
            owner.driver.post(owner::checkIdle);
        }
    }

    private final Driver<S> driver;
    private final Set<Operation<S>> waiting = new HashSet<>();
    private Slot<S> current;
    private Binding binding;
    private Runnable idle;
    private Runnable retry;
    private int attempts;

    CompanionLinkLifecycle(Driver<S> driver) { this.driver = driver; }

    synchronized S active() { return current == null ? null : current.session; }
    synchronized boolean owns(Slot<S> slot) { return slot != null && slot == current; }

    // Admission happens on the calling thread. A disable before the main queue runs
    // must fail this waiter, even if a new consumer has already enabled the bridge again.
    Operation<S> acquire(long timeoutMs) {
        Operation<S> op = new Operation<>(this);
        synchronized (this) {
            if (current != null && current.session != null) {
                op.assign(current);
                return op;
            }
            waiting.add(op);
        }
        driver.post(() -> {
            synchronized (this) {
                if (!waiting.contains(op)) return;
            }
            reconcile();
        });
        try {
            if (op.ready.await(timeoutMs, TimeUnit.MILLISECONDS) && op.session() != null) return op;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        op.close();
        return null;
    }

    private boolean needed() {
        if (driver.hasDemand()) return true;
        return busy();
    }

    private synchronized boolean busy() {
        return !waiting.isEmpty() || (current != null && current.users > 0);
    }

    void reconcile() {
        if (!driver.permitted()) {
            disable();
        } else if (!needed()) {
            checkIdle();
        } else {
            cancelIdle();
            if (binding != null || retry != null) return;
            binding = new Binding();
            driver.bind(binding);
        }
    }

    /** An explicit refresh needs a local update while waiting. Unbind already notifies. */
    S refresh(Runnable offline) {
        Binding previous = binding;
        reconcile();
        S session = active();
        if (session == null && (previous == null || binding != null)) offline.run();
        return session;
    }

    /** Recheck the original request on main when package verification finishes. */
    boolean mayBind(Binding source) {
        if (source != binding) return false;
        if (!driver.permitted()) {
            disable();
            return false;
        }
        if (needed()) return true;
        releaseBinding(detach());
        return false;
    }

    Slot<S> connected(Binding source) {
        if (source != binding) return null;
        retire(detach());
        synchronized (this) {
            current = new Slot<>();
            return current;
        }
    }

    void publish(Slot<S> slot, S session) {
        if (!owns(slot) || slot.session != null) return;
        if (session == null || !driver.permitted()) {
            disable();
            return;
        }
        synchronized (this) {
            slot.session = session;
            for (Operation<S> op : waiting) op.assign(slot);
            waiting.clear();
        }
        driver.connected(session);
        checkIdle();
    }

    // Registration can succeed even when the first device, status or host sync always fails.
    void synced(S session) {
        if (session == active()) attempts = 0;
    }

    void disconnected(Binding source) {
        if (source == binding) {
            retire(detach());
            checkIdle();
        }
    }

    void rejected(Binding source) {
        if (source == binding) disable();
    }

    void lost(Binding source) {
        if (source != binding) return;
        releaseBinding(detach());
        if (!needed() || !driver.permitted() || attempts >= 3) {
            disable();
            return;
        }
        retry = new Runnable() {
            @Override public void run() {
                if (retry != this) return;
                retry = null;
                reconcile();
            }
        };
        driver.delay(retry, 250L << attempts++);
    }

    void disable() {
        cancelRetry();
        attempts = 0;
        Slot<S> old;
        synchronized (this) {
            // Admission must see the waiting queue and registration retire together.
            old = detach();
            for (Operation<S> op : waiting) op.assign(null);
            waiting.clear();
        }
        releaseBinding(old);
    }

    private synchronized Slot<S> detach() {
        Slot<S> old = current;
        current = null;
        return old;
    }

    private void retire(Slot<S> old) {
        if (old != null) driver.retired(old.session);
    }

    private void releaseBinding(Slot<S> old) {
        cancelIdle();
        if (binding == null) return;
        binding = null;
        retire(old);
        driver.unbind();
    }

    private void checkIdle() {
        if (needed()) return;
        cancelRetry();
        attempts = 0;
        if (binding == null || idle != null) return;
        idle = new Runnable() {
            @Override public void run() {
                if (idle != this) return;
                idle = null;
                if (driver.hasDemand()) return;
                // A worker may acquire an already connected session between timer ticks.
                Slot<S> old;
                synchronized (CompanionLinkLifecycle.this) {
                    if (busy()) return;
                    old = detach();
                }
                releaseBinding(old);
            }
        };
        driver.delay(idle, 5_000L);
    }

    private void cancelIdle() {
        if (idle != null) driver.cancel(idle);
        idle = null;
    }

    private void cancelRetry() {
        if (retry != null) driver.cancel(retry);
        retry = null;
    }
}
