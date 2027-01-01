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

    public Operation<S> acquire(Context ctx, long timeoutMs) {
        if (Looper.myLooper() == main.getLooper()) return null;
        app = ctx.getApplicationContext();
        return link.acquire(timeoutMs);
    }

    public void failed(S session) {
        main.post(() -> {
            if (session == active() && connection != null) link.lost(connection.binding);
        });
    }

    private int verifiedUid() {
        CompanionPackageVerifier.VerifiedPackage pkg =
            CompanionPackageVerifier.verifySameSignaturePackage(app, component.getPackageName());
        return pkg.isOk() ? pkg.uid : -1;
    }

    private final class Driver implements CompanionLinkLifecycle.Driver<S> {
        @Override public boolean permitted() {
            return app != null && protocol.enabled(app)
                && (connection == null || connection.uid == verifiedUid());
        }
        @Override public boolean hasDemand() { return protocol.hasDemand(); }
        @Override public void post(Runnable task) { main.post(task); }
        @Override public void delay(Runnable task, long ms) { main.postDelayed(task, ms); }
        @Override public void cancel(Runnable task) { main.removeCallbacks(task); }

        @Override public boolean bind(Binding binding) {
            int uid = verifiedUid();
            if (uid < 0) return false;
            connection = new Connection(binding, uid);
            try {
                return app.bindService(new Intent().setComponent(component), connection, Context.BIND_AUTO_CREATE);
            } catch (RuntimeException e) {
                AppLogStore.append("", AppLogStore.CAT_EVENT, logSource,
                    "bindService failed: " + e.getClass().getSimpleName());
                return false;
            }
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
            if (service == null || !protocol.enabled(app)) {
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
                link.lost(binding);
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            if (connection != this) return;
            link.disconnected(binding);
            protocol.changed();
        }

        @Override public void onBindingDied(ComponentName name) { link.lost(binding); }
        @Override public void onNullBinding(ComponentName name) { link.rejected(binding); }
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

        @Override public void binderDied() {
            main.post(() -> {
                if (link.owns(slot)) link.lost(owner.binding);
            });
        }

        void register(Registration<S> registration) {
            if (!link.owns(slot)) return;
            try {
                if (verifiedUid() == owner.uid && link.owns(slot)) {
                    registered = registration.register(service);
                }
            } catch (SecurityException rejected) {
                // A rejected registration is terminal for the current waiters.
            } catch (RemoteException | RuntimeException failure) {
                binderDied();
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
