package today.honkai.oronix.usb;

import android.content.Context;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import today.honkai.oronix.core.CompanionBinderTransport;
import today.honkai.oronix.core.CompanionBinderTransport.Peer;
import today.honkai.oronix.core.CompanionBinderTransport.Registration;
import today.honkai.oronix.core.CompanionLinkLifecycle.Operation;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.PrefsStore;

/** USB policy, device snapshots and permission requests for the verified companion. */
public final class UsbBridgeClient {
    private static final long DEFAULT_BIND_WAIT_MS = 2_500L;

    public enum CompanionState {
        NOT_INSTALLED,
        SIGNATURE_MISMATCH,
        DISABLED_IN_ORONIX,
        COMPANION_POLICY_OFF,
        CONNECTING,
        CONNECTED
    }

    public interface Listener {
        void onUsbBridgeUpdated(int reasonCode);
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
        public final int policy;
        public final List<UsbBridgeLogic.UsbDeviceInfo> devices;

        StatusSnapshot(
                CompanionState state,
                boolean installed,
                boolean signatureValid,
                boolean packageDisabled,
                boolean enabledInOronix,
                boolean bound,
                int protocolVersion,
                int statusFlags,
                int policy,
                List<UsbBridgeLogic.UsbDeviceInfo> devices) {
            this.state = state;
            this.installed = installed;
            this.signatureValid = signatureValid;
            this.packageDisabled = packageDisabled;
            this.enabledInOronix = enabledInOronix;
            this.bound = bound;
            this.protocolVersion = protocolVersion;
            this.statusFlags = statusFlags;
            this.policy = policy;
            this.devices = (devices == null || devices.isEmpty())
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(devices));
        }
    }

    private static final class UsbSession implements CompanionBinderTransport.Session {
        final UsbBridgeProtocol.ServiceProxy proxy;
        final int token;
        final Map<UsbBridgeLogic.BusDev, List<CompletableFuture<Integer>>> permissions = new HashMap<>();
        private long issued, applied;
        private UsbBridgeProtocol.ListDevicesReply snapshot;

        UsbSession(UsbBridgeProtocol.ServiceProxy proxy, UsbBridgeProtocol.RegisterReply reply) {
            this.proxy = proxy;
            token = reply.sessionToken;
            snapshot = new UsbBridgeProtocol.ListDevicesReply(reply.statusFlags, null);
        }

        @Override public void unregister() throws RemoteException { proxy.unregisterSession(token); }

        synchronized UsbBridgeProtocol.ListDevicesReply snapshot() { return snapshot; }

        synchronized boolean updateFlags(int flags) {
            boolean changed = snapshot.statusFlags != flags;
            boolean off = UsbBridgeLogic.statusPolicy(flags) == UsbBridgeLogic.POLICY_OFF;
            if (off) applied = ++issued;
            snapshot = new UsbBridgeProtocol.ListDevicesReply(flags, off ? null : snapshot.devices);
            return changed;
        }

        UsbBridgeProtocol.ListDevicesReply refresh() throws RemoteException {
            long seq;
            synchronized (this) { seq = ++issued; }
            UsbBridgeProtocol.ListDevicesReply reply = proxy.listDevices(token);
            synchronized (this) {
                if (reply != null && seq >= applied) {
                    applied = seq;
                    snapshot = reply;
                }
            }
            return reply;
        }

        synchronized void add(UsbBridgeLogic.BusDev key, CompletableFuture<Integer> waiter) {
            permissions.computeIfAbsent(key, k -> new ArrayList<>()).add(waiter);
        }

        synchronized void remove(UsbBridgeLogic.BusDev key, CompletableFuture<Integer> waiter) {
            List<CompletableFuture<Integer>> group = permissions.get(key);
            if (group != null && group.remove(waiter) && group.isEmpty()) permissions.remove(key);
        }

        synchronized void complete(UsbBridgeLogic.BusDev key, int result) {
            List<CompletableFuture<Integer>> group = permissions.remove(key);
            if (group != null) for (CompletableFuture<Integer> waiter : group) waiter.complete(result);
        }

        synchronized void cancelPermissions() {
            for (List<CompletableFuture<Integer>> group : permissions.values()) {
                for (CompletableFuture<Integer> waiter : group) {
                    waiter.complete(UsbBridgeLogic.PERM_DENIED_OR_DISABLED);
                }
            }
            permissions.clear();
        }
    }

    private static final UsbBridgeClient INSTANCE = new UsbBridgeClient();

    public static UsbBridgeClient getInstance() {
        return INSTANCE;
    }
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final CompanionBinderTransport<UsbSession> transport = new CompanionBinderTransport<>(
        "UsbBridge", UsbBridgeLogic.COMPANION_PACKAGE, UsbBridgeLogic.IPC_SERVICE_CLASS, new Protocol());

    private UsbBridgeClient() {}

    private final class Protocol implements CompanionBinderTransport.Protocol<UsbSession> {
        @Override public boolean enabled(Context app) { return PrefsStore.isUsbBridgeEnabled(app); }
        @Override public boolean hasDemand() { return !listeners.isEmpty(); }

        @Override public Registration<UsbSession> prepare(Peer<UsbSession> peer) {
            return service -> {
                UsbBridgeProtocol.ServiceProxy proxy = new UsbBridgeProtocol.ServiceProxy(service);
                UsbBridgeProtocol.RegisterReply reply = proxy.registerSession(new Callback(peer));
                if (reply == null || reply.protocolVersion != UsbBridgeLogic.PROTOCOL_VERSION
                        || reply.sessionToken <= 0) return null;
                return new UsbSession(proxy, reply);
            };
        }

        @Override public void connected(UsbSession session) {
            // Refresh after publication so a device change during registration cannot be lost.
            refresh(session, UsbBridgeLogic.REASON_REFRESH);
        }
        @Override public void retired(UsbSession old) { old.cancelPermissions(); }
        @Override public void changed() {
            notifyListeners(transport.active() == null
                ? UsbBridgeLogic.REASON_DETACHED : UsbBridgeLogic.REASON_REFRESH);
        }
    }

    private final class Callback extends UsbBridgeProtocol.CallbackStub {
        private final Peer<UsbSession> peer;

        Callback(Peer<UsbSession> peer) { this.peer = peer; }

        @Override protected boolean isCallerAuthorized(int uid) { return peer.authorize(uid); }

        @Override protected void onStateChanged(int token, int flags) {
            UsbSession s = peer.active();
            if (s == null || token != s.token) return;
            boolean changed = s.updateFlags(flags);
            if (UsbBridgeLogic.statusPolicy(flags) == UsbBridgeLogic.POLICY_OFF) {
                s.cancelPermissions();
                notifyListeners(UsbBridgeLogic.REASON_POLICY);
            } else if (changed) {
                refresh(s, UsbBridgeLogic.REASON_POLICY);
            }
        }

        @Override protected void onDevicesChanged(int token, int flags, int reason) {
            UsbSession s = peer.active();
            if (s == null || token != s.token) return;
            s.updateFlags(flags);
            refresh(s, reason);
        }

        @Override protected void onPermissionResult(int token, int bus, int dev, boolean granted) {
            UsbSession s = peer.active();
            if (s == null || token != s.token) return;
            s.complete(new UsbBridgeLogic.BusDev(bus, dev),
                granted ? UsbBridgeLogic.PERM_GRANTED : UsbBridgeLogic.PERM_DENIED_OR_DISABLED);
            refresh(s, UsbBridgeLogic.REASON_PERMISSION);
        }
    }

    public void addListener(Context ctx, Listener listener) {
        if (listener == null) return;
        listeners.addIfAbsent(listener);
        transport.onMain(() -> transport.reconcile(ctx));
    }

    public void removeListener(Listener listener) {
        if (listeners.remove(listener)) transport.onMain(() -> transport.reconcile(null));
    }

    public void refreshDevices(Context ctx) {
        transport.onMain(() -> {
            transport.reconcile(ctx);
            UsbSession s = transport.active();
            if (s != null) refresh(s, UsbBridgeLogic.REASON_REFRESH);
            else notifyListeners(UsbBridgeLogic.REASON_REFRESH);
        });
    }

    private void refresh(UsbSession s, int reason) {
        transport.update(s, () -> {
            if (s.refresh() != null && transport.active() == s) notifyListeners(reason);
        });
    }

    /**
     * Pure read-only status snapshot: inspects local preference, companion package signature,
     * and cached session state without ever waking or binding the companion service.
     */
    public StatusSnapshot getStatusSnapshot(Context ctx) {
        Context c = ctx != null ? ctx.getApplicationContext() : null;
        boolean enabledInOronix = c != null && PrefsStore.isUsbBridgeEnabled(c);
        if (c == null) {
            return new StatusSnapshot(
                CompanionState.NOT_INSTALLED, false, false, false, false, false,
                0, 0, -1, Collections.emptyList());
        }
        CompanionPackageVerifier.VerifiedPackage vp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                c, UsbBridgeLogic.COMPANION_PACKAGE, 0, false);
        boolean installed = vp.status != CompanionPackageVerifier.Status.NOT_INSTALLED
            && vp.status != CompanionPackageVerifier.Status.INVALID_ARGS;
        boolean sigValid = vp.isOk();
        boolean packageDisabled = installed && vp.applicationInfo != null
            && !CompanionPackageVerifier.isPackageEnabled(
                c.getPackageManager(), UsbBridgeLogic.COMPANION_PACKAGE, vp.applicationInfo);

        UsbSession s = transport.active();
        boolean bound = s != null && enabledInOronix && sigValid && !packageDisabled;
        UsbBridgeProtocol.ListDevicesReply snapshot = bound ? s.snapshot() : null;
        int proto = bound ? UsbBridgeLogic.PROTOCOL_VERSION : 0;
        int sf = bound ? snapshot.statusFlags : 0;
        List<UsbBridgeLogic.UsbDeviceInfo> devs = bound ? snapshot.devices : Collections.emptyList();
        int policy = bound ? UsbBridgeLogic.statusPolicy(sf) : -1;

        CompanionState state;
        if (!installed) {
            state = CompanionState.NOT_INSTALLED;
        } else if (!sigValid) {
            state = CompanionState.SIGNATURE_MISMATCH;
        } else if (!enabledInOronix) {
            state = CompanionState.DISABLED_IN_ORONIX;
        } else if (packageDisabled) {
            state = CompanionState.COMPANION_POLICY_OFF;
        } else if (bound) {
            if (policy == UsbBridgeLogic.POLICY_OFF) {
                state = CompanionState.COMPANION_POLICY_OFF;
            } else if (UsbBridgeLogic.isServiceReady(sf)) {
                state = CompanionState.CONNECTED;
            } else {
                state = CompanionState.CONNECTING;
            }
        } else {
            state = CompanionState.CONNECTING;
        }

        return new StatusSnapshot(
            state, installed, sigValid, packageDisabled, enabledInOronix, bound,
            proto, sf, policy, devs);
    }

    /**
     * Blocking Binder RPC to list attached USB devices. Must NEVER be called on the main thread.
     * Returns {@code null} when disabled, unverified, or companion is unreachable.
     */
    public UsbBridgeProtocol.ListDevicesReply listDevicesBlocking(Context ctx) {
        return listDevicesBlocking(ctx, DEFAULT_BIND_WAIT_MS);
    }

    public UsbBridgeProtocol.ListDevicesReply listDevicesBlocking(Context ctx, long bindTimeoutMs) {
        if (!PrefsStore.isUsbBridgeEnabled(ctx) || !verifyCompanionEnabled(ctx).isOk()) return null;
        try (Operation<UsbSession> op = transport.acquire(ctx, bindTimeoutMs)) {
            UsbSession s = op == null ? null : op.session();
            if (s == null) return null;
            try {
                UsbBridgeProtocol.ListDevicesReply reply = s.refresh();
                return op.session() == s ? reply : null;
            } catch (RemoteException | RuntimeException e) {
                transport.failed(s);
                return null;
            }
        }
    }

    /**
     * Blocking Binder RPC to open a USB device FD. Caller MUST close the returned
     * {@link UsbBridgeProtocol.OpenDeviceReply} in a {@code finally} block.
     */
    public UsbBridgeProtocol.OpenDeviceReply openDeviceBlocking(
            Context ctx, int bus, int dev, int openFlags) {
        if (!UsbBridgeLogic.isValidBusDev(bus, dev)) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_INVALID_ARGS, null);
        }
        if (!PrefsStore.isUsbBridgeEnabled(ctx)) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_DISABLED, null);
        }
        CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(ctx);
        if (vp.status == CompanionPackageVerifier.Status.SIGNATURE_MISMATCH
                || vp.status == CompanionPackageVerifier.Status.UID_INVALID) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_SECURITY, null);
        }
        if (!vp.isOk()) {
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_DISABLED, null);
        }
        try (Operation<UsbSession> op = transport.acquire(ctx, DEFAULT_BIND_WAIT_MS)) {
            UsbSession s = op == null ? null : op.session();
            if (s == null) return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_DISABLED, null);
            try {
                UsbBridgeProtocol.OpenDeviceReply reply = s.proxy.openDevice(s.token, bus, dev, openFlags);
                if (reply != null) {
                    if (op.session() == s) return reply;
                    reply.close();
                }
            } catch (RemoteException | RuntimeException e) {
                transport.failed(s);
            }
            return new UsbBridgeProtocol.OpenDeviceReply(UsbBridgeLogic.OPEN_ERR_OPEN_FAILED, null);
        }
    }

    /** Keep demand through the prompt. Register before issuing the RPC so a fast callback wins. */
    public int requestPermissionAndWait(Context ctx, int bus, int dev, long timeoutMs) {
        if (!UsbBridgeLogic.isValidBusDev(bus, dev)) {
            return UsbBridgeLogic.PERM_NO_DEVICE;
        }
        if (!PrefsStore.isUsbBridgeEnabled(ctx)) {
            return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
        }
        CompanionPackageVerifier.VerifiedPackage vp = verifyCompanionEnabled(ctx);
        if (vp.status == CompanionPackageVerifier.Status.SIGNATURE_MISMATCH
                || vp.status == CompanionPackageVerifier.Status.UID_INVALID) {
            return UsbBridgeLogic.PERM_SECURITY_ERROR;
        }
        if (!vp.isOk()) {
            return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
        }
        try (Operation<UsbSession> op = transport.acquire(ctx, DEFAULT_BIND_WAIT_MS)) {
            UsbSession s = op == null ? null : op.session();
            if (s == null) return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            UsbBridgeLogic.BusDev key = new UsbBridgeLogic.BusDev(bus, dev);
            CompletableFuture<Integer> waiter = new CompletableFuture<>();
            if (!op.attach(() -> s.add(key, waiter))) return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            try {
                int result = s.proxy.requestPermission(s.token, bus, dev);
                // Callbacks identify a device, not an individual RPC. Only a prompt needs one.
                if (result == UsbBridgeLogic.PERM_PROMPT_SHOWN) {
                    result = waiter.get(Math.max(500L, Math.min(timeoutMs, 120_000L)), TimeUnit.MILLISECONDS);
                } else if (result == UsbBridgeLogic.PERM_GRANTED) {
                    refresh(s, UsbBridgeLogic.REASON_PERMISSION);
                }
                return op.session() == s ? result : UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            } catch (RemoteException | RuntimeException e) {
                transport.failed(s);
                return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            } catch (TimeoutException e) {
                return op.session() == s ? UsbBridgeLogic.PERM_PROMPT_SHOWN : UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            } catch (ExecutionException e) {
                return UsbBridgeLogic.PERM_DENIED_OR_DISABLED;
            } finally {
                s.remove(key, waiter);
            }
        }
    }

    private static CompanionPackageVerifier.VerifiedPackage verifyCompanionEnabled(Context ctx) {
        return CompanionPackageVerifier.verifySameSignaturePackage(
            ctx, UsbBridgeLogic.COMPANION_PACKAGE, 0, true);
    }

    private void notifyListeners(int reasonCode) {
        for (Listener l : listeners) {
            try {
                l.onUsbBridgeUpdated(reasonCode);
            } catch (Throwable ignored) {}
        }
    }
}
