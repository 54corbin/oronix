package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/** One entry from service submission through rollback or reader completion. */
final class AppLaunchLifecycle<P> {
    private enum Phase { QUEUED, STARTING_INSTANCE, PREPARING, SPAWNING, RUNNING, STOPPING }

    static final class Request<P> {
        final int token;
        final String instanceId, appKey;
        private final CompletableFuture<Void> done = new CompletableFuture<>();
        private Phase phase = Phase.QUEUED;
        private Runnable revoke;
        private P running;

        Request(int token, String instanceId, String appKey) {
            this.token = token;
            this.instanceId = instanceId;
            this.appKey = appKey;
        }
    }

    private final Map<Integer, Request<P>> entries = new LinkedHashMap<>();
    private final Consumer<P> stop;
    private int nextToken = 1;

    AppLaunchLifecycle(Consumer<P> stop) { this.stop = stop; }

    synchronized Request<P> submit(String instanceId, String appKey) {
        int token = nextToken++;
        Request<P> request = new Request<>(token, instanceId, appKey);
        entries.put(token, request);
        return request;
    }

    synchronized Request<P> claim(int token) {
        Request<P> r = entries.get(token);
        if (r == null || r.phase != Phase.QUEUED) return null;
        r.phase = Phase.STARTING_INSTANCE;
        return r;
    }

    synchronized boolean active(Request<P> r) {
        return entries.get(r.token) == r && r.phase != Phase.STOPPING;
    }

    synchronized boolean bind(Request<P> r) {
        if (!active(r) || r.phase != Phase.STARTING_INSTANCE) return false;
        r.phase = Phase.PREPARING;
        return true;
    }

    /** Publish window metadata and commit to fork in the same transition as cancellation. */
    synchronized boolean beginSpawn(Request<P> r, Supplier<Runnable> register) {
        if (!active(r) || r.phase != Phase.PREPARING) return false;
        r.revoke = register.get();
        r.phase = Phase.SPAWNING;
        return true;
    }

    /** Publish only if the reader starts. Its finish cannot race publication. */
    synchronized boolean publish(Request<P> r, P running, Runnable startReader) {
        if (!active(r) || r.phase != Phase.SPAWNING) return false;
        startReader.run();
        r.running = running;
        r.phase = Phase.RUNNING;
        return true;
    }

    synchronized List<P> running(String instanceId) {
        List<P> result = new ArrayList<>();
        for (Request<P> r : entries.values()) {
            if (r.running == null) continue;
            if (instanceId == null || instanceId.isEmpty() || instanceId.equals(r.instanceId)) result.add(r.running);
        }
        return result;
    }

    synchronized boolean fail(int token) {
        Request<P> r = entries.get(token);
        if (r == null || r.running != null) return false;
        revoke(r);
        finish(r);
        return r.phase != Phase.STOPPING;
    }

    /** A successful launcher may leave both a pending window and a live log pipe. */
    synchronized boolean exited(Request<P> r, boolean success) {
        if (!success) revoke(r);
        return active(r);
    }

    /** Only the startup owner or reader retires an in-flight process. */
    synchronized void finish(Request<P> r) {
        if (!entries.remove(r.token, r)) return;
        r.running = null;
        r.done.complete(null);
    }

    private void revoke(Request<P> r) {
        if (r.revoke == null) return;
        r.revoke.run();
        r.revoke = null;
    }

    boolean cancel(int token) { return stop(token) != null; }

    // A successful launcher can exit before the shortcut dialog has a window.
    // The dialog still holds its original request, never a global tombstone.
    void cancel(Request<P> request) {
        if (cancel(request.token)) return;
        synchronized (this) { revoke(request); }
    }

    private Phase stop(int token) {
        P running;
        Phase previous;
        synchronized (this) {
            Request<P> r = entries.get(token);
            if (r == null || r.phase == Phase.STOPPING) return null;
            previous = r.phase;
            r.phase = Phase.STOPPING;
            revoke(r);
            running = r.running;
            if (previous != Phase.SPAWNING && running == null) finish(r);
        }
        if (running != null) stop.accept(running);
        return previous;
    }

    void stopAll(String instanceId, IntConsumer aborted) {
        List<Request<P>> bound = new ArrayList<>();
        synchronized (this) {
            // A queued command or the starter itself may belong to the next session.
            for (Request<P> r : entries.values()) {
                if (instanceId.equals(r.instanceId) && r.phase != Phase.QUEUED
                        && r.phase != Phase.STARTING_INSTANCE) bound.add(r);
            }
        }
        for (Request<P> r : bound) {
            Phase prior = stop(r.token);
            if (prior == Phase.PREPARING || prior == Phase.SPAWNING) aborted.accept(r.token);
        }
        for (Request<P> r : bound) r.done.join();
    }
}
