package today.honkai.oronix.api;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.BridgeEndpointRegistry;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;

/**
 * Per-instance host Unix {@code SOCK_SEQPACKET} + {@code SCM_RIGHTS} API broker daemon.
 *
 * Bridges guest {@code oronix-api} / {@code termux-*} CLI requests ({@code jx_vapi_proto.h})
 * on {@code <vapiDir>/ctl} (bind-mounted into guest {@code /run/user/0/api.sock}) to
 * {@link ApiBridgeClient}.
 *
 * Registration while disabled starts no server threads, opens no sockets and requests no
 * companion binding. Disabling an existing endpoint keeps its listener and workers available
 * for status queries and re-enablement until the instance stops.
 */
public final class ApiServer {
    private static final String LOG_SOURCE = "ApiServer";
    private static final int WORKER_POOL_SIZE = ApiBridgeLogic.MAX_CONCURRENT_CALLS;
    private static final long ACCEPT_JOIN_TIMEOUT_MS = 1_000L;
    private static final int INITIAL_REQ_TIMEOUT_MS = 5_000;
    private static final int WRITE_TIMEOUT_MS = 5_000;
    private static final int CANCEL_POLL_SLICE_MS = 200;
    private static final long FAST_RPC_WAIT_MS = 15L;
    private static final long BIND_WAIT_MS = 2_500L;
    private static final long STATUS_BIND_WAIT_MS = 1_500L;

    public interface StatusListener {
        void onApiServerStatusChanged();
    }

    private static final BridgeEndpointRegistry<InstanceEndpoint> REGISTRY = new BridgeEndpointRegistry<>();
    private static final CopyOnWriteArrayList<StatusListener> statusListeners =
        new CopyOnWriteArrayList<>();
    private static volatile BridgeResources bridge;
    private static final AtomicInteger workerSeq = new AtomicInteger(0);
    private static final AtomicInteger liveCallCount = new AtomicInteger(0);

