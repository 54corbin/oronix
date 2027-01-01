package today.honkai.oronix.input;

import android.content.Context;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import java.util.concurrent.CopyOnWriteArrayList;
import today.honkai.oronix.core.CompanionBinderTransport;
import today.honkai.oronix.core.CompanionBinderTransport.Peer;
import today.honkai.oronix.core.CompanionBinderTransport.Registration;
import today.honkai.oronix.core.CompanionPackageVerifier;

/**
 * Main-app client managing bound Binder IPC sessions with the standalone zero-network
 * {@code today.honkai.oronix.keybridge} companion APK.
 *
 * Zero-wake guarantee: {@code bindService()} is NEVER called unless the companion APK is installed,
 * matches Oronix's SHA-256 signing certificate, is enabled in Android Accessibility Settings, and
 * Oronix's KeyBridge scope is not {@code off}.
 */
public final class KeyBridgeClient {
    public enum CompanionState {
        NOT_INSTALLED,
        SIGNATURE_MISMATCH,
        NOT_ENABLED,
        DISABLED_IN_ORONIX,
        CONNECTING,
        CONNECTED
    }

    public static final class StatusSnapshot {
        public final CompanionState state;
        public final boolean installed;
        public final boolean signatureValid;
        public final boolean serviceEnabledInSettings;
        public final boolean bound;
        public final boolean a11yConnected;
        public final boolean a11yConfirmed;
        public final boolean a11yFullscreen;
        public final String scope;
        public final int requestedScope;
        public final int maxAllowedScope;
        public final int effectiveScope;

        StatusSnapshot(
                CompanionState state,
                boolean installed,
                boolean signatureValid,
                boolean serviceEnabledInSettings,
                boolean bound,
                boolean a11yConnected,
                boolean a11yConfirmed,
                boolean a11yFullscreen,
                String scope,
                int requestedScope,
                int maxAllowedScope,
                int effectiveScope) {
            this.state = state;
            this.installed = installed;
            this.signatureValid = signatureValid;
            this.serviceEnabledInSettings = serviceEnabledInSettings;
            this.bound = bound;
            this.a11yConnected = a11yConnected;
            this.a11yConfirmed = a11yConfirmed;
            this.a11yFullscreen = a11yFullscreen;
            this.scope = scope;
            this.requestedScope = requestedScope;
            this.maxAllowedScope = maxAllowedScope;
            this.effectiveScope = effectiveScope;
        }
    }

    private static final KeyBridgeClient INSTANCE = new KeyBridgeClient();

    public static KeyBridgeClient getInstance() {
        return INSTANCE;
    }

    private static final class KeySession implements CompanionBinderTransport.Session {
        final KeyBridgeProtocol.ServiceProxy proxy;
        final int token;
        // Main thread only after registration.
        int statusFlags;
        int lastKeySeq;

        KeySession(KeyBridgeProtocol.ServiceProxy proxy, KeyBridgeProtocol.RegisterReply reply) {
            this.proxy = proxy;
            token = reply.sessionToken;
            statusFlags = reply.statusFlags;
        }

        @Override public void unregister() throws RemoteException {
            proxy.unregisterSession(token);
        }
    }

    /** Snapshot host and preferences on main before handing them to the IPC executor. */
    private static final class HostState {
        final int scope;
        final int role;
        final int flags;
        final int[] rules;

        HostState(int scope, KeyBridgeHost host, int[] rules) {
            this.scope = scope;
            role = host != null ? host.getKeyBridgeRole() : KeyBridgeLogic.HOST_ROLE_NONE;
            flags = host != null ? host.getKeyBridgeHostFlags() : 0;
            this.rules = rules;
        }
    }

    private final CopyOnWriteArrayList<Runnable> statusListeners = new CopyOnWriteArrayList<>();
    private final CompanionBinderTransport<KeySession> transport = new CompanionBinderTransport<>(
        "KeyBridge", KeyBridgeLogic.COMPANION_PACKAGE, KeyBridgeLogic.COMPANION_IPC_SERVICE_CLASS,
        new KeyProtocol());
    private Context appCtx;
    private KeyBridgeHost activeHost;
    private long activeHostAttachedAtMs;

