package today.honkai.oronix.api;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.CompanionBinderTransport;
import today.honkai.oronix.core.CompanionBinderTransport.Peer;
import today.honkai.oronix.core.CompanionBinderTransport.Registration;
import today.honkai.oronix.core.CompanionLinkLifecycle.Operation;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.PrefsStore;

/** Calls and file descriptor ownership for the verified API companion. */
public final class ApiBridgeClient {
    private static final String LOG_SOURCE = "ApiBridge";

    public enum CompanionState {
        NOT_INSTALLED,
        SIGNATURE_MISMATCH,
        DISABLED_IN_ORONIX,
        COMPANION_DISABLED,
        CONNECTING,
        CONNECTED
    }

    public interface Listener {
        void onApiBridgeUpdated();
    }

    interface CallListener {
        boolean isDone();
        void onEvent(int eventType, String jsonPayload);

        /**
         * Delivers a terminal call result. Implementations take ownership of {@code outPfd}
         * (when non-null) and MUST close it unconditionally.
         */
        void onResult(int resultCode, String jsonPayload, ParcelFileDescriptor outPfd);
    }

    public static final class StatusSnapshot {
        public final CompanionState state;
        public final boolean installed;
        public final boolean signatureValid;
        public final boolean packageDisabled;
        public final boolean enabledInOronix;
        public final boolean bound;
        public final int protocolVersion;
        public final int statusFlags;
        public final int domainPolicyPacked;
        public final int activeCalls;

        StatusSnapshot(
                CompanionState state,
                boolean installed,
                boolean signatureValid,
                boolean packageDisabled,
                boolean enabledInOronix,
                boolean bound,
                int protocolVersion,
                int statusFlags,
                int domainPolicyPacked,
                int activeCalls) {
            this.state = state;
            this.installed = installed;
            this.signatureValid = signatureValid;
            this.packageDisabled = packageDisabled;
            this.enabledInOronix = enabledInOronix;
            this.bound = bound;
            this.protocolVersion = protocolVersion;
            this.statusFlags = statusFlags;
            this.domainPolicyPacked = domainPolicyPacked;
            this.activeCalls = activeCalls;
        }
    }

    interface InvokeHandle {
        void cancel();
    }

    private static final class ApiSession implements CompanionBinderTransport.Session {
        final ApiBridgeProtocol.ServiceProxy proxy;
        final int token;
        final ConcurrentHashMap<Integer, PendingCall> calls = new ConcurrentHashMap<>();
        volatile ApiBridgeProtocol.StatusReply status;

        ApiSession(ApiBridgeProtocol.ServiceProxy proxy, ApiBridgeProtocol.RegisterReply reply) {
            this.proxy = proxy;
            token = reply.sessionToken;
            status = new ApiBridgeProtocol.StatusReply(
                reply.protocolVersion, reply.statusFlags, reply.domainPolicyPacked);
        }

        @Override public void unregister() throws RemoteException { proxy.unregisterSession(token); }

        // Removal chooses one owner for the result or cancellation, including fast callbacks.
        void finish(int id, int code, String payload, ParcelFileDescriptor fd) {
            PendingCall call = calls.remove(id);
            if (call == null) {
                ApiBridgeProtocol.closeQuietly(fd);
                return;
            }
            boolean live = call.op.session() == this;
            call.op.close();
            if (!live) {
                ApiBridgeProtocol.closeQuietly(fd);
                deliverImmediateError(call.listener, ApiBridgeLogic.ERR_DISABLED, "Companion session lost");
                return;
            }
            try {
                call.listener.onResult(code, payload == null ? "" : payload, fd);
            } catch (Throwable ignored) {
                ApiBridgeProtocol.closeQuietly(fd);
            }
        }

        void fail(int id, int code, String message) {
            finish(id, code, ApiBridgeLogic.buildErrorJson(code, message), null);
        }

        void cancel(int id) {
            PendingCall call = calls.remove(id);
            if (call == null) return;
            call.op.close();
            try { proxy.cancel(token, id); } catch (RemoteException | RuntimeException ignored) {}
        }
    }

    private static final class PendingCall {
        final Operation<ApiSession> op;
        final Context app;
        final ApiHostPolicy hostPolicy;
        final CallListener listener;

