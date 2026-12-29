package today.honkai.oronix.usb;

import android.content.Context;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.BridgeEndpointRegistry;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;

/**
 * Per-instance host Unix {@code SOCK_SEQPACKET} + {@code SCM_RIGHTS} USB broker daemon.
 *
 * Bridges guest {@code libjanux.so} {@code /dev/bus/usb/BBB/DDD} opens and {@code oronix-usb}
 * CLI requests ({@code jx_vusb_proto.h}) to {@link UsbBridgeClient} and keeps each registered
 * instance's virtual {@code /dev/bus/usb}, {@code /sys/bus/usb/devices}, {@code /run/udev/data},
 * and {@code /sys/dev/char} trees synchronized on USB attach/detach/permission events.
 *
 * Zero-cost when disabled: allocates 0 threads, 0 sockets, and 0 Binder connections unless USB
 * Bridge is enabled in preferences AND an instance registers.
 */
public final class UsbServer {
    private static final String LOG_SOURCE = "UsbServer";
    private static final int WORKER_POOL_SIZE = 4;
    private static final long ACCEPT_JOIN_TIMEOUT_MS = 1_000L;

    public interface StatusListener {
        void onUsbServerStatusChanged();
    }

    private static final BridgeEndpointRegistry<InstanceEndpoint> REGISTRY = new BridgeEndpointRegistry<>();
    private static final CopyOnWriteArrayList<StatusListener> statusListeners =
        new CopyOnWriteArrayList<>();
    private static volatile BridgeResources bridge;
    private static final AtomicInteger workerSeq = new AtomicInteger(0);
    private static final AtomicLong ueventSeq = new AtomicLong(0L);
    // Guard both counts with REGISTRY so a late shutdown cannot clear a new registration.
    private static int cachedAuthorizedCount;
    private static int cachedDeviceCount;