    private static final class BridgeResources {
        final Context app;
        final ExecutorService workerPool = Executors.newFixedThreadPool(WORKER_POOL_SIZE, r -> {
            Thread t = new Thread(r, "Oronix-ApiWorker-" + workerSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        private boolean consumerAcquired;
        private boolean stopped;

        BridgeResources(Context app) {
            this.app = app;
        }

        synchronized void activate() {
            if (stopped || consumerAcquired) return;
            consumerAcquired = true;
            ApiBridgeClient.getInstance().acquireConsumer(app);
        }

        synchronized void deactivate() {
            if (stopped) return;
            stopped = true;
            if (consumerAcquired) {
                ApiBridgeClient.getInstance().releaseConsumer();
            }
            // Let queued handlers release their accepted sockets and active ones finish cancellation.
            workerPool.shutdown();
        }
    }

    private static final class ActiveClientCall implements ApiBridgeClient.CallListener {
        final int clientFd;
        final int reqId;
        private final Object writeLock = new Object();
        private final CountDownLatch done = new CountDownLatch(1);
        private boolean cancelled;
        private int resultCode;
        private String payload;
        private ParcelFileDescriptor outPfd;

        ActiveClientCall(int clientFd, int reqId) {
            this.clientFd = clientFd;
            this.reqId = reqId;
        }

        @Override public boolean isDone() {
            return done.getCount() == 0;
        }

        @Override
        public void onEvent(int eventType, String jsonPayload) {
            String guestPayload = eventType == ApiBridgeLogic.EVENT_ACTION_REQUIRED
                ? ApiServerLogic.redactActionToken(jsonPayload) : jsonPayload;
            byte[] pkt = ApiServerLogic.encodeEventPacket(reqId, eventType, guestPayload);
            synchronized (writeLock) {
                if (!isDone()) sendPacketDirect(clientFd, pkt, -1);
            }
        }

        // A disconnect can complete on the main thread. Never wait for an event write here.
        private synchronized boolean complete(
                boolean cancel, int code, String body, ParcelFileDescriptor fd) {
            if (isDone()) return false;
            cancelled = cancel;
            resultCode = code;
            payload = body;
            outPfd = fd;
            done.countDown();
            return true;
        }

        @Override
        public void onResult(int code, String jsonPayload, ParcelFileDescriptor fd) {
            if (!complete(false, code, jsonPayload, fd)) ApiBridgeProtocol.closeQuietly(fd);
        }

        void cancel(int code, String reason) {
            complete(true, code, reason, null);
        }

        void awaitResult(InstanceEndpoint ep, boolean isStream) throws InterruptedException {
            long startNs = System.nanoTime();
            if (done.await(FAST_RPC_WAIT_MS, TimeUnit.MILLISECONDS)) return;
            byte[] ctrlBuf = new byte[Math.max(256, ApiServerLogic.VAPI_HDR_SIZE + 64)];
            while (!isDone()) {
                if (!REGISTRY.isEndpointActive(ep)) {
                    cancel(ApiBridgeLogic.ERR_DISABLED, "API Bridge disconnected");
                    return;
                }
                if (!isStream && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                        >= ApiServerLogic.VAPI_ACTION_TIMEOUT_MS) {
                    cancel(ApiBridgeLogic.ERR_TIMEOUT, "API call timed out");
                    return;
                }
                int n = PtyBridge.recvUnixPacket(
                    clientFd, ctrlBuf, 0, ctrlBuf.length, CANCEL_POLL_SLICE_MS);
                if (n == -2) continue;
                if (n <= 0) return; // Guest gone. Finish without a reply.
                ApiServerLogic.PacketHeader hdr = ApiServerLogic.parseHeader(ctrlBuf, 0, n);
                if (hdr != null && hdr.msgType == ApiServerLogic.VAPI_MSG_CANCEL
                        && (hdr.reqId == 0 || hdr.reqId == reqId)) {
                    cancel(ApiBridgeLogic.ERR_CANCELLED, "Cancelled by guest");
                    return;
                }
            }
        }

        // Only the request worker consumes the winning result, including synchronous invoke errors.
        void finish(ApiBridgeClient.InvokeHandle handle) {
            // Seal an unfinished call on guest EOF, interruption or a failed invocation.
            cancel(ApiBridgeLogic.ERR_CANCELLED, null);
            try {
                if (cancelled && handle != null) handle.cancel();
                synchronized (writeLock) {
                    if (cancelled) {
                        if (payload != null) sendPacketDirect(clientFd,
                            ApiServerLogic.encodeErrorRespPacket(reqId, resultCode, payload), -1);
                    } else {
                        sendResult();
                    }
                }
            } finally {
                ApiBridgeProtocol.closeQuietly(outPfd);
                synchronized (writeLock) {
                    PtyBridge.closeFd(clientFd);
                }
            }
        }

        private void sendResult() {
            boolean hasFd = outPfd != null && resultCode == ApiBridgeLogic.RESULT_OK;
            byte[] pkt = ApiServerLogic.encodeRespPacket(reqId, resultCode, payload, hasFd);
            int fdToSend = -1;
            if (hasFd) {
                // Oversize payloads are encoded as errors without an FD.
                ApiServerLogic.PacketHeader hdr = ApiServerLogic.parseHeader(pkt, 0, pkt.length);
                if (hdr != null && (hdr.flags & ApiServerLogic.VAPI_FLAG_HAS_FD) != 0) {
                    fdToSend = outPfd.getFd();
                }
            }
            sendPacketDirect(clientFd, pkt, fdToSend);
        }
    }

    private static final class InstanceEndpoint {
        final String instId;
        final Context app;
        final ApiHostPolicy hostPolicy;
        final File ctlSockFile;
        final int listenFd;
        final int wakeReadFd;
        final int wakeWriteFd;
        final Object callsLock = new Object();
        final List<ActiveClientCall> activeCalls = new ArrayList<>();
        volatile boolean closed = false;
        Thread acceptThread;

        InstanceEndpoint(
                String instId,
                Context app,
                ApiHostPolicy hostPolicy,
                File ctlSockFile,
                int listenFd,
                int wakeReadFd,
                int wakeWriteFd) {
            this.instId = instId;
            this.app = app;
            this.hostPolicy = ApiHostPolicy.orFailClosed(hostPolicy);
            this.ctlSockFile = ctlSockFile;
            this.listenFd = listenFd;
            this.wakeReadFd = wakeReadFd;
            this.wakeWriteFd = wakeWriteFd;
        }
    }

    private ApiServer() {}

    public static void addStatusListener(StatusListener listener) {
        if (listener != null) {
            statusListeners.addIfAbsent(listener);
        }
    }

    public static void removeStatusListener(StatusListener listener) {
        if (listener != null) {
            statusListeners.remove(listener);
        }
    }

    public static int activeInstanceCount() {
        return REGISTRY.activeCount();
    }

    public static int activeCallCount() {
        return Math.max(0, liveCallCount.get());
    }

    public static boolean isRunning() {
        return activeInstanceCount() > 0;
    }

    /**
     * Immediately disconnects all active API Bridge sessions: marks every active endpoint
     * disconnected and cancels all in-flight companion calls while keeping bind-mounted
     * {@code ctl} sockets intact until instances stop.
     */
    public static void disconnectAllSessions() {
        for (InstanceEndpoint ep : REGISTRY.disconnectAll()) {
            cancelAllEndpointCalls(ep, "API Bridge disconnected");
        }
        notifyStatusListeners();
    }

    /**
     * Re-arms previously disconnected endpoints when the user toggles API Bridge back ON while
     * instances are already running, or disconnects them immediately when toggled OFF.
     */
    public static void onApiBridgeEnabledChanged(boolean enabled) {
        if (!enabled) {
            disconnectAllSessions();
            return;
        }
        REGISTRY.reconnectAll();
        notifyStatusListeners();
    }

    public static boolean registerInstance(
            Context ctx, String instId, File vapiDir, ApiHostPolicy hostPolicy) {
        if (ctx == null || instId == null || instId.isEmpty() || vapiDir == null) {
            return false;
        }
        Context app = ctx.getApplicationContext();
        if (!PrefsStore.isApiBridgeEnabled(app)) {
            return false;
        }
        /* Tear down any prior endpoint for instId BEFORE binding the new ctl socket so old
         * cleanup cannot unlink the new socket. */
        InstanceEndpoint prior = REGISTRY.detachForReplace(instId);
        InstanceEndpoint ep = null;
        boolean committed = false;
        try {
            if (prior != null) teardownEndpoint(prior, null);
            ep = bindEndpoint(app, instId, vapiDir, hostPolicy);
            if (ep == null) return false;
            BridgeEndpointRegistry.Registration<InstanceEndpoint> registration;
            BridgeResources current;
            synchronized (REGISTRY) {
                registration = REGISTRY.commitRegister(
                    instId, ep, () -> PrefsStore.isApiBridgeEnabled(app), () -> {
                        bridge = new BridgeResources(app);
                        return true;
                    });
                current = registration.accepted ? bridge : null;
            }
            if (!registration.accepted) return false;
            committed = true;
            if (registration.startedBridge) current.activate();
            if (registration.replaced != null) teardownEndpoint(registration.replaced, ep);
            startAcceptThread(ep, current.workerPool);
            ApiBridgeClient.getInstance().refreshStatus(app);
            notifyStatusListeners();
            return true;
        } catch (RuntimeException | Error failure) {
            // SessionResources cannot unregister an endpoint until this method returns true.
            if (committed) unregisterInstance(instId);
            throw failure;
        } finally {
            if (!committed) {
                if (ep != null) teardownEndpoint(ep, null);
                if (prior != null) finishUnregister(instId);
            }
        }
    }

    private static InstanceEndpoint bindEndpoint(
            Context app, String instId, File vapiDir, ApiHostPolicy hostPolicy) {
        if (!PosixFs.ensurePrivateDirNoFollow(vapiDir, 0700)) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to prepare vapi directory");
            return null;
        }

        File ctlSock = new File(vapiDir, "ctl");
        int listenFd = PtyBridge.listenUnixSeqpacket(ctlSock.getPath());
        if (listenFd < 0) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "listenUnixSeqpacket failed (err=" + listenFd + ")");
            return null;
        }
        int[] wakePipe = PtyBridge.createWakePipe();
        if (wakePipe == null || wakePipe.length != 2) {
            PtyBridge.closeFd(listenFd);
            PosixFs.removeIfFileOrSymlink(ctlSock);
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "createWakePipe failed");
            return null;
        }