        PendingCall(Operation<ApiSession> op, Context app, ApiHostPolicy policy, CallListener listener) {
            this.op = op;
            this.app = app;
            this.hostPolicy = ApiHostPolicy.orFailClosed(policy);
            this.listener = listener;
        }
    }

    private static final ApiBridgeClient INSTANCE = new ApiBridgeClient();

    public static ApiBridgeClient getInstance() {
        return INSTANCE;
    }

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicInteger activeConsumers = new AtomicInteger();
    private final AtomicInteger callIdSeq = new AtomicInteger();
    private final CompanionBinderTransport<ApiSession> transport = new CompanionBinderTransport<>(
        LOG_SOURCE, ApiBridgeLogic.COMPANION_PACKAGE, ApiBridgeLogic.IPC_SERVICE_CLASS, new Protocol());

    private ApiBridgeClient() {}

    private final class Protocol implements CompanionBinderTransport.Protocol<ApiSession> {
        @Override public boolean enabled(Context app) { return PrefsStore.isApiBridgeEnabled(app); }
        @Override public boolean hasDemand() { return activeConsumers.get() > 0 || !listeners.isEmpty(); }

        @Override public Registration<ApiSession> prepare(Peer<ApiSession> peer) {
            return service -> {
                ApiBridgeProtocol.ServiceProxy proxy = new ApiBridgeProtocol.ServiceProxy(service);
                ApiBridgeProtocol.RegisterReply reply = proxy.registerSession(
                    ApiBridgeLogic.PROTOCOL_VERSION, new Callback(peer));
                if (reply == null || reply.protocolVersion != ApiBridgeLogic.PROTOCOL_VERSION
                        || reply.sessionToken <= 0) return null;
                return new ApiSession(proxy, reply);
            };
        }

        @Override public void connected(ApiSession session) { refresh(session); }

        @Override public void retired(ApiSession old) {
            for (int id : old.calls.keySet()) {
                old.fail(id, ApiBridgeLogic.ERR_DISABLED, "Companion session lost");
            }
        }

        @Override public void changed() { notifyListeners(); }
    }

    private final class Callback extends ApiBridgeProtocol.CallbackStub {
        private final Peer<ApiSession> peer;

        Callback(Peer<ApiSession> peer) { this.peer = peer; }

        @Override protected boolean isCallerAuthorized(int uid) { return peer.authorize(uid); }

        @Override protected void onStateChanged(int token, int flags, int policy) {
            ApiSession s = peer.active();
            if (s == null || s.token != token) return;
            ApiBridgeProtocol.StatusReply old = s.status;
            s.status = new ApiBridgeProtocol.StatusReply(ApiBridgeLogic.PROTOCOL_VERSION, flags, policy);
            if (old.statusFlags != flags || old.domainPolicyPacked != policy) notifyListeners();
        }

        @Override protected void onEvent(int token, int id, int eventType, String payload) {
            ApiSession s = peer.active();
            if (s == null || s.token != token) return;
            PendingCall call = s.calls.get(id);
            if (call == null || call.listener.isDone()) return;
            if (eventType == ApiBridgeLogic.EVENT_ACTION_REQUIRED) {
                maybeLaunchActionActivity(payload, call);
            }
            call.listener.onEvent(eventType, payload == null ? "{}" : payload);
        }

        @Override protected void onResult(int token, int id, int code, String payload, ParcelFileDescriptor fd) {
            ApiSession s = peer.active();
            if (s == null || s.token != token) ApiBridgeProtocol.closeQuietly(fd);
            else s.finish(id, code, payload, fd);
        }
    }

    void acquireConsumer(Context ctx) {
        activeConsumers.incrementAndGet();
        transport.onMain(() -> transport.reconcile(ctx));
    }

    void releaseConsumer() {
        activeConsumers.decrementAndGet();
        transport.onMain(() -> transport.reconcile(null));
    }

    public void addListener(Context ctx, Listener listener) {
        if (listener == null) return;
        listeners.addIfAbsent(listener);
        transport.onMain(() -> transport.reconcile(ctx));
    }

    public void removeListener(Listener listener) {
        if (listeners.remove(listener)) transport.onMain(() -> transport.reconcile(null));
    }