    // Each run owns a distinct listener so a delayed stop cannot remove its successor's listener.
    private static final class BridgeResources implements UsbBridgeClient.Listener {
        final Context app;
        final ExecutorService workerPool = Executors.newFixedThreadPool(WORKER_POOL_SIZE, r -> {
            Thread t = new Thread(r, "Oronix-UsbWorker-" + workerSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        final ExecutorService vfsSyncExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Oronix-UsbVfsSync");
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
            UsbBridgeClient client = UsbBridgeClient.getInstance();
            client.acquireConsumer(app);
            client.addListener(app, this);
        }

        synchronized void deactivate() {
            if (stopped) return;
            stopped = true;
            if (consumerAcquired) {
                UsbBridgeClient client = UsbBridgeClient.getInstance();
                client.removeListener(this);
                client.releaseConsumer();
            }
            workerPool.shutdownNow();
            vfsSyncExec.shutdownNow();
        }

        @Override public void onUsbBridgeUpdated(int reasonCode) {
            scheduleVfsSyncAll();
        }

        void scheduleVfsSyncAll() {
            if (bridge != this || REGISTRY.activeCount() == 0) return;
            try {
                vfsSyncExec.execute(() -> {
                    UsbBridgeClient.StatusSnapshot snap = UsbBridgeClient.getInstance().getStatusSnapshot(app);
                    if (bridge == this) syncAllEndpointsNow(snap.devices);
                });
            } catch (RejectedExecutionException ignored) {}
        }
    }

    private static final class UeventSubscriber {
        final int fd;
        int consecutiveEagain = 0;
        boolean closed = false;

        UeventSubscriber(int fd) {
            this.fd = fd;
        }
    }

    private static final class InstanceEndpoint {
        final String instId;
        final File vusbDir;
        final File udevDataDir;
        final File sysDevCharDir;
        final File ctlSockFile;
        final int listenFd;
        final int wakeReadFd;
        final int wakeWriteFd;
        final Object vfsLock = new Object();
        final Object subLock = new Object();
        final List<UeventSubscriber> subscribers = new ArrayList<>();
        int pendingSubscribers = 0;
        List<UsbBridgeLogic.UsbDeviceInfo> lastSyncedDevices = Collections.emptyList();
        volatile boolean closed = false;
        Thread acceptThread;

        InstanceEndpoint(
                String instId,
                File vusbDir,
                File udevDataDir,
                File sysDevCharDir,
                File ctlSockFile,
                int listenFd,
                int wakeReadFd,
                int wakeWriteFd) {
            this.instId = instId;
            this.vusbDir = vusbDir;
            this.udevDataDir = udevDataDir;
            this.sysDevCharDir = sysDevCharDir;
            this.ctlSockFile = ctlSockFile;
            this.listenFd = listenFd;
            this.wakeReadFd = wakeReadFd;
            this.wakeWriteFd = wakeWriteFd;
        }
    }

    private UsbServer() {}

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

    public static boolean isInstanceEndpointActive(String instId) {
        return instId != null && !instId.isEmpty() && REGISTRY.isEndpointActive(instId);
    }

    public static int authorizedDeviceCount() {
        synchronized (REGISTRY) {
            return REGISTRY.activeCount() > 0 ? cachedAuthorizedCount : 0;
        }
    }

    public static boolean isRunning() {
        return activeInstanceCount() > 0;
    }

    /**
     * Immediately disconnects all active USB bridge sessions: marks every active instance
     * endpoint disconnected, wipes its projected {@code /dev/bus/usb}, sysfs, and {@code c189:*} /
     * {@code 189:*} entries, broadcasts {@code remove} uevents for all previously visible devices,
     * and closes all uevent subscriber sockets while leaving bind-mounted {@code ctl} sockets
     * intact until instances stop.
     */
    public static void disconnectAllSessions() {
        List<InstanceEndpoint> snapshot = REGISTRY.disconnectAll();
        clearCountsIfIdle();
        for (InstanceEndpoint ep : snapshot) {
            synchronized (ep.vfsLock) {
                if (ep.closed || REGISTRY.isEndpointActive(ep)) continue;
                List<UsbBridgeLogic.UsbDeviceInfo> prev = ep.lastSyncedDevices;
                ep.lastSyncedDevices = Collections.emptyList();
                UsbVfsManager.sync(
                    ep.vusbDir, ep.udevDataDir, ep.sysDevCharDir, Collections.emptyList());
                List<UsbServerLogic.UeventEvent> removals =
                    UsbServerLogic.diffDevicesForUevent(prev, Collections.emptyList());
                if (!removals.isEmpty()) {
                    broadcastUevents(ep, removals);
                }
                closeAllSubscribers(ep);
            }
        }
        notifyStatusListeners();
    }

    /**
     * Re-arms previously disconnected endpoints when the user toggles USB Bridge back ON while
     * instances are already running, or disconnects them immediately when toggled OFF.
     */
    public static void onUsbBridgeEnabledChanged(Context ctx, boolean enabled) {
        if (!enabled) {
            disconnectAllSessions();
            return;
        }
        if (REGISTRY.reconnectAll()) {
            BridgeResources current = bridge;
            if (current != null) current.scheduleVfsSyncAll();
        }
        notifyStatusListeners();
    }

    public static boolean registerInstance(
            Context ctx,
            String instId,
            File vusbDir,
            File udevDataDir,
            File sysDevCharDir) {
        if (ctx == null || instId == null || instId.isEmpty()
                || vusbDir == null || udevDataDir == null || sysDevCharDir == null) {
            return false;
        }
        Context app = ctx.getApplicationContext();
        if (!PrefsStore.isUsbBridgeEnabled(app)) {
            return false;
        }
        /* Tear down any prior endpoint for instId BEFORE binding the new ctl socket so old
         * cleanup cannot unlink the new ctl socket or wipe newly seeded VFS entries. */
        InstanceEndpoint prior = REGISTRY.detachForReplace(instId);
        InstanceEndpoint ep = null;
        boolean committed = false;
        try {
            if (prior != null) teardownEndpoint(prior, null);
            ep = bindEndpoint(instId, vusbDir, udevDataDir, sysDevCharDir);
            if (ep == null) return false;

            // Seed the projection from cached devices without binding the companion.
            UsbBridgeClient client = UsbBridgeClient.getInstance();
            List<UsbBridgeLogic.UsbDeviceInfo> initial = client.getStatusSnapshot(app).devices;
            ep.lastSyncedDevices = initial;
            UsbVfsManager.sync(vusbDir, udevDataDir, sysDevCharDir, initial);
            BridgeEndpointRegistry.Registration<InstanceEndpoint> registration;
            BridgeResources current;
            synchronized (REGISTRY) {
                registration = REGISTRY.commitRegister(
                    instId, ep, () -> PrefsStore.isUsbBridgeEnabled(app), () -> {
                        bridge = new BridgeResources(app);
                        return true;
                    });
                current = registration.accepted ? bridge : null;
            }
            if (!registration.accepted) return false;
            committed = true;
            updateCachedDeviceCounts(initial);
            if (registration.startedBridge) current.activate();
            if (registration.replaced != null) teardownEndpoint(registration.replaced, ep);
            startAcceptThread(ep, current);
            client.refreshDevices(app);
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
            String instId, File vusbDir, File udevDataDir, File sysDevCharDir) {
        if (!UsbVfsManager.prepareDirectories(vusbDir, udevDataDir, sysDevCharDir)) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to prepare vusb directories");
            return null;
        }

        File ctlSock = new File(vusbDir, "ctl");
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

        return new InstanceEndpoint(
            instId, vusbDir, udevDataDir, sysDevCharDir, ctlSock,
            listenFd, wakePipe[0], wakePipe[1]);
    }

    private static void startAcceptThread(InstanceEndpoint ep, BridgeResources current) {
        String shortId = ep.instId.substring(0, Math.min(ep.instId.length(), 8));
        Thread t = new Thread(() -> acceptLoop(ep, current), "Oronix-UsbCtl-" + shortId);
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
        clearCountsIfIdle();
        notifyStatusListeners();
    }

    private static void teardownEndpoint(InstanceEndpoint ep, InstanceEndpoint replacement) {
        Thread t;
        synchronized (ep) {
            ep.closed = true;
            t = ep.acceptThread;
        }
        synchronized (ep.vfsLock) {
            List<UsbBridgeLogic.UsbDeviceInfo> prev = ep.lastSyncedDevices;
            ep.lastSyncedDevices = Collections.emptyList();
            List<UsbServerLogic.UeventEvent> removals =
                UsbServerLogic.diffDevicesForUevent(prev, Collections.emptyList());
            if (!removals.isEmpty()) {
                broadcastUevents(ep, removals);
            }
            closeAllSubscribers(ep);
        }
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
        synchronized (ep.vfsLock) {
            UsbVfsManager.cleanupSharedEntries(
                replacement != null && ep.udevDataDir.equals(replacement.udevDataDir) ? null : ep.udevDataDir,
                replacement != null && ep.sysDevCharDir.equals(replacement.sysDevCharDir) ? null : ep.sysDevCharDir);
        }
    }

    private static void acceptLoop(InstanceEndpoint ep, BridgeResources current) {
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
                current.workerPool.execute(() -> handleClient(current.app, ep, clientFd));
            } catch (RejectedExecutionException rejected) {
                PtyBridge.closeFd(clientFd);
            }
        }
    }

