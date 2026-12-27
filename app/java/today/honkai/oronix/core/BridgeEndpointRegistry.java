package today.honkai.oronix.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * One bridge lease per instance, including disconnected endpoints and endpoints being torn down.
 * Start and stop callbacks only publish or withdraw local resources under the registry monitor.
 * Callers perform socket cleanup, joins, companion calls and notifications outside the monitor.
 */
public final class BridgeEndpointRegistry<E> {
    public static final class Registration<E> {
        public final boolean accepted;
        public final boolean startedBridge;
        public final E replaced;

        private Registration(boolean accepted, boolean startedBridge, E replaced) {
            this.accepted = accepted;
            this.startedBridge = startedBridge;
            this.replaced = replaced;
        }
    }

    private static final class Entry<E> {
        final E endpoint;
        boolean disconnected;

        Entry(E endpoint) {
            this.endpoint = Objects.requireNonNull(endpoint);
        }
    }

    private final SharedServiceLease lease = new SharedServiceLease();
    private final Map<String, Entry<E>> entries = new LinkedHashMap<>();

    /** Retain the lease across rebind. If replacement fails, call finishUnregister after cleanup. */
    public synchronized E detachForReplace(String instId) {
        return detachForUnregister(instId);
    }

    public synchronized Registration<E> commitRegister(
            String instId, E endpoint, BooleanSupplier isGloballyEnabled, BooleanSupplier onBridgeStart) {
        if (!isGloballyEnabled.getAsBoolean()) return new Registration<>(false, false, null);
        Entry<E> entry = new Entry<>(endpoint);
        boolean starting = !lease.isRunning();
        if (!lease.acquire(instId, onBridgeStart)) return new Registration<>(false, false, null);
        Entry<E> prior = entries.put(instId, entry);
        return new Registration<>(true, starting, prior == null ? null : prior.endpoint);
    }

    /** Withdraw the endpoint immediately but keep its workers alive until teardown completes. */
    public synchronized E detachForUnregister(String instId) {
        Entry<E> removed = entries.remove(instId);
        return removed == null ? null : removed.endpoint;
    }

    /** Returns true only to the caller that stopped the bridge. */
    public synchronized boolean finishUnregister(String instId, Runnable onBridgeStop) {
        // A new registration for this ID may have inherited the lease during teardown.
        if (entries.containsKey(instId)) return false;
        boolean running = lease.isRunning();
        lease.release(instId, onBridgeStop);
        return running && !lease.isRunning();
    }

    public synchronized List<E> disconnectAll() {
        for (Entry<E> entry : entries.values()) entry.disconnected = true;
        return snapshotAll();
    }

    public synchronized boolean reconnectAll() {
        boolean changed = false;
        for (Entry<E> entry : entries.values()) {
            changed |= entry.disconnected;
            entry.disconnected = false;
        }
        return changed;
    }

    public synchronized boolean isEndpointActive(String instId) {
        Entry<E> entry = entries.get(instId);
        return entry != null && !entry.disconnected;
    }

    /**
     * Check worker identity so retired endpoints cannot inherit their replacement's access.
     * Object keeps the String ID overload unambiguous even for a registry of strings.
     */
    public synchronized boolean isEndpointActive(Object endpoint) {
        for (Entry<E> entry : entries.values()) {
            if (entry.endpoint == endpoint) return !entry.disconnected;
        }
        return false;
    }

    public synchronized int activeCount() {
        int active = 0;
        for (Entry<E> entry : entries.values()) {
            if (!entry.disconnected) active++;
        }
        return active;
    }

    public synchronized List<E> snapshotAll() {
        List<E> snapshot = new ArrayList<>(entries.size());
        for (Entry<E> entry : entries.values()) snapshot.add(entry.endpoint);
        return snapshot;
    }

    public synchronized List<E> snapshotActive() {
        List<E> snapshot = new ArrayList<>(entries.size());
        for (Entry<E> entry : entries.values()) {
            if (!entry.disconnected) snapshot.add(entry.endpoint);
        }
        return snapshot;
    }

    public synchronized boolean hasHolders() { return lease.hasHolders(); }
    public synchronized boolean isBridgeRunning() { return lease.isRunning(); }
}