    private KeyBridgeClient() {}

    private final class KeyProtocol implements CompanionBinderTransport.Protocol<KeySession> {
        @Override public boolean enabled(Context app) {
            return !KeyBridgeLogic.SCOPE_KEY_OFF.equals(InputPrefs.getKeyBridgeScope(app))
                && isServiceEnabledInSettings(app);
        }

        @Override public boolean hasDemand() {
            return activeHost != null || !statusListeners.isEmpty();
        }

        @Override public Registration<KeySession> prepare(Peer<KeySession> peer) {
            HostState state = hostStateMain();
            KeyCallback callback = new KeyCallback(peer);
            return service -> {
                KeyBridgeProtocol.ServiceProxy proxy = new KeyBridgeProtocol.ServiceProxy(service);
                KeyBridgeProtocol.RegisterReply reply = proxy.registerSession(
                    callback, state.scope, state.role, state.flags, state.rules, state.rules.length);
                if (reply == null || reply.protocolVersion != KeyBridgeLogic.PROTOCOL_VERSION
                        || reply.sessionToken <= 0) return null;
                return new KeySession(proxy, reply);
            };
        }

        @Override public void connected(KeySession session) {
            // Focus or configuration may have changed while registerSession was in flight.
            pushHostStateMain(session, hostStateMain(), activeHost);
        }

        @Override public void retired(KeySession old) {
            if (activeHost != null) activeHost.onKeyBridgeDisconnected();
        }

        @Override public void changed() {
            notifyStatusListeners();
        }
    }

    private final class KeyCallback extends KeyBridgeProtocol.CallbackStub {
        private final Peer<KeySession> peer;

        KeyCallback(Peer<KeySession> peer) {
            this.peer = peer;
        }

        @Override protected boolean isCallerAuthorized(int callingUid) {
            return peer.authorize(callingUid);
        }

        @Override
        protected void onKeyEvent(
                int tok,
                int seq,
                int action,
                int keyCode,
                int scanCode,
                int metaState,
                int repeatCount,
                int flags,
                int deviceId,
                int source,
                int bridgeFlags,
                long downTime,
                long eventTime) {
            KeyEvent ev = new KeyEvent(
                downTime, eventTime, action, keyCode, repeatCount,
                metaState, deviceId, scanCode, flags, source);
            boolean syntheticRelease = (bridgeFlags & KeyBridgeLogic.BRIDGE_FLAG_SYNTHETIC_RELEASE) != 0;
            transport.onMain(() -> {
                KeySession session = peer.active();
                if (session == null || session.token != tok) return;
                dispatchIncomingKeyMain(session, seq, ev, syntheticRelease);
            });
        }

        @Override protected void onStateChanged(int tok, int statusFlags) {
            transport.onMain(() -> {
                KeySession session = peer.active();
                if (session == null || session.token != tok) return;
                updateStatusMain(session, statusFlags);
            });
        }
    }

    private void reconcileMain(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        transport.reconcile(appCtx);
    }

    private KeySession refreshMain(Context ctx) {
        appCtx = ctx.getApplicationContext();
        return transport.refresh(appCtx, this::notifyStatusListeners);
    }

    public void addStatusListener(Context ctx, Runnable listener) {
        if (listener == null) return;
        transport.onMain(() -> {
            statusListeners.addIfAbsent(listener);
            reconcileMain(ctx);
        });
    }

    public void removeStatusListener(Runnable listener) {
        if (listener == null) return;
        transport.onMain(() -> {
            if (statusListeners.remove(listener)) transport.reconcile(null);
        });
    }