    private static void handleClient(Context ctx, InstanceEndpoint ep, int clientFd) {
        boolean keepOpen = false;
        try {
            byte[] reqBuf = new byte[UsbServerLogic.VUSB_REQ_SIZE];
            int n = PtyBridge.recvUnixPacket(
                clientFd, reqBuf, 0, reqBuf.length, UsbServerLogic.VUSB_CTL_TIMEOUT_MS);
            if (n <= 0) {
                return;
            }
            UsbServerLogic.CtlRequest req = UsbServerLogic.parseRequest(reqBuf, 0, n);
            if (req == null) {
                sendPacket(clientFd,
                    UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EPROTO, "invalid request"),
                    -1);
                return;
            }

            switch (req.op) {
                case UsbServerLogic.VUSB_OP_OPEN:
                    handleOpen(ctx, ep, clientFd, req);
                    break;
                case UsbServerLogic.VUSB_OP_LIST:
                    handleList(ctx, ep, clientFd);
                    break;
                case UsbServerLogic.VUSB_OP_REQ_PERM:
                    handleRequestPermission(ctx, ep, clientFd, req);
                    break;
                case UsbServerLogic.VUSB_OP_STATUS:
                    handleStatus(ctx, ep, clientFd);
                    break;
                case UsbServerLogic.VUSB_OP_SUBSCRIBE_UEVENT:
                    keepOpen = handleSubscribeUevent(ctx, ep, clientFd);
                    break;
                default:
                    sendPacket(clientFd,
                        UsbServerLogic.encodeErrorResponse(
                            UsbServerLogic.NEG_EOPNOTSUPP, "unsupported op"),
                        -1);
                    break;
            }
        } catch (Throwable t) {
            AppLogStore.append(ep.instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Client handler error: " + t.getClass().getSimpleName());
        } finally {
            if (!keepOpen) {
                PtyBridge.closeFd(clientFd);
            }
        }
    }