    public void refreshStatus(Context ctx) {
        transport.onMain(() -> {
            transport.reconcile(ctx);
            ApiSession s = transport.active();
            if (s != null) refresh(s);
            else notifyListeners();
        });
    }

    private void refresh(ApiSession s) {
        transport.update(s, () -> {
            s.status = s.proxy.getStatus();
            if (transport.active() == s) notifyListeners();
        });
    }

    /**
     * Pure read-only status snapshot: inspects local preference, companion package signature,
     * and cached session state without ever waking or binding the companion service.
     */
    public StatusSnapshot getStatusSnapshot(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : null;
        boolean enabledInOronix = c != null && PrefsStore.isApiBridgeEnabled(c);
        if (c == null) {
            return new StatusSnapshot(
                CompanionState.NOT_INSTALLED, false, false, false, false, false, 0, 0, 0, 0);
        }
        CompanionPackageVerifier.VerifiedPackage vp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                c, ApiBridgeLogic.COMPANION_PACKAGE, 0, false);
        boolean installed = vp.status != CompanionPackageVerifier.Status.NOT_INSTALLED
            && vp.status != CompanionPackageVerifier.Status.INVALID_ARGS;
        boolean sigValid = vp.isOk();
        boolean packageDisabled = installed && vp.applicationInfo != null
            && !CompanionPackageVerifier.isPackageEnabled(
                c.getPackageManager(), ApiBridgeLogic.COMPANION_PACKAGE, vp.applicationInfo);

        ApiSession s = transport.active();
        boolean bound = s != null && enabledInOronix && sigValid && !packageDisabled;
        ApiBridgeProtocol.StatusReply reply = bound ? s.status : null;
        int proto = bound ? reply.protocolVersion : 0;
        int sf = bound ? reply.statusFlags : 0;
        int pol = bound ? reply.domainPolicyPacked : 0;
        int activeCalls = bound ? ApiBridgeLogic.unpackActiveCalls(sf) : 0;

        CompanionState state;
        if (!installed) {
            state = CompanionState.NOT_INSTALLED;
        } else if (!sigValid) {
            state = CompanionState.SIGNATURE_MISMATCH;
        } else if (!enabledInOronix) {
            state = CompanionState.DISABLED_IN_ORONIX;
        } else if (packageDisabled) {
            state = CompanionState.COMPANION_DISABLED;
        } else if (bound) {
            if ((sf & ApiBridgeLogic.STATUS_GLOBAL_ENABLED) == 0) {
                state = CompanionState.COMPANION_DISABLED;
            } else if ((sf & ApiBridgeLogic.STATUS_SERVICE_READY) != 0) {
                state = CompanionState.CONNECTED;
            } else {
                state = CompanionState.CONNECTING;
            }
        } else {
            state = CompanionState.CONNECTING;
        }

