package today.honkai.oronix.platform;

import static today.honkai.oronix.platform.SessionSubsystems.TAG;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.SessionSubsystems.RuntimePaths;
import today.honkai.oronix.platform.SessionSubsystems.SessionResources;
import today.honkai.oronix.usb.UsbToolsLogic;

/** Instance publication, stop and mutation coordination, launch waiters and global transitions. */
public final class SessionManager {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static final class InstancePathSpec {
        final String instanceId;
        final String rtDirPath;
        final String rootfsPath;

        InstancePathSpec(String instanceId, String rtDirPath, String rootfsPath) {
            this.instanceId = instanceId;
            this.rtDirPath = rtDirPath;
            this.rootfsPath = rootfsPath;
        }
    }

    public static final class LaunchParams {
        public final String instanceId;
        public final String rootfs;
        public final File rtDir;
        public final String[] binds;
        public final String shell;
        public final boolean fakeRoot;
        public final String username;

        LaunchParams(String instanceId, String rootfs, File rtDir, String[] binds,
                     String shell, boolean fakeRoot, String username) {
            this.instanceId = instanceId;
            this.rootfs = rootfs;
            this.rtDir = rtDir;
            this.binds = binds;
            this.shell = shell;
            this.fakeRoot = fakeRoot;
            this.username = username;
        }
    }

    public static final class InstanceSession {
        final String id;
        final String label;
        final String rootfs;
        final String shell;
        final boolean fakeRoot;
        final String username;
        final String[] binds;
        final SessionResources resources;
        volatile boolean closed;

        private InstanceSession(Instance inst, SessionResources resources) {
            this.id = inst.id;
            this.label = inst.name;
            this.rootfs = inst.rootfsPath;
            this.shell = inst.shell;
            this.fakeRoot = inst.fakeRoot;
            this.username = inst.effectiveUsername();
            this.binds = resources.binds();
            this.resources = resources;
        }

        void ensureXwaylandReady(long timeoutMs) {
            if (!closed && resources.xwayland() != null) resources.xwayland().ensureReady(timeoutMs);
        }

        void ensureRuntimeHealthy(Context ctx, long xwlTimeoutMs) {
            if (!closed && ctx != null) resources.ensureRuntimeHealthy(ctx.getApplicationContext(), xwlTimeoutMs);
        }
    }

    private static final InstanceLifecycleState<InstanceSession> SESSIONS = new InstanceLifecycleState<>();
    private static final Object RUNTIME_FS_LOCK = new Object();
    private static final Map<String, Integer> ACTIVE_RUNTIME_IDS = new HashMap<>();
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<String, List<Consumer<String>>> PENDING_TERMS = new LinkedHashMap<>();
    private static final Map<String, List<Consumer<Boolean>>> PENDING_STARTS = new LinkedHashMap<>();
    private static final Object VTTY_EXEC_LOCK = new Object();
    private static ExecutorService vttyExec;

    private SessionManager() {}

    public static void addStateListener(Runnable r) { if (r != null) STATE_LISTENERS.addIfAbsent(r); }
    public static void removeStateListener(Runnable r) { if (r != null) STATE_LISTENERS.remove(r); }

    public static void notifyStateChanged() {
        for (Runnable r : STATE_LISTENERS) {
            MAIN.post(() -> { try { r.run(); } catch (Throwable ignored) {} });
        }
    }

    public static boolean isRunning(String instanceId) {
        return getRunningSession(instanceId) != null;
    }

    public static int runningCount() { return SESSIONS.runningCount(); }

    public static InstanceSession getRunningSession(String instanceId) {
        return SESSIONS.getRunningSession(instanceId);
    }

    public static List<String> snapshotRunningLabels() {
        List<String> labels = new ArrayList<>();
        for (InstanceSession s : SESSIONS.snapshotRunning()) labels.add(s.label);
        return labels;
    }

    public static String soleRunningInstanceId() {
        List<InstanceSession> running = SESSIONS.snapshotRunning();
        return running.size() == 1 ? running.get(0).id : "";
    }