    private static void handleOpen(
            Context ctx, InstanceEndpoint ep, int clientFd, UsbServerLogic.CtlRequest req) {
        if (!REGISTRY.isEndpointActive(ep) || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return;
        }
        if (!UsbBridgeLogic.isValidBusDev(req.bus, req.dev)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EINVAL, "invalid bus/dev"),
                -1);
            return;
        }
        try (UsbBridgeProtocol.OpenDeviceReply reply =
                UsbBridgeClient.getInstance().openDeviceBlocking(ctx, req.bus, req.dev, req.flags)) {
            if (reply != null && reply.openResult == UsbBridgeLogic.OPEN_OK && reply.pfd != null) {
                int fdToSend = reply.pfd.getFd();
                byte[] resp = UsbServerLogic.encodeResponse(UsbServerLogic.VUSB_RESP_F_HAS_FD, 0, null);
                sendPacket(clientFd, resp, fdToSend);
            } else {
                int code = (reply != null) ? reply.openResult : UsbBridgeLogic.OPEN_ERR_OPEN_FAILED;
                int negErr = UsbBridgeLogic.mapOpenResultToNegErrno(code);
                sendPacket(clientFd, UsbServerLogic.encodeResponse(0, negErr, null), -1);
            }
        }
    }

    private static void handleList(Context ctx, InstanceEndpoint ep, int clientFd) {
        if (!REGISTRY.isEndpointActive(ep) || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "disabled_in_oronix"),
                -1);
            return;
        }
        UsbBridgeClient client = UsbBridgeClient.getInstance();
        UsbBridgeProtocol.ListDevicesReply rep = client.listDevicesBlocking(ctx);
        if (rep == null) {
            UsbBridgeClient.StatusSnapshot snap = client.getStatusSnapshot(ctx);
            int negErr = mapUnavailableStateToErrno(snap.state);
            String hint = snap.state.name().toLowerCase(Locale.ROOT);
            sendPacket(clientFd, UsbServerLogic.encodeErrorResponse(negErr, hint), -1);
            return;
        }
        /* Sync VFS from the monotonically newest cached snapshot to avoid out-of-order clobber. */
        List<UsbBridgeLogic.UsbDeviceInfo> snapDevices = client.getStatusSnapshot(ctx).devices;
        syncEndpointNow(ep, snapDevices);
        if (updateCachedDeviceCounts(snapDevices)) notifyStatusListeners();
        byte[] payload = UsbServerLogic.encodeDeviceListPayload(rep.devices);
        byte[] resp = UsbServerLogic.encodeResponse(0, 0, payload);
        sendPacket(clientFd, resp, -1);
    }

    private static void handleRequestPermission(
            Context ctx, InstanceEndpoint ep, int clientFd, UsbServerLogic.CtlRequest req) {
        if (!REGISTRY.isEndpointActive(ep) || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return;
        }
        if (!UsbBridgeLogic.isValidBusDev(req.bus, req.dev)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EINVAL, "invalid bus/dev"),
                -1);
            return;
        }
        UsbBridgeClient client = UsbBridgeClient.getInstance();
        int permRes = client.requestPermissionAndWait(
            ctx, req.bus, req.dev, UsbServerLogic.VUSB_PERM_WAIT_MS);
        if (permRes == UsbBridgeLogic.PERM_GRANTED) {
            /* Synchronously refresh VFS before replying so descriptors & serial appear immediately. */
            UsbBridgeProtocol.ListDevicesReply fresh = client.listDevicesBlocking(ctx, 1_500L);
            if (fresh != null) {
                syncAllEndpointsNow(client.getStatusSnapshot(ctx).devices);
            }
            sendPacket(clientFd, UsbServerLogic.encodeResponse(0, 0, null), -1);
        } else {
            int negErr = UsbServerLogic.mapPermResultToNegErrno(permRes);
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(negErr, permResultHint(permRes)),
                -1);
        }
    }

    private static boolean handleSubscribeUevent(
            Context ctx, InstanceEndpoint ep, int clientFd) {
        if (!REGISTRY.isEndpointActive(ep) || !PrefsStore.isUsbBridgeEnabled(ctx)) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return false;
        }
        boolean full = false;
        boolean unavailable = false;
        synchronized (ep.subLock) {
            if (!REGISTRY.isEndpointActive(ep)) {
                unavailable = true;
            } else if (ep.subscribers.size() + ep.pendingSubscribers
                    >= UsbServerLogic.MAX_UEVENT_SUBSCRIBERS) {
                full = true;
            } else {
                ep.pendingSubscribers++;
            }
        }
        if (unavailable) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(UsbServerLogic.NEG_EACCES, "usb bridge disconnected"),
                -1);
            return false;
        }
        if (full) {
            sendPacket(clientFd,
                UsbServerLogic.encodeErrorResponse(
                    UsbServerLogic.NEG_EMFILE, "too many uevent subscribers"),
                -1);
            return false;
        }

        /* Send 16-byte ack outside locks before adding to subscribers so no uevent frame
         * can ever overtake the subscribe ack on this SOCK_SEQPACKET connection. */
        byte[] ack = UsbServerLogic.encodeResponse(0, 0, null);
        int wr = PtyBridge.sendUnixPacketWithFd(
            clientFd, ack, 0, ack.length, -1, UsbServerLogic.VUSB_CTL_TIMEOUT_MS);

        synchronized (ep.subLock) {
            ep.pendingSubscribers--;
            if (wr == ack.length && REGISTRY.isEndpointActive(ep)) {
                ep.subscribers.add(new UeventSubscriber(clientFd));
                return true;
            }
        }
        return false;
    }

    private static void handleStatus(Context ctx, InstanceEndpoint ep, int clientFd) {
        UsbBridgeClient client = UsbBridgeClient.getInstance();
        if (REGISTRY.isEndpointActive(ep) && PrefsStore.isUsbBridgeEnabled(ctx)) {
            client.listDevicesBlocking(ctx, 1_500L);
        }
        UsbBridgeClient.StatusSnapshot snap = client.getStatusSnapshot(ctx);
        byte[] payload = UsbServerLogic.formatStatusPayload(
            snap.state.name().toLowerCase(Locale.ROOT),
            snap.enabledInOronix,
            snap.installed,
            snap.signatureValid,
            snap.bound,
            snap.protocolVersion,
            snap.statusFlags,
            snap.devices.size());
        byte[] resp = UsbServerLogic.encodeResponse(0, 0, payload);
        sendPacket(clientFd, resp, -1);
    }

    private static void sendPacket(int clientFd, byte[] resp, int fdToSend) {
        PtyBridge.sendUnixPacketWithFd(
            clientFd, resp, 0, resp.length, fdToSend, UsbServerLogic.VUSB_CTL_TIMEOUT_MS);
    }

    private static int mapUnavailableStateToErrno(UsbBridgeClient.CompanionState state) {
        switch (state) {
            case SIGNATURE_MISMATCH:
                return UsbServerLogic.NEG_EPERM;
            case CONNECTING:
                return UsbServerLogic.NEG_EAGAIN;
            case NOT_INSTALLED:
            case DISABLED_IN_ORONIX:
            case COMPANION_POLICY_OFF:
            default:
                return UsbServerLogic.NEG_EACCES;
        }
    }

    private static String permResultHint(int permRes) {
        switch (permRes) {
            case UsbBridgeLogic.PERM_PROMPT_SHOWN:
                return "permission prompt timed out";
            case UsbBridgeLogic.PERM_DENIED_OR_DISABLED:
                return "permission denied or disabled";
            case UsbBridgeLogic.PERM_NO_DEVICE:
                return "usb device not found";
            case UsbBridgeLogic.PERM_SECURITY_ERROR:
                return "companion security verification failed";
            default:
                return "permission request failed";
        }
    }

    private static void syncAllEndpointsNow(List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        for (InstanceEndpoint ep : REGISTRY.snapshotActive()) {
            syncEndpointNow(ep, devices);
        }
        if (updateCachedDeviceCounts(devices)) notifyStatusListeners();
    }

    private static void syncEndpointNow(
            InstanceEndpoint ep, List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        if (ep == null || !REGISTRY.isEndpointActive(ep)) return;
        List<UsbBridgeLogic.UsbDeviceInfo> next = (devices != null && !devices.isEmpty())
            ? new ArrayList<>(devices) : Collections.emptyList();
        synchronized (ep.vfsLock) {
            if (!REGISTRY.isEndpointActive(ep)) return;
            UsbVfsManager.sync(ep.vusbDir, ep.udevDataDir, ep.sysDevCharDir, next);
            List<UsbServerLogic.UeventEvent> events =
                UsbServerLogic.diffDevicesForUevent(ep.lastSyncedDevices, next);
            ep.lastSyncedDevices = next;
            if (!events.isEmpty()) {
                broadcastUevents(ep, events);
            }
        }
    }

    private static void broadcastUevents(
            InstanceEndpoint ep, List<UsbServerLogic.UeventEvent> events) {
        if (ep == null || events == null || events.isEmpty()) return;
        List<UeventSubscriber> subs;
        synchronized (ep.subLock) {
            if (ep.subscribers.isEmpty()) return;
            subs = new ArrayList<>(ep.subscribers);
        }

        List<byte[]> frames = new ArrayList<>(events.size());
        for (UsbServerLogic.UeventEvent ev : events) {
            long seq = ueventSeq.incrementAndGet();
            frames.add(UsbServerLogic.encodeKernelUevent(ev.action, ev.device, seq));
        }

        List<UeventSubscriber> toEvict = null;
        for (UeventSubscriber sub : subs) {
            boolean evict = false;
            for (byte[] frame : frames) {
                int rc;
                synchronized (sub) {
                    if (sub.closed) {
                        evict = true;
                        break;
                    }
                    rc = PtyBridge.sendUnixPacketNoWait(sub.fd, frame, 0, frame.length);
                    if (rc >= 0) {
                        sub.consecutiveEagain = 0;
                    } else if (rc == UsbServerLogic.NEG_EAGAIN) {
                        sub.consecutiveEagain++;
                        if (sub.consecutiveEagain >= UsbServerLogic.MAX_UEVENT_CONSECUTIVE_EAGAIN) {
                            evict = true;
                            break;
                        }
                    } else if (UsbServerLogic.isFatalSubscriberSendError(rc)) {
                        evict = true;
                        break;
                    }
                }
            }
            if (evict) {
                if (toEvict == null) toEvict = new ArrayList<>();
                toEvict.add(sub);
            }
        }

        if (toEvict != null) {
            synchronized (ep.subLock) {
                ep.subscribers.removeAll(toEvict);
            }
            for (UeventSubscriber dead : toEvict) {
                closeSubscriber(dead);
            }
        }
    }

    private static void closeAllSubscribers(InstanceEndpoint ep) {
        if (ep == null) return;
        List<UeventSubscriber> subs;
        synchronized (ep.subLock) {
            if (ep.subscribers.isEmpty()) return;
            subs = new ArrayList<>(ep.subscribers);
            ep.subscribers.clear();
        }
        for (UeventSubscriber sub : subs) {
            closeSubscriber(sub);
        }
    }

    private static void closeSubscriber(UeventSubscriber sub) {
        if (sub == null) return;
        synchronized (sub) {
            if (sub.closed) return;
            sub.closed = true;
            PtyBridge.closeFd(sub.fd);
        }
    }

    private static void clearCountsIfIdle() {
        synchronized (REGISTRY) {
            if (REGISTRY.activeCount() == 0) {
                cachedAuthorizedCount = 0;
                cachedDeviceCount = 0;
            }
        }
    }

    private static boolean updateCachedDeviceCounts(List<UsbBridgeLogic.UsbDeviceInfo> devices) {
        int auth = UsbServerLogic.countAuthorizedDevices(devices);
        int total = devices.size();
        synchronized (REGISTRY) {
            if (REGISTRY.activeCount() == 0) return false;
            if (auth == cachedAuthorizedCount && total == cachedDeviceCount) return false;
            cachedAuthorizedCount = auth;
            cachedDeviceCount = total;
            return true;
        }
    }

    private static void notifyStatusListeners() {
        for (StatusListener l : statusListeners) {
            try {
                l.onUsbServerStatusChanged();
            } catch (Throwable ignored) {}
        }
    }
}