        return new StatusSnapshot(
            state, installed, sigValid, packageDisabled, enabledInOronix, bound,
            proto, sf, pol, activeCalls);
    }

    /**
     * Blocking helper for off-UI callers (such as {@link ApiServer} handling {@code system.status})
     * that binds when enabled and queries fresh {@code TX_GET_STATUS} before returning a snapshot.
     */
    StatusSnapshot refreshStatusBlocking(Context ctx, long bindTimeoutMs) {
        if (PrefsStore.isApiBridgeEnabled(ctx) && verifyCompanionEnabled(ctx).isOk()) {
            try (Operation<ApiSession> op = transport.acquire(ctx, bindTimeoutMs)) {
                ApiSession s = op == null ? null : op.session();
                if (s != null) {
                    try {
                        s.status = s.proxy.getStatus();
                    } catch (RemoteException | RuntimeException e) {
                        transport.failed(s);
                    }
                }
            }
        }
        return getStatusSnapshot(ctx);
    }

    /**
     * Asynchronously invokes a companion API method.
     *
     * <p>Ownership &amp; concurrency guarantees:
     * <ul>
     *   <li>{@code inPfd} (when non-null) is unconditionally closed in {@code finally} on every
     *       path once Binder duplicates it into the transaction buffer.</li>
     *   <li>{@code listener} is registered BEFORE issuing {@code TX_INVOKE} so immediate callbacks
     *       never race, and receives at-most-once terminal {@link CallListener#onResult}.</li>
     *   <li>Must NOT be called on the main thread when binding may be needed.</li>
     * </ul>
     */
    InvokeHandle invokeAsync(
            Context ctx,
            int invokeFlags,
            String method,
            String paramsJson,
            ParcelFileDescriptor inPfd,
            long bindWaitMs,
            ApiHostPolicy hostPolicy,
            CallListener listener) {
        try {
            if (listener == null) {
                return null;
            }
            if (!ApiBridgeLogic.isValidMethodName(method)) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid method name");
                return null;
            }
            Context c = ctx.getApplicationContext();
            if (c == null || !PrefsStore.isApiBridgeEnabled(c)) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, "API Bridge disabled in Oronix");
                return null;
            }
            CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(c);
            if (vp.status == CompanionPackageVerifier.Status.SIGNATURE_MISMATCH
                    || vp.status == CompanionPackageVerifier.Status.UID_INVALID) {
                deliverImmediateError(listener, ApiBridgeLogic.ERR_SECURITY, "Companion signature verification failed");
                return null;
            }
            if (!vp.isOk()) {
                String msg = (vp.status == CompanionPackageVerifier.Status.NOT_INSTALLED)
                    ? "Oronix API companion not installed"
                    : "Oronix API companion disabled";
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, msg);
                return null;
            }

            Operation<ApiSession> op = transport.acquire(c, bindWaitMs);
            ApiSession s = op == null ? null : op.session();
            if (s == null || listener.isDone()) {
                if (op != null) op.close();
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, "Companion service unavailable");
                return null;
            }

            int id = allocateCallId();
            PendingCall call = new PendingCall(op, c, hostPolicy, listener);
            if (!op.attach(() -> s.calls.put(id, call))) {
                op.close();
                deliverImmediateError(listener, ApiBridgeLogic.ERR_DISABLED, "Companion session disconnected");
                return null;
            }
            try {
                int code = s.proxy.invoke(s.token, id, invokeFlags, method,
                    paramsJson != null ? paramsJson : "{}", inPfd);
                if (code != ApiBridgeLogic.INVOKE_ACCEPTED) {
                    s.fail(id, code, ApiBridgeLogic.resultCodeName(code));
                    return null;
                }
                return () -> s.cancel(id);
            } catch (RemoteException | RuntimeException e) {
                s.fail(id, ApiBridgeLogic.ERR_DISABLED, "Companion IPC failed");
                transport.failed(s);
                return null;
            }
        } finally {
            ApiBridgeProtocol.closeQuietly(inPfd);
        }
    }

    private void maybeLaunchActionActivity(String eventJson, PendingCall call) {
        String actionToken = ApiServerLogic.extractActionToken(eventJson);
        if (actionToken == null) {
            return;
        }
        if (!call.hostPolicy.isHostForeground()) {
            return;
        }
        Context ctx = call.app;
        if (!PrefsStore.isApiBridgeEnabled(ctx) || !verifyCompanionEnabled(ctx).isOk()
                || call.op.session() == null || call.listener.isDone()) {
            return;
        }
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(
                ApiBridgeLogic.COMPANION_PACKAGE,
                ApiBridgeLogic.ACTION_ACTIVITY_CLASS));
            intent.putExtra(ApiBridgeLogic.EXTRA_ACTION_TOKEN, actionToken);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Throwable t) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to launch companion action UI: " + t.getClass().getSimpleName());
        }
    }

    private int allocateCallId() {
        int id = callIdSeq.incrementAndGet();
        if (id == 0) {
            id = callIdSeq.incrementAndGet();
        }
        return id;
    }

    private static void deliverImmediateError(CallListener listener, int code, String message) {
        try {
            listener.onResult(code, ApiBridgeLogic.buildErrorJson(code, message), null);
        } catch (Throwable ignored) {}
    }

    private static CompanionPackageVerifier.VerifiedPackage verifyCompanionEnabled(Context ctx) {
        return CompanionPackageVerifier.verifySameSignaturePackage(
            ctx, ApiBridgeLogic.COMPANION_PACKAGE, 0, true);
    }

    private void notifyListeners() {
        for (Listener l : listeners) {
            try {
                l.onApiBridgeUpdated();
            } catch (Throwable ignored) {}
        }
    }
}