    public static LaunchParams getLaunchParams(String instanceId) {
        InstanceSession s = getRunningSession(instanceId);
        return s == null ? null : new LaunchParams(
            s.id, s.rootfs, s.resources.rtDir(), s.binds.clone(), s.shell, s.fakeRoot, s.username);
    }

    public static String[] sessionBinds(String instanceId) {
        InstanceSession s = getRunningSession(instanceId);
        return s != null ? s.binds.clone() : null;
    }

    public static File sessionRtDir(String instanceId) {
        InstanceSession s = getRunningSession(instanceId);
        return s != null ? s.resources.rtDir() : null;
    }

    public static boolean isInstanceUsbActive(String instanceId) {
        InstanceSession s = getRunningSession(instanceId);
        return s != null && s.resources.isUsbActive();
    }

    public static boolean isInstanceApiActive(String instanceId) {
        InstanceSession s = getRunningSession(instanceId);
        return s != null && s.resources.isApiActive();
    }

    static String vttyInstanceForPid(int pid) {
        if (pid <= 0) return "";
        for (InstanceSession s : SESSIONS.snapshotRunning()) {
            VttySupervisor v = s.resources.vtty();
            if (v != null && v.activePid() == pid) return s.id;
        }
        return "";
    }

    static int[] activeVttyPids() {
        List<Integer> pids = new ArrayList<>();
        for (InstanceSession s : SESSIONS.snapshotRunning()) {
            VttySupervisor v = s.resources.vtty();
            int p = v != null ? v.activePid() : -1;
            if (p > 0) pids.add(p);
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    static Set<String> activeToolsDirNames(Function<SessionResources, String> dirName) {
        Set<String> names = new HashSet<>();
        for (InstanceSession s : SESSIONS.snapshotRunning()) {
            if (s.closed) continue;
            String name = dirName.apply(s.resources);
            if (name != null) names.add(name);
        }
        return names;
    }

    private static ExecutorService getVttyExec() {
        synchronized (VTTY_EXEC_LOCK) {
            if (vttyExec == null || vttyExec.isShutdown()) {
                vttyExec = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "Oronix-VttyLifecycle");
                    t.setDaemon(true);
                    return t;
                });
            }
            return vttyExec;
        }
    }

    /**
     * Pauses all active {@link VttySupervisor} daemons serially when global USB Bridge is disabled
     * (via notification kill-switch or Global Settings toggle), keeping each session's single
     * {@link VttySupervisor} reusable if USB Bridge is toggled back ON while the instance runs.
     */
    public static void onUsbBridgeDisabled() {
        List<VttySupervisor> toStop = new ArrayList<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.snapshotRunning()) {
                VttySupervisor vtty = s.resources.vtty();
                if (!s.closed && vtty != null) {
                    vtty.markStopping();
                    toStop.add(vtty);
                }
            }
        }
        if (toStop.isEmpty()) return;
        Runnable stopTask = () -> {
            for (VttySupervisor v : toStop) {
                try {
                    v.stop();
                } catch (Throwable ignored) {}
            }
        };
        ExecutorService exec = getVttyExec();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            exec.execute(stopTask);
        } else {
            try {
                exec.submit(stopTask).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Serially restarts each running session's persistent {@link VttySupervisor} when the global
     * USB Bridge switch is turned back ON and per-instance USB remains enabled.
     */
    public static void onUsbBridgeReenabled(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        if (!PrefsStore.isUsbBridgeEnabled(app)) return;
        List<InstanceSession> candidates = new ArrayList<>();
        for (InstanceSession s : SESSIONS.snapshotRunning()) {
            if (!s.closed && s.resources.isUsbActive() && s.resources.vtty() != null) {
                candidates.add(s);
            }
        }
        if (candidates.isEmpty()) return;
        getVttyExec().execute(() -> {
            for (InstanceSession s : candidates) {
                if (s.closed || !PrefsStore.isUsbBridgeEnabled(app)) break;
                Instance inst = InstanceStore.find(app, s.id);
                if (inst == null || !UsbToolsLogic.isUsbEffectivelyEnabled(true, inst.usbBridgeEnabled)) {
                    continue;
                }
                try {
                    s.resources.vtty().restartIfAllowed(1000L);
                } catch (Throwable ignored) {}
            }
        });
    }

    static String xwaylandInstanceForPid(int pid) {
        if (pid <= 0) return "";
        for (InstanceSession s : SESSIONS.snapshotRunning()) {
            if (s.resources.xwayland() != null && s.resources.xwayland().activePid() == pid) return s.id;
        }
        return "";
    }

    static int[] activeXwaylandPids() {
        List<Integer> pids = new ArrayList<>();
        for (InstanceSession s : SESSIONS.snapshotRunning()) {
            int p = s.resources.xwayland() != null ? s.resources.xwayland().activePid() : -1;
            if (p > 0) pids.add(p);
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    static List<InstancePathSpec> snapshotPathSpecs() {
        List<InstancePathSpec> out = new ArrayList<>();
        for (InstanceSession s : SESSIONS.snapshotRunning()) {
            File rtDir = s.resources.rtDir();
            out.add(new InstancePathSpec(s.id, rtDir != null ? rtDir.getAbsolutePath() : null, s.rootfs));
        }
        return out;
    }

    public static List<String> xwaylandSocketPathsForInstance(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return Collections.emptyList();
        InstanceSession s = getRunningSession(instanceId);
        if (s == null || s.resources.xwayland() == null) return Collections.emptyList();
        String path = s.resources.xwayland().socketPath();
        return path == null ? Collections.emptyList() : Collections.singletonList(path);
    }

    /* ---------------- Pending Start / Terminal Waiters ---------------- */

    public static void addPendingTerm(String instId, Consumer<String> onUrl) {
        synchronized (PENDING_TERMS) {
            PENDING_TERMS.computeIfAbsent(instId, k -> new ArrayList<>()).add(onUrl);
        }
    }

    static boolean hasPendingTerms(String instId) {
        synchronized (PENDING_TERMS) {
            return PENDING_TERMS.containsKey(instId);
        }
    }

    static void flushPendingTerms(String instId, String url) {
        List<Consumer<String>> cbs;
        synchronized (PENDING_TERMS) {
            cbs = PENDING_TERMS.remove(instId);
        }
        if (cbs == null) return;
        for (Consumer<String> cb : cbs) MAIN.post(() -> cb.accept(url));
    }

    public static void addPendingStart(String instId, Consumer<Boolean> onReady) {
        synchronized (PENDING_STARTS) {
            PENDING_STARTS.computeIfAbsent(instId, k -> new ArrayList<>()).add(onReady);
        }
    }

    static void flushPendingStarts(String instId, boolean ok) {
        List<Consumer<Boolean>> cbs;
        synchronized (PENDING_STARTS) {
            cbs = PENDING_STARTS.remove(instId);
        }
        if (cbs == null) return;
        for (Consumer<Boolean> cb : cbs) MAIN.post(() -> cb.accept(ok));
    }

    /* ---------------- Runtime IPC Directory Management & Probes ---------------- */

    /** Protects all runtime directories from pruning, including during startup and rollback. */
    static final class RuntimeIdLease implements AutoCloseable {
        final String name;

        RuntimeIdLease(String id) {
            name = shortRuntimeId(id);
            synchronized (RUNTIME_FS_LOCK) {
                ACTIVE_RUNTIME_IDS.merge(name, 1, Integer::sum);
            }
        }

        @Override public void close() {
            synchronized (RUNTIME_FS_LOCK) {
                ACTIVE_RUNTIME_IDS.computeIfPresent(name, (key, count) -> count <= 1 ? null : count - 1);
            }
        }
    }

    private static String shortRuntimeId(String instId) {
        String raw = instId != null ? instId : "";
        String safe = InstanceStore.sanitizeId(raw);
        if (!safe.isEmpty() && safe.length() <= 20 && safe.equals(raw)) {
            return safe;
        }
        String hex = shortSha256Hex(raw, 8);
        if (safe.isEmpty()) return "i" + hex;
        int keep = Math.min(safe.length(), 11);
        while (keep > 0 && safe.charAt(keep - 1) == '-') keep--;
        return keep > 0 ? (safe.substring(0, keep) + "-" + hex) : ("i" + hex);
    }

    private static String shortSha256Hex(String input, int chars) {
        String full = PosixFs.sha256Hex(input.getBytes(StandardCharsets.UTF_8));
        if (!full.isEmpty()) return full.length() > chars ? full.substring(0, chars) : full;
        String h = Integer.toHexString(input.hashCode());
        return h.length() > chars ? h.substring(0, chars) : h;
    }

    /**
     * Removes legacy {@code cache/{wl,rt,in}} directories and stale {@code no_backup/{rt,in,wl}}
     * remnants from prior crashed processes without touching any active or starting sessions.
     */
    public static void cleanupStaleRuntimeDirsAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> cleanupStaleRuntimeDirs(app), "OronixRtCleanup");
        t.setDaemon(true);
        t.start();
    }

    static void cleanupStaleRuntimeDirs(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (RUNTIME_FS_LOCK) {
            /* Legacy cache/{wl,rt,in} are never used by active sessions and are always safe to prune. */
            File cacheDir = app.getCacheDir();
            if (cacheDir != null) {
                for (String sub : new String[]{ "wl", "rt", "in" }) {
                    File legacy = new File(cacheDir, sub);
                    if (PosixFs.existsLstat(legacy)) {
                        PosixFs.deleteRecursive(legacy);
                    }
                }
                try {
                    new File(cacheDir, "cast-web-remote.json").delete();
                    new File(cacheDir, "cast-web-remote.etag").delete();
                } catch (Throwable ignored) {}
            }
            try {
                File filesDir = app.getFilesDir();
                if (filesDir != null) {
                    for (String sub : new String[]{ "cast-web", "aquicast" }) {
                        File legacy = new File(filesDir, sub);
                        if (PosixFs.existsLstat(legacy)) {
                            PosixFs.deleteRecursive(legacy);
                        }
                    }
                }
                PrefsStore.pruneLegacyCastPrefs(app);
            } catch (Throwable ignored) {}
            // All per-instance runtime directories share the lease name, including during startup.
            Set<String> activeIds = new HashSet<>(ACTIVE_RUNTIME_IDS.keySet());
            for (InstanceSession s : SESSIONS.snapshotRunning()) activeIds.add(s.resources.runtimeId());
            RuntimePaths paths = new RuntimePaths(app);
            for (File root : paths.instanceRoots()) pruneInactiveChildren(root, activeIds);
            if (activeIds.isEmpty() && SessionSubsystems.canPruneWaylandDir()) {
                File wl = paths.waylandDir();
                File[] kids = (wl.isDirectory() && !PosixFs.isSymlink(wl)) ? wl.listFiles() : null;
                if (kids != null) {
                    for (File k : kids) PosixFs.deleteRecursive(k);
                }
            }
        }
    }

    private static void pruneInactiveChildren(File root, Set<String> activeIds) {
        if (root == null || !root.isDirectory() || PosixFs.isSymlink(root)) return;
        File[] kids = root.listFiles();
        if (kids == null) return;
        for (File child : kids) {
            if (!activeIds.contains(child.getName())) {
                PosixFs.deleteRecursive(child);
            }
        }
    }

    static boolean isWaylandSocketPresent(Context ctx) {
        return ctx != null && SessionSubsystems.isWaylandSocketPresent(ctx);
    }

    static DiagnosticsLogic.RuntimeProbe probeInstanceRuntime(String instId) {
        InstanceSession sess = getRunningSession(instId);
        return sess == null ? null : sess.resources.probeRuntime();
    }

    /**
     * Synchronizes {@code <rtDir>/usb-sdl-hid} across all currently running instances so toggling
     * SDL HID via libusb (or triggering the USB kill-switch) takes effect immediately for newly
     * launched games and emulators without disturbing existing processes.
     */
    public static void syncUsbSdlHidMarkerAll(Context ctx) {
        boolean want = SessionSubsystems.wantUsbSdlHid(ctx);
        for (InstanceSession sess : SESSIONS.snapshotRunning()) {
            if (!sess.closed) sess.resources.syncUsbSdlHidMarker(want);
        }
    }

    /* ---------------- Instance Session Lifecycle ---------------- */

    public static InstanceSession startInstance(Context ctx, Instance inst, BooleanSupplier canCommit) {
        synchronized (SESSIONS) {
            if (!canCommit.getAsBoolean()) return null;
            InstanceLifecycleState.Start<InstanceSession> start = SESSIONS.beginStart(inst.id);
            if (start == null) return null;
            if (start.existing != null) return start.existing;
        }
        SessionResources resources = null;
        InstanceSession sess;
        try {
            // A queued launch may have looked up its instance just before a completed delete.
            if (InstanceStore.find(ctx, inst.id) == null) throw new InterruptedException("Instance deleted");
            RuntimeIdLease idLease = new RuntimeIdLease(inst.id);
            resources = new SessionResources(inst, idLease.name, idLease);
            resources.open(ctx, inst,
                () -> activeToolsDirNames(SessionResources::usbToolsDirName),
                () -> activeToolsDirNames(SessionResources::apiToolsDirName));
            final InstanceSession created = new InstanceSession(inst, resources);
            sess = created;
            if (!resources.startAndCommit(ctx, created.label, SESSIONS,
                    () -> canCommit.getAsBoolean() && SESSIONS.commitStart(inst.id, created))) {
                throw new InterruptedException("Instance start cancelled");
            }
        } catch (Throwable t) {
            try {
                if (resources != null) resources.close();
            } catch (Throwable failure) {
                SESSIONS.failCleanup(inst.id, null, failure);
                Log.e(TAG, "Failed to roll back instance " + inst.id, failure);
            } finally {
                SESSIONS.abortStart(inst.id);
                notifyStateChanged();
            }
            if (t instanceof InterruptedException) {
                Log.i(TAG, "Aborted starting instance " + inst.id);
            } else {
                Log.e(TAG, "Failed to start instance " + inst.id, t);
                AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                    "Instance start failed: " + t.getMessage());
            }
            return null;
        }
        notifyStateChanged();
        return sess;
    }

    public static boolean stopInstance(String instId) {
        InstanceSession sess = SESSIONS.beginStop(instId);
        if (sess == null) return false;
        stopSession(sess);
        notifyStateChanged();
        return true;
    }

    public static void stopAll() {
        for (InstanceSession sess : SESSIONS.beginStopAll()) stopSession(sess);
        notifyStateChanged();
    }

    public static List<InstanceSession> detachAllForDestroy(BooleanSupplier onDestroyUnderLock) {
        return SESSIONS.detachAllForDestroy(onDestroyUnderLock);
    }

    @FunctionalInterface
    public interface InstanceMutation { void run() throws IOException; }

    public static void runExclusiveInstanceMutation(Context app, String id, Runnable triggerStop,
                                                     long timeoutMs, InstanceMutation mutation)
            throws InterruptedException, IOException {
        if (!SESSIONS.awaitStoppedAndBeginMutation(id, triggerStop, timeoutMs)) {
            throw new IOException(I18n.t(S.inst_busy));
        }
        try {
            if (InstanceStore.find(app, id) == null) throw new IOException(I18n.t(S.svc_err_inst_not_found, id));
            mutation.run();
        } finally {
            SESSIONS.endMutation(id);
        }
    }

    public static void flushPendingStartFailed(String instId) {
        flushPendingStarts(instId, false);
        flushPendingTerms(instId, null);
    }

    public static void startAndFlushWaiters(Context ctx, String instId, BooleanSupplier isActive,
                                     Function<Instance, InstanceSession> starter) {
        if (!isActive.getAsBoolean()) {
            flushPendingStartFailed(instId);
            return;
        }
        Instance inst = InstanceStore.find(ctx, instId);
        if (inst == null) {
            flushPendingStartFailed(instId);
            return;
        }
        InstanceSession sess = starter.apply(inst);
        if (sess != null && isActive.getAsBoolean() && getRunningSession(instId) == sess) {
            flushPendingStarts(instId, true);
            String url = hasPendingTerms(instId) ? TerminalSessionManager.ensureSharedTerminal(ctx, sess) : null;
            flushPendingTerms(instId, url);
        } else {
            flushPendingStartFailed(instId);
        }
    }

    /** Queue behind the last in-flight launch so it cannot spawn after cleanup. */
    public static void closeLeftoverAsync(List<InstanceSession> leftover, ExecutorService worker) {
        if (leftover.isEmpty()) return;
        worker.execute(() -> {
            for (InstanceSession sess : leftover) stopSession(sess);
            notifyStateChanged();
        });
    }

    private static void stopSession(InstanceSession sess) {
        try {
            closeSessionResources(sess);
        } catch (Throwable t) {
            SESSIONS.failCleanup(sess.id, sess, t);
            Log.e(TAG, "Failed to close instance " + sess.id, t);
            return;
        } finally {
            SESSIONS.finishStop(sess.id, sess);
        }
        AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + sess.label);
    }

    private static void closeSessionResources(InstanceSession sess) {
        sess.closed = true;
        try (SessionResources resources = sess.resources;
             SessionResourceStack clients = new SessionResourceStack()) {
            clients.pushCleanup(() -> AppProcessRunner.stopAllForInstance(sess.id));
            clients.pushCleanup(() -> TerminalSessionManager.closeInstanceTerminals(sess.id));
        }
    }

    /**
     * Marks active {@code xwayland-satellite} processes as intentionally stopped before
     * {@code WaylandServer} tears down client sockets during a compositor restart, preventing
     * benign {@code BrokenPipe} ({@code code=101}) exits from logging false-alarm warnings or
     * incrementing crash backoff.
     *
     * <p>Lock order: invoked under {@code WaylandServer.class}; acquires {@code SESSIONS} briefly
     * (snapshot only, released before iterating), then {@code XwaylandSupervisor.lock} ->
     * {@code ReliabilityMonitor.USER_KILL_LOCK}. None of those locks ever acquire
     * {@code WaylandServer.class}.
     */
    public static void onBeforeWaylandRestart() {
        for (InstanceSession sess : SESSIONS.snapshotRunning()) {
            if (!sess.closed) sess.resources.onBeforeWaylandRestart();
        }
    }

    public static void onWaylandRestarted() {
        List<InstanceSession> toRespawn = new ArrayList<>();
        SessionSubsystems.WaylandRestartSnapshot snap = new SessionSubsystems.WaylandRestartSnapshot();
        for (InstanceSession sess : SESSIONS.snapshotRunning()) {
            if (!sess.closed && sess.resources.prepareWaylandRestart(snap)) toRespawn.add(sess);
        }
        long waylandGen = snap.generation;
        if (toRespawn.isEmpty()) {
            notifyStateChanged();
            return;
        }
        Thread t = new Thread(() -> {
            for (InstanceSession sess : toRespawn) {
                if (sess.closed) continue;
                try {
                    sess.resources.xwayland().respawnAfterWaylandRestart(1500, waylandGen);
                } catch (Throwable e) {
                    Log.w(TAG, "Failed to respawn Xwayland after Wayland restart for " + sess.id, e);
                    AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "xwayland",
                        "Failed to respawn Xwayland after Wayland restart: " + e.getMessage());
                }
            }
            notifyStateChanged();
        }, "RespawnXwayland");
        t.setDaemon(true);
        t.start();
        notifyStateChanged();
    }
}
