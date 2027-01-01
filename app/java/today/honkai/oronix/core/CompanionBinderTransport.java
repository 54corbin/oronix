package today.honkai.oronix.core;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import today.honkai.oronix.core.CompanionLinkLifecycle.Binding;
import today.honkai.oronix.core.CompanionLinkLifecycle.Operation;
import today.honkai.oronix.core.CompanionLinkLifecycle.Slot;

/** One independent main queue owner and serial IPC queue per companion. */
public final class CompanionBinderTransport<S extends CompanionBinderTransport.Session> {
    public interface Session {
        /** Load required state on the IPC queue after taking ownership, before publication. */
        default void initialize() throws RemoteException {}
        void unregister() throws RemoteException;
    }

    public interface Peer<S> {
        boolean authorize(int callingUid);
        S active();
    }

    public interface Registration<S> {
        S register(IBinder service) throws RemoteException;
    }

    public interface SessionUpdate {
        void run() throws RemoteException;
    }

    /** Capture host inputs on main in prepare. Run the returned registration off main. */
    public interface Protocol<S> {
        boolean enabled(Context app);
        boolean hasDemand();
        Registration<S> prepare(Peer<S> peer);
        void connected(S session);
        void retired(S old);
        void changed();
    }

    private final String logSource;
    private final ComponentName component;
    private final Protocol<S> protocol;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor ipc;
    private final CompanionLinkLifecycle<S> link = new CompanionLinkLifecycle<>(new Driver());
    private volatile Context app;
    private Connection connection;
    private Endpoint endpoint;