    public void refreshStatus(Context ctx) {
        if (ctx == null) return;
        transport.onMain(() -> {
            KeySession session = refreshMain(ctx);
            if (session == null) return;
            transport.update(session, () -> {
                KeyBridgeProtocol.StatusReply reply = session.proxy.getStatus();
                if (reply == null || reply.protocolVersion != KeyBridgeLogic.PROTOCOL_VERSION) return;
                transport.onMain(() -> {
                    if (transport.active() == session) updateStatusMain(session, reply.statusFlags);
                });
            });
        });
    }

    private void updateStatusMain(KeySession session, int flags) {
        int previous = session.statusFlags;
        if (previous == flags) return;
        session.statusFlags = flags;
        if ((previous & KeyBridgeLogic.STATUS_A11Y_CONNECTED) == 0
                && (flags & KeyBridgeLogic.STATUS_A11Y_CONNECTED) != 0
                && (flags & KeyBridgeLogic.STATUS_A11Y_CONFIRMED) == 0) {
            nudgeWindowStateChanged(activeHost);
        }
        notifyStatusListeners();
    }

    public StatusSnapshot getStatusSnapshot(Context ctx) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("KeyBridge status must be read on the main thread");
        }
        Context c = ctx != null ? ctx.getApplicationContext() : appCtx;
        String scope = c != null ? InputPrefs.getKeyBridgeScope(c) : KeyBridgeLogic.DEFAULT_SCOPE;
        int requestedScope = KeyBridgeLogic.scopeToId(scope);
        if (c == null) {
            return new StatusSnapshot(
                CompanionState.NOT_INSTALLED, false, false, false, false, false, false, false,
                scope, requestedScope, 0, KeyBridgeLogic.SCOPE_OFF);
        }
        CompanionPackageVerifier.VerifiedPackage pkg =
            CompanionPackageVerifier.verifySameSignaturePackage(c, KeyBridgeLogic.COMPANION_PACKAGE);
        boolean installed = pkg.status != CompanionPackageVerifier.Status.NOT_INSTALLED
            && pkg.status != CompanionPackageVerifier.Status.INVALID_ARGS;
        boolean sigValid = pkg.isOk();
        boolean enabled = sigValid && isServiceEnabledInSettings(c);
        KeySession session = transport.active();
        boolean bound = session != null && enabled && requestedScope != KeyBridgeLogic.SCOPE_OFF;
        int sf = bound ? session.statusFlags : 0;
        boolean a11yConn = (sf & KeyBridgeLogic.STATUS_A11Y_CONNECTED) != 0;
        boolean a11yConf = (sf & KeyBridgeLogic.STATUS_A11Y_CONFIRMED) != 0;
        boolean a11yFull = (sf & KeyBridgeLogic.STATUS_A11Y_FULLSCREEN) != 0;
        int maxAllowedScope = bound ? KeyBridgeLogic.statusMaxAllowedScope(sf) : 0;
        int effectiveScope = (bound && a11yConn && requestedScope > KeyBridgeLogic.SCOPE_OFF)
            ? Math.min(requestedScope, maxAllowedScope)
            : KeyBridgeLogic.SCOPE_OFF;

        CompanionState state;
        if (!installed) {
            state = CompanionState.NOT_INSTALLED;
        } else if (pkg.status == CompanionPackageVerifier.Status.DISABLED) {
            state = CompanionState.NOT_ENABLED;
        } else if (!sigValid) {
            state = CompanionState.SIGNATURE_MISMATCH;
        } else if (!enabled) {
            state = CompanionState.NOT_ENABLED;
        } else if (KeyBridgeLogic.SCOPE_KEY_OFF.equals(scope)) {
            state = CompanionState.DISABLED_IN_ORONIX;
        } else if (bound && a11yConn) {
            state = CompanionState.CONNECTED;
        } else {
            state = CompanionState.CONNECTING;
        }
        return new StatusSnapshot(
            state, installed, sigValid, enabled, bound, a11yConn, a11yConf, a11yFull,
            scope, requestedScope, maxAllowedScope, effectiveScope);
    }

    public void attachHost(Context ctx, KeyBridgeHost host) {
        if (ctx == null || host == null) return;
        transport.onMain(() -> {
            if (activeHost != host) {
                activeHost = host;
                activeHostAttachedAtMs = SystemClock.uptimeMillis();
            }
            reconcileMain(ctx);
            KeySession session = transport.active();
            if (session != null) pushHostStateMain(session, hostStateMain(), host);
        });
    }

    public void updateHost(Context ctx, KeyBridgeHost host) {
        if (ctx == null || host == null) return;
        transport.onMain(() -> {
            if (activeHost != host) return;
            reconcileMain(ctx);
            KeySession session = transport.active();
            if (session != null) pushHostStateMain(session, hostStateMain(), null);
        });
    }

    public void detachHost(KeyBridgeHost host) {
        if (host == null) return;
        transport.onMain(() -> {
            if (activeHost != host) return;
            activeHost = null;
            KeySession session = transport.active();
            if (session != null) pushHostStateMain(session, hostStateMain(), null);
            transport.reconcile(null);
        });
    }

    public void onConfigChanged(Context ctx) {
        if (ctx == null) return;
        transport.onMain(() -> {
            KeySession session = refreshMain(ctx);
            if (session == null) return;
            pushHostStateMain(session, hostStateMain(), null);
            notifyStatusListeners();
        });
    }

    private static boolean isServiceEnabledInSettings(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(
                ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return KeyBridgeLogic.isServiceEnabledInSettingsString(
                enabled, KeyBridgeLogic.COMPANION_PACKAGE, KeyBridgeLogic.COMPANION_A11Y_SERVICE_CLASS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private HostState hostStateMain() {
        if (activeHost == null) return new HostState(KeyBridgeLogic.SCOPE_OFF, null, new int[0]);
        return new HostState(KeyBridgeLogic.scopeToId(InputPrefs.getKeyBridgeScope(appCtx)),
            activeHost, KeybindingLogic.packCustomRules(InputPrefs.getKeybindings(appCtx)));
    }

    private void pushHostStateMain(KeySession session, HostState state, KeyBridgeHost nudgeHost) {
        transport.update(session, () -> {
            session.proxy.updateHostState(
                session.token, state.scope, state.role, state.flags, state.rules, state.rules.length);
            if (nudgeHost != null) {
                transport.onMain(() -> {
                    if (transport.active() == session && activeHost == nudgeHost) {
                        nudgeWindowStateChanged(nudgeHost);
                    }
                });
            }
        });
    }

    private void dispatchIncomingKeyMain(KeySession session, int seq, KeyEvent ev, boolean syntheticRelease) {
        if (!syntheticRelease && seq <= session.lastKeySeq) return;
        if (seq > session.lastKeySeq) session.lastKeySeq = seq;
        KeyBridgeHost host = activeHost;
        if (host == null) return;
        if (!syntheticRelease
                && ev.getAction() == KeyEvent.ACTION_DOWN
                && ev.getEventTime() > 0L
                && ev.getEventTime() < activeHostAttachedAtMs) {
            return;
        }
        if (!syntheticRelease && (host.getKeyBridgeHostFlags() & KeyBridgeLogic.HOST_FLAG_ACTIVE) == 0) {
            return;
        }
        host.onBridgedKeyEvent(ev, syntheticRelease);
    }

    private void notifyStatusListeners() {
        for (Runnable r : statusListeners) {
            try {
                r.run();
            } catch (Throwable ignored) {}
        }
    }

    private static void nudgeWindowStateChanged(KeyBridgeHost host) {
        if (host == null) return;
        if ((host.getKeyBridgeHostFlags() & KeyBridgeLogic.HOST_FLAG_ACTIVE) == 0) return;
        View anchor = host.getKeyBridgeAnchorView();
        if (anchor != null && anchor.isAttachedToWindow() && anchor.isShown()) {
            try {
                anchor.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
            } catch (Throwable ignored) {}
        }
    }
}