        return new InstanceEndpoint(instId, app, hostPolicy, ctlSock, listenFd, wakePipe[0], wakePipe[1]);
    }

    private static void startAcceptThread(InstanceEndpoint ep, ExecutorService pool) {
        String shortId = ep.instId.substring(0, Math.min(ep.instId.length(), 8));
        Thread t = new Thread(() -> acceptLoop(ep, pool), "Oronix-ApiCtl-" + shortId);
        t.setDaemon(true);
        synchronized (ep) {
            if (ep.closed) return;
            ep.acceptThread = t;
            t.start();
        }
    }

    public static void unregisterInstance(String instId) {
        if (instId == null || instId.isEmpty()) return;
        InstanceEndpoint ep = REGISTRY.detachForUnregister(instId);
        if (ep == null) return;
        try {
            teardownEndpoint(ep, null);
        } finally {
            finishUnregister(instId);
        }
    }

    private static void finishUnregister(String instId) {
        BridgeResources toStop;
        synchronized (REGISTRY) {
            BridgeResources current = bridge;
            boolean stoppedBridge = REGISTRY.finishUnregister(instId, () -> bridge = null);
            toStop = stoppedBridge ? current : null;
        }
        if (toStop != null) {
            toStop.deactivate();
        }
        notifyStatusListeners();
    }

    private static void teardownEndpoint(InstanceEndpoint ep, InstanceEndpoint replacement) {
        Thread t;
        synchronized (ep) {
            ep.closed = true;
            t = ep.acceptThread;
        }
        cancelAllEndpointCalls(ep, "Instance API bridge stopped");
        try {
            PtyBridge.writeFd(ep.wakeWriteFd, new byte[]{1}, 1);
        } catch (Throwable ignored) {}
        /* Close write end before join so acceptThread wakes on POLLHUP even if pipe was full. */
        PtyBridge.closeFd(ep.wakeWriteFd);
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(ACCEPT_JOIN_TIMEOUT_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        PtyBridge.closeFd(ep.listenFd);
        PtyBridge.closeFd(ep.wakeReadFd);
        // A competing commit may already own the same path.
        if (replacement == null || !ep.ctlSockFile.equals(replacement.ctlSockFile)) {
            PosixFs.removeIfFileOrSymlink(ep.ctlSockFile);
        }
    }

    private static void cancelAllEndpointCalls(InstanceEndpoint ep, String reason) {
        if (ep == null) return;
        List<ActiveClientCall> calls;
        synchronized (ep.callsLock) {
            if (ep.activeCalls.isEmpty()) return;
            calls = new ArrayList<>(ep.activeCalls);
        }
        for (ActiveClientCall call : calls) {
            call.cancel(ApiBridgeLogic.ERR_DISABLED, reason);
        }
    }

    private static void acceptLoop(InstanceEndpoint ep, ExecutorService pool) {
        while (!ep.closed) {
            int clientFd = PtyBridge.acceptUnixClient(ep.listenFd, ep.wakeReadFd);
            if (clientFd == -2 || ep.closed) {
                if (clientFd >= 0) PtyBridge.closeFd(clientFd);
                break;
            }
            if (clientFd < 0) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            try {
                pool.execute(() -> handleClient(ep, clientFd));
            } catch (RejectedExecutionException rejected) {
                PtyBridge.closeFd(clientFd);
            }
        }
    }

    private static void handleClient(InstanceEndpoint ep, int clientFd) {
        ParcelFileDescriptor inPfd = null;
        ActiveClientCall activeCall = null;
        ApiBridgeClient.InvokeHandle handle = null;
        try {
            if (ep.closed) return;
            byte[] reqBuf = new byte[ApiServerLogic.VAPI_MAX_PACKET_BYTES];
            int[] outFd = new int[] { -1 };
            int n = PtyBridge.recvUnixPacketWithFd(
                clientFd, reqBuf, 0, reqBuf.length, outFd, INITIAL_REQ_TIMEOUT_MS);
            int rawInFd = outFd[0];
            if (rawInFd >= 0) {
                try {
                    inPfd = ParcelFileDescriptor.adoptFd(rawInFd);
                } catch (Throwable t) {
                    PtyBridge.closeFd(rawInFd);
                }
            }
            if (n <= 0) {
                return;
            }

            ApiServerLogic.PacketHeader hdr = ApiServerLogic.parseHeader(reqBuf, 0, n);
            if (hdr == null || hdr.msgType != ApiServerLogic.VAPI_MSG_REQ || hdr.reqId == 0) {
                int rid = (hdr != null) ? hdr.reqId : 0;
                sendPacketDirect(
                    clientFd,
                    ApiServerLogic.encodeErrorRespPacket(
                        rid, ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid VAPI request header"),
                    -1);
                return;
            }

            ApiServerLogic.ParsedRequest req = ApiServerLogic.parseRequestJson(
                reqBuf, ApiServerLogic.VAPI_HDR_SIZE, hdr.payloadLen);
            if (req == null) {
                sendPacketDirect(
                    clientFd,
                    ApiServerLogic.encodeErrorRespPacket(
                        hdr.reqId, ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid VAPI request JSON"),
                    -1);
                return;
            }

            Context ctx = ep.app;
            if (ApiBridgeLogic.METHOD_SYSTEM_STATUS.equals(req.method)) {
                handleSystemStatus(ctx, ep, clientFd, hdr.reqId);
                return;
            }

            if (PrefsStore.isApiBridgeEnabled(ctx)) {
                synchronized (ep.callsLock) {
                    if (REGISTRY.isEndpointActive(ep)) {
                        activeCall = new ActiveClientCall(clientFd, hdr.reqId);
                        ep.activeCalls.add(activeCall);
                    }
                }
            }
            if (activeCall == null) {
                sendPacketDirect(
                    clientFd,
                    ApiServerLogic.encodeErrorRespPacket(
                        hdr.reqId, ApiBridgeLogic.ERR_DISABLED, "API Bridge disconnected"),
                    -1);
                return;
            }

            liveCallCount.incrementAndGet();
            notifyStatusListeners();

            boolean isStream = (hdr.flags & ApiServerLogic.VAPI_FLAG_STREAM) != 0;
            int invokeFlags = isStream ? ApiBridgeLogic.INVOKE_FLAG_STREAM : 0;
            if (ep.hostPolicy.isHostForeground()) {
                invokeFlags |= ApiBridgeLogic.INVOKE_FLAG_HOST_FOREGROUND;
            }

            if (activeCall.isDone()) return;
            ParcelFileDescriptor fdToPass = inPfd;
            inPfd = null; /* Ownership transferred to ApiBridgeClient.invokeAsync. */
            handle = ApiBridgeClient.getInstance().invokeAsync(
                ctx, invokeFlags, req.method, req.paramsJson, fdToPass, BIND_WAIT_MS, ep.hostPolicy, activeCall);
            // A disconnect can own the terminal callback before invokeAsync returns a null handle.
            activeCall.awaitResult(ep, isStream);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            AppLogStore.append(ep.instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Client handler error: " + t.getClass().getSimpleName());
        } finally {
            ApiBridgeProtocol.closeQuietly(inPfd);
            if (activeCall == null) {
                PtyBridge.closeFd(clientFd);
            } else {
                try {
                    activeCall.finish(handle);
                } finally {
                    synchronized (ep.callsLock) {
                        ep.activeCalls.remove(activeCall);
                    }
                    liveCallCount.decrementAndGet();
                    notifyStatusListeners();
                }
            }
        }
    }

    private static void handleSystemStatus(
            Context ctx, InstanceEndpoint ep, int clientFd, int reqId) {
        ApiBridgeClient client = ApiBridgeClient.getInstance();
        ApiBridgeClient.StatusSnapshot snap =
            (REGISTRY.isEndpointActive(ep) && PrefsStore.isApiBridgeEnabled(ctx))
                ? client.refreshStatusBlocking(ctx, STATUS_BIND_WAIT_MS)
                : client.getStatusSnapshot(ctx);
        String json = ApiServerLogic.buildSystemStatusJson(
            snap.state.name().toLowerCase(Locale.ROOT),
            snap.enabledInOronix,
            snap.installed,
            snap.signatureValid,
            snap.bound,
            snap.protocolVersion,
            snap.statusFlags,
            snap.domainPolicyPacked,
            snap.activeCalls);
        sendPacketDirect(
            clientFd,
            ApiServerLogic.encodeRespPacket(reqId, ApiBridgeLogic.RESULT_OK, json, false),
            -1);
    }

    private static void sendPacketDirect(int clientFd, byte[] pkt, int fdToSend) {
        PtyBridge.sendUnixPacketWithFd(
            clientFd, pkt, 0, pkt.length, fdToSend, WRITE_TIMEOUT_MS);
    }

    private static void notifyStatusListeners() {
        for (StatusListener l : statusListeners) {
            try {
                l.onApiServerStatusChanged();
            } catch (Throwable ignored) {}
        }
    }
}