    public CompanionBinderTransport(String logSource, String pkg, String service, Protocol<S> protocol) {
        this.logSource = logSource;
        this.component = new ComponentName(pkg, service);
        this.protocol = protocol;
        ipc = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Oronix-" + logSource + "-IPC");
            t.setDaemon(true);
            return t;
        });
    }

    public void onMain(Runnable task) {
        if (Looper.myLooper() == main.getLooper()) task.run();
        else main.post(task);
    }

    public S active() { return link.active(); }

    /** Serialize session updates with registration and retirement on the IPC queue. */
    public void update(S session, SessionUpdate update) {
        ipc.execute(() -> {
            if (active() != session) return;
            try {
                update.run();
                main.post(() -> link.synced(session));
            } catch (RemoteException | RuntimeException e) {
                failed(session);
            }
        });
    }

    public void reconcile(Context ctx) {
        if (ctx != null) app = ctx.getApplicationContext();
        link.reconcile();
    }

    public S refresh(Context ctx, Runnable offline) {
        if (ctx != null) app = ctx.getApplicationContext();
        return link.refresh(offline);
    }

    public Operation<S> acquire(Context ctx, long timeoutMs) {
        if (Looper.myLooper() == main.getLooper()) return null;
        app = ctx.getApplicationContext();
        return link.acquire(timeoutMs);
    }

    public void failed(S session) {
        main.post(() -> {
            if (session == active() && connection != null) connection.lost("session IPC failed");
        });
    }

    private void event(String message) {
        AppLogStore.append("", AppLogStore.CAT_EVENT, logSource, message);
    }

    private int verifiedUid() {
        try {
            CompanionPackageVerifier.VerifiedPackage pkg =
                CompanionPackageVerifier.verifySameSignaturePackage(app, component.getPackageName());
            return pkg.isOk() ? pkg.uid : -1;
        } catch (RuntimeException unavailable) {
            // A failed package query must also settle the pending binding on main.
            return -1;
        }
    }

    private final class Driver implements CompanionLinkLifecycle.Driver<S> {
        @Override public boolean permitted() {
            return app != null && protocol.enabled(app);
        }
        @Override public boolean hasDemand() { return protocol.hasDemand(); }
        @Override public void post(Runnable task) { main.post(task); }
        @Override public void delay(Runnable task, long ms) { main.postDelayed(task, ms); }
        @Override public void cancel(Runnable task) { main.removeCallbacks(task); }

        @Override public void bind(Binding binding) {
            ipc.execute(() -> {
                int uid = verifiedUid();
                main.post(() -> bindVerified(binding, uid));
            });
        }

        private void bindVerified(Binding binding, int uid) {
            if (!link.mayBind(binding)) return;
            if (uid < 0) {
                event("Companion package verification failed before binding");
                link.rejected(binding);
                return;
            }
            connection = new Connection(binding, uid);
            try {
                if (app.bindService(new Intent().setComponent(component), connection, Context.BIND_AUTO_CREATE)) return;
                event("bindService returned false");
            } catch (RuntimeException e) {
                event("bindService failed: " + e.getClass().getSimpleName());
            }
            link.rejected(binding);
        }

        @Override public void unbind() {
            Connection old = connection;
            connection = null;
            // Even false and SecurityException leave a release obligation.
            if (old != null) {
                try { app.unbindService(old); } catch (RuntimeException ignored) {}
            }
            protocol.changed();
        }

        @Override public void connected(S session) {
            protocol.connected(session);
            protocol.changed();
        }

        @Override public void retired(S old) {
            Endpoint previous = endpoint;
            endpoint = null;
            if (previous != null) previous.retire();
            if (old != null) protocol.retired(old);
        }
    }

    private final class Connection implements ServiceConnection {
        final Binding binding;
        final int uid;

        Connection(Binding binding, int uid) {
            this.binding = binding;
            this.uid = uid;
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            Slot<S> slot = link.connected(binding);
            if (slot == null) return;
            if (service == null) {
                onNullBinding(name);
                return;
            }
            if (!protocol.enabled(app)) {
                link.rejected(binding);
                return;
            }
            Endpoint next = new Endpoint(this, slot, service);
            endpoint = next;
            try {
                service.linkToDeath(next, 0);
                Registration<S> registration = protocol.prepare(next);
                ipc.execute(() -> next.register(registration));
            } catch (RemoteException | RuntimeException dead) {
                lost("connection setup failed: " + dead.getClass().getSimpleName());
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            if (connection != this || endpoint == null) return;
            event("Companion session lost (service disconnected)");
            link.disconnected(binding);
            protocol.changed();
        }

        void lost(String reason) {
            if (connection != this) return;
            event("Companion session lost (" + reason + ")");
            link.lost(binding);
        }

        @Override public void onBindingDied(ComponentName name) { lost("binding died"); }
        @Override public void onNullBinding(ComponentName name) {
            if (connection != this) return;
            event("Companion returned a null binding");
            link.rejected(binding);
        }
    }

    private final class Endpoint implements Peer<S>, IBinder.DeathRecipient {
        final Connection owner;
        final Slot<S> slot;
        final IBinder service;
        private volatile int verifiedCallbackUid = -1;
        private S registered; // IPC queue only, including late registrations.

        Endpoint(Connection owner, Slot<S> slot, IBinder service) {
            this.owner = owner;
            this.slot = slot;
            this.service = service;
        }

        @Override public boolean authorize(int callingUid) {
            if (callingUid != owner.uid || !link.owns(slot)) return false;
            if (verifiedCallbackUid == callingUid) return true;
            if (!CompanionPackageVerifier.verifyPeerUid(app, callingUid, component.getPackageName())) return false;
            verifiedCallbackUid = callingUid;
            return link.owns(slot);
        }

        @Override public S active() {
            synchronized (link) { return link.owns(slot) ? link.active() : null; }
        }

        @Override public void binderDied() { lost("binder died"); }

        private void lost(String reason) {
            main.post(() -> {
                if (link.owns(slot)) owner.lost(reason);
            });
        }

        private void reject(String reason) {
            main.post(() -> {
                if (!link.owns(slot)) return;
                event(reason);
                link.rejected(owner.binding);
            });
        }

        void register(Registration<S> registration) {
            if (!link.owns(slot)) return;
            try {
                if (verifiedUid() != owner.uid) {
                    reject("Companion package verification failed before registration");
                    return;
                }
                if (!link.owns(slot)) return;
                registered = registration.register(service);
                if (registered == null) {
                    reject("Companion rejected session registration");
                    return;
                }
                // Retirement already owns the token if initialization fails or is interrupted.
                if (!link.owns(slot)) return;
                registered.initialize();
            } catch (SecurityException rejected) {
                reject(registered == null ? "Companion rejected session registration (SecurityException)"
                    : "Companion rejected session initialization (SecurityException)");
                return;
            } catch (RemoteException | RuntimeException failure) {
                String action = registered == null ? "registerSession" : "session initialization";
                lost(action + " failed: " + failure.getClass().getSimpleName());
                return;
            }
            S result = registered;
            main.post(() -> link.publish(slot, result));
        }

        void retire() {
            try { service.unlinkToDeath(this, 0); } catch (RuntimeException ignored) {}
            // Queue at retirement, before any successor can register. This also captures
            // a registration still in flight without waiting for its main-thread reply.
            ipc.execute(() -> {
                if (registered == null) return;
                try { registered.unregister(); } catch (RemoteException | RuntimeException ignored) {}
            });
        }
    }
}
