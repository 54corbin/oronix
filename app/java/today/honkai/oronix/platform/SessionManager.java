package today.honkai.oronix.platform;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiServer;
import today.honkai.oronix.api.ApiToolsExtractor;
import today.honkai.oronix.api.ApiToolsLogic;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GuestGpuStore;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.usb.UsbServer;
import today.honkai.oronix.usb.UsbStorageLogic;
import today.honkai.oronix.usb.UsbStorageManager;
import today.honkai.oronix.usb.UsbToolsExtractor;
import today.honkai.oronix.usb.UsbToolsLogic;

/**
 * Per-instance runtime session registry, shared Wayland/Pulse/Gamepad/USB/API/Portal/Xwayland
 * lifecycle, pending start/terminal waiter coordination, and teardown cleanup.
 */
public final class SessionManager {
    private static final String TAG = "Oronix";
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
        final String runtimeId;
        final File rtDir;
        final File vinputDir;
        final File vusbDir;
        final File usbToolsDir;
        final File vttyDir;
        final File usbStorageDir;
        final File vapiDir;
        final File apiToolsDir;
        final boolean waylandAcquired;
        final boolean pulseAcquired;
        final boolean gamepadAcquired;
        final boolean gamepadRegistered;
        final boolean usbAcquired;
        final boolean usbRegistered;
        final boolean usbStorageRegistered;
        final boolean apiAcquired;
        final boolean apiRegistered;
        final PortalBridge.Session portal;
        final XwaylandSupervisor xwayland;
        final VttySupervisor vtty;
        volatile boolean closed;

        InstanceSession(Instance inst, String[] binds, String runtimeId, File rtDir,
                        File vinputDir, File vusbDir, File usbToolsDir, File vttyDir,
                        File usbStorageDir, File vapiDir, File apiToolsDir,
                        boolean waylandAcquired, boolean pulseAcquired,
                        boolean gamepadAcquired, boolean gamepadRegistered,
                        boolean usbAcquired, boolean usbRegistered,
                        boolean usbStorageRegistered,
                        boolean apiAcquired, boolean apiRegistered,
                        PortalBridge.Session portal, XwaylandSupervisor xwayland,
                        VttySupervisor vtty) {
            this.id = inst.id;
            this.label = inst.name;
            this.rootfs = inst.rootfsPath;
            this.shell = inst.shell;
            this.fakeRoot = inst.fakeRoot;
            this.username = inst.effectiveUsername();
            this.binds = binds;
            this.runtimeId = runtimeId;
            this.rtDir = rtDir;
            this.vinputDir = vinputDir;
            this.vusbDir = vusbDir;
            this.usbToolsDir = usbToolsDir;
            this.vttyDir = vttyDir;
            this.usbStorageDir = usbStorageDir;
            this.vapiDir = vapiDir;
            this.apiToolsDir = apiToolsDir;
            this.waylandAcquired = waylandAcquired;
            this.pulseAcquired = pulseAcquired;
            this.gamepadAcquired = gamepadAcquired;
            this.gamepadRegistered = gamepadRegistered;
            this.usbAcquired = usbAcquired;
            this.usbRegistered = usbRegistered;
            this.usbStorageRegistered = usbStorageRegistered;
            this.apiAcquired = apiAcquired;
            this.apiRegistered = apiRegistered;
            this.portal = portal;
            this.xwayland = xwayland;
            this.vtty = vtty;
        }

        void ensureXwaylandReady(long timeoutMs) {
            if (!closed && xwayland != null) {
                xwayland.ensureReady(timeoutMs);
            }
        }

        /**
         * Lightweight pre-spawn health check and self-healing for host Wayland socket,
         * per-instance {@code rtDir} / dmabuf / vgbm markers, and {@code xwayland-satellite}.
         */
        void ensureRuntimeHealthy(Context ctx, long xwlTimeoutMs) {
            if (closed || ctx == null) return;
            Context appCtx = ctx.getApplicationContext();
            boolean restartedWayland = false;
            if (waylandAcquired) {
                String sockPath = WaylandServer.socketPath();
                File sockFile = (sockPath != null && !sockPath.isEmpty())
                    ? new File(sockPath) : waylandSocketFile(appCtx);
                if (!WaylandServer.isRunning() || !isUnixSocketPresent(sockFile)) {
                    restartedWayland = WaylandServer.restartIfUnhealthy(appCtx, id);
                }
            }
            if (rtDir != null) {
                boolean rtWasMissing = !rtDir.isDirectory() || PosixFs.isSymlink(rtDir);
                if (rtWasMissing) {
                    Log.w(TAG, "Runtime dir missing on host for " + id + " (" + rtDir + "); recreating");
                    AppLogStore.append(id, AppLogStore.CAT_EVENT, "instance",
                        "Runtime dir missing on host; recreating");
                    ensurePrivateRuntimeDir(rtDir);
                } else {
                    try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
                }
                boolean gpuAvail = waylandAcquired && WaylandServer.isGpuAvailable();
                boolean needsSync = gpuAvail && WaylandServer.needsGuestPresentSync();
                boolean hasDmaheap = gpuAvail && WaylandServer.hasDmaheapImport();
                boolean needSyncMarkers = rtWasMissing || restartedWayland
                    || (gpuAvail && !new File(rtDir, GuestConfigLogic.WL_DMABUF_MARKER).isFile())
                    || (needsSync && !new File(rtDir, GuestConfigLogic.WL_DMABUF_NOSYNC_MARKER).isFile())
                    || (hasDmaheap && !new File(rtDir, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).isFile());
                if (needSyncMarkers) {
                    syncDmabufMarker(rtDir, gpuAvail, needsSync, hasDmaheap);
                }
                if (waylandAcquired && (rtWasMissing
                        || !new File(new File(rtDir, "bin"), GuestConfigLogic.VGBM_WRAPPER_NAME).isFile())) {
                    syncVgbmWrapper(rtDir, true);
                }
                boolean wantUsbSdlHid = usbRegistered
                    && PrefsStore.isUsbBridgeEnabled(appCtx)
                    && PrefsStore.isUsbSdlHidLibusbEnabled(appCtx)
                    && UsbServer.isRunning();
                boolean hasUsbSdlHid = new File(rtDir, GuestConfigLogic.USB_SDL_HID_MARKER).isFile();
                if (rtWasMissing || wantUsbSdlHid != hasUsbSdlHid) {
                    syncUsbSdlHidMarker(rtDir, wantUsbSdlHid);
                }
            }
            if (xwlTimeoutMs >= 0L) {
                ensureXwaylandReady(xwlTimeoutMs);
            }
        }
    }

    private static final Map<String, InstanceSession> SESSIONS = new LinkedHashMap<>();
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
        synchronized (SESSIONS) { return SESSIONS.containsKey(instanceId); }
    }

    public static int runningCount() {
        synchronized (SESSIONS) { return SESSIONS.size(); }
    }

    public static InstanceSession getSession(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) { return SESSIONS.get(instanceId); }
    }

    public static InstanceSession getRunningSession(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return (s != null && !s.closed) ? s : null;
        }
    }

    public static List<String> snapshotRunningLabels() {
        synchronized (SESSIONS) {
            List<String> labels = new ArrayList<>(SESSIONS.size());
            for (InstanceSession s : SESSIONS.values()) labels.add(s.label);
            return labels;
        }
    }

    public static String soleRunningInstanceId() {
        synchronized (SESSIONS) {
            return SESSIONS.size() == 1 ? SESSIONS.keySet().iterator().next() : "";
        }
    }

    public static List<String> snapshotRunningInstanceIds() {
        synchronized (SESSIONS) {
            return new ArrayList<>(SESSIONS.keySet());
        }
    }

    public static LaunchParams getLaunchParams(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            if (s == null || s.closed) return null;
            return new LaunchParams(
                s.id, s.rootfs, s.rtDir, s.binds != null ? s.binds.clone() : new String[0],
                s.shell, s.fakeRoot, s.username);
        }
    }

    public static String[] sessionBinds(String instanceId) {
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null ? s.binds.clone() : null;
        }
    }

    public static File sessionRtDir(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null ? s.rtDir : null;
        }
    }

    public static boolean isInstanceUsbActive(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return false;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null && !s.closed && s.usbRegistered;
        }
    }

    public static boolean isInstanceApiActive(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return false;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null && !s.closed && s.apiRegistered;
        }
    }

    static String vttyInstanceForPid(int pid) {
        if (pid <= 0) return "";
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                VttySupervisor v = s.vtty;
                if (v != null && v.activePid() == pid) return s.id;
            }
        }
        return "";
    }

    static int[] activeVttyPids() {
        List<Integer> pids = new ArrayList<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                VttySupervisor v = s.vtty;
                int p = v != null ? v.activePid() : -1;
                if (p > 0) pids.add(p);
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    private static Set<String> activeUsbToolsDirNames() {
        Set<String> names = new HashSet<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                if (s != null && !s.closed && s.usbToolsDir != null) {
                    names.add(s.usbToolsDir.getName());
                }
            }
        }
        return names;
    }

    private static Set<String> activeApiToolsDirNames() {
        Set<String> names = new HashSet<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                if (s != null && !s.closed && s.apiToolsDir != null) {
                    names.add(s.apiToolsDir.getName());
                }
            }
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
            for (InstanceSession s : SESSIONS.values()) {
                if (s != null && !s.closed && s.vtty != null) {
                    s.vtty.markStopping();
                    toStop.add(s.vtty);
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
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                if (s != null && !s.closed && s.usbRegistered && s.vtty != null) {
                    candidates.add(s);
                }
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
                    s.vtty.restartIfAllowed(1000L);
                } catch (Throwable ignored) {}
            }
        });
    }

    static String xwaylandInstanceForPid(int pid) {
        if (pid <= 0) return "";
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                if (s.xwayland != null && s.xwayland.activePid() == pid) return s.id;
            }
        }
        return "";
    }

    static int[] activeXwaylandPids() {
        List<Integer> pids = new ArrayList<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                int p = s.xwayland != null ? s.xwayland.activePid() : -1;
                if (p > 0) pids.add(p);
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    static List<InstancePathSpec> snapshotPathSpecs() {
        List<InstancePathSpec> out = new ArrayList<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                out.add(new InstancePathSpec(
                    s.id, s.rtDir != null ? s.rtDir.getAbsolutePath() : null, s.rootfs));
            }
        }
        return out;
    }

    public static List<String> xwaylandSocketPathsForInstance(String instanceId) {
        return xwaylandSocketPaths(instanceId, false);
    }

    public static List<String> xwaylandSocketPaths(String preferredInstanceId, boolean allowCrossInstanceFallback) {
        List<String> out = new ArrayList<>();
        synchronized (SESSIONS) {
            if (preferredInstanceId != null && !preferredInstanceId.isEmpty()) {
                InstanceSession pref = SESSIONS.get(preferredInstanceId);
                String sp = pref != null && pref.xwayland != null ? pref.xwayland.socketPath() : null;
                if (sp != null) out.add(sp);
                return out;
            }
            if (!allowCrossInstanceFallback) return out;
            for (InstanceSession s : SESSIONS.values()) {
                String sp = s.xwayland != null ? s.xwayland.socketPath() : null;
                if (sp != null && !out.contains(sp)) out.add(sp);
            }
        }
        return out;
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

    private static File runtimeRoot(Context ctx) {
        Context app = ctx.getApplicationContext();
        File base = app.getNoBackupFilesDir();
        return base != null ? base : app.getFilesDir();
    }

    private static File waylandDir(Context ctx) {
        return new File(runtimeRoot(ctx), "wl");
    }

    private static File waylandSocketFile(Context ctx) {
        return new File(waylandDir(ctx), "wayland-0");
    }

    private static File rtRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "rt");
    }

    private static File vinputRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "in");
    }

    private static File vusbRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "vusb");
    }

    private static File vttyRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "vtty");
    }

    private static File usbStorageRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "usb-storage");
    }

    private static File vapiRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "vapi");
    }

    private static boolean ensureSafeRunOronixSubdir(File rootfs, String leafName) {
        if (rootfs == null || !rootfs.isDirectory() || leafName == null || leafName.isEmpty()) return false;
        try {
            String rootPrefix = rootfs.getCanonicalPath() + File.separator;
            File runDir = new File(rootfs, "run");
            File oronixDir = new File(runDir, "oronix");
            File leafDir = new File(oronixDir, leafName);
            return PosixFs.ensureSafeSubdir(runDir, rootPrefix, 0755)
                && PosixFs.ensureSafeSubdir(oronixDir, rootPrefix, 0755)
                && PosixFs.ensureSafeSubdir(leafDir, rootPrefix, 0755);
        } catch (Throwable t) {
            Log.w(TAG, "Failed preparing /run/oronix/" + leafName + " mountpoint", t);
            return false;
        }
    }

    private static void removeEmptyRunOronixSubdir(File rootfs, String leafName) {
        if (rootfs == null || leafName == null || leafName.isEmpty()) return;
        try {
            File runDir = new File(rootfs, "run");
            if (PosixFs.isSymlink(runDir) || !runDir.isDirectory()) return;
            File oronixDir = new File(runDir, "oronix");
            if (PosixFs.isSymlink(oronixDir) || !oronixDir.isDirectory()) return;
            File leafDir = new File(oronixDir, leafName);
            if (!PosixFs.isSymlink(leafDir) && leafDir.isDirectory() && PosixFs.isDirEmpty(leafDir)) {
                leafDir.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isUnixSocketPresent(File f) {
        if (f == null) return false;
        try {
            return OsConstants.S_ISSOCK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean ensurePrivateRuntimeDir(File dir) {
        if (dir == null) return false;
        if (PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return true;
        if (PosixFs.existsLstat(dir)) {
            PosixFs.deleteRecursive(dir);
            if (PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return true;
        }
        dir.mkdirs();
        try { Os.chmod(dir.getPath(), 0700); } catch (Throwable ignored) {}
        return dir.isDirectory() && !PosixFs.isSymlink(dir);
    }

    private static void acquireRuntimeId(String runtimeId) {
        if (runtimeId == null || runtimeId.isEmpty()) return;
        synchronized (RUNTIME_FS_LOCK) {
            Integer cur = ACTIVE_RUNTIME_IDS.get(runtimeId);
            ACTIVE_RUNTIME_IDS.put(runtimeId, cur != null ? (cur + 1) : 1);
        }
    }

    private static void releaseRuntimeId(String runtimeId) {
        if (runtimeId == null || runtimeId.isEmpty()) return;
        synchronized (RUNTIME_FS_LOCK) {
            Integer cur = ACTIVE_RUNTIME_IDS.get(runtimeId);
            if (cur == null || cur <= 1) ACTIVE_RUNTIME_IDS.remove(runtimeId);
            else ACTIVE_RUNTIME_IDS.put(runtimeId, cur - 1);
        }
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
            Set<String> activeIds = new HashSet<>(ACTIVE_RUNTIME_IDS.keySet());
            synchronized (SESSIONS) {
                for (InstanceSession s : SESSIONS.values()) {
                    if (s.runtimeId != null && !s.runtimeId.isEmpty()) activeIds.add(s.runtimeId);
                    if (s.rtDir != null) activeIds.add(s.rtDir.getName());
                    if (s.vinputDir != null) activeIds.add(s.vinputDir.getName());
                    if (s.vusbDir != null) activeIds.add(s.vusbDir.getName());
                    if (s.vttyDir != null) activeIds.add(s.vttyDir.getName());
                    if (s.usbStorageDir != null) activeIds.add(s.usbStorageDir.getName());
                    if (s.vapiDir != null) activeIds.add(s.vapiDir.getName());
                }
            }
            pruneInactiveChildren(rtRootDir(app), activeIds);
            pruneInactiveChildren(vinputRootDir(app), activeIds);
            pruneInactiveChildren(vusbRootDir(app), activeIds);
            pruneInactiveChildren(vttyRootDir(app), activeIds);
            pruneInactiveChildren(usbStorageRootDir(app), activeIds);
            pruneInactiveChildren(vapiRootDir(app), activeIds);
            if (activeIds.isEmpty() && !WaylandServer.isRunning() && !PulseServer.isRunning()) {
                File wl = waylandDir(app);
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
        if (ctx == null) return false;
        String sockPath = WaylandServer.socketPath();
        File f = (sockPath != null && !sockPath.isEmpty())
            ? new File(sockPath) : waylandSocketFile(ctx);
        return isUnixSocketPresent(f);
    }

    static DiagnosticsLogic.RuntimeProbe probeInstanceRuntime(String instId) {
        InstanceSession sess = getRunningSession(instId);
        if (sess == null) return null;
        if (sess.rtDir == null) {
            return new DiagnosticsLogic.RuntimeProbe(false, false, false, false, false, false, false, false);
        }
        boolean rtExists = sess.rtDir.isDirectory() && !PosixFs.isSymlink(sess.rtDir);
        boolean xwlExpected = sess.xwayland != null && sess.xwayland.display() != null;
        boolean xwlDisplayExists = rtExists && new File(sess.rtDir, XwaylandSupervisor.XWL_DISPLAY_FILE).isFile();
        boolean portalExpected = sess.portal != null && sess.portal.isReady();
        boolean busExists = rtExists && isUnixSocketPresent(new File(sess.rtDir, "bus"));
        boolean dmabufExpected = sess.waylandAcquired && WaylandServer.isGpuAvailable();
        boolean dmabufExists = rtExists && new File(sess.rtDir, GuestConfigLogic.WL_DMABUF_MARKER).isFile();
        return new DiagnosticsLogic.RuntimeProbe(
            true, rtExists, xwlExpected, xwlDisplayExists, portalExpected, busExists, dmabufExpected, dmabufExists);
    }

    /* ---------------- Instance Session Lifecycle ---------------- */

    private static void syncRuntimeFlagFile(File rtDir, String name, boolean active) {
        File f = new File(rtDir, name);
        if (active) {
            try {
                PosixFs.writeTextIfChanged(f, "1\n");
            } catch (Throwable e) {
                Log.w(TAG, "Failed to write " + name + " marker in " + rtDir, e);
                AppLogStore.append("", AppLogStore.CAT_EVENT, "instance",
                    "Failed to write " + name + " marker: " + e.getMessage());
            }
        } else if (f.exists()) {
            f.delete();
        }
    }

    private static void syncDmabufMarker(File rtDir, boolean gpuAvailable,
                                         boolean needsGuestSync, boolean hasDmaheapImport) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_MARKER, gpuAvailable);
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_NOSYNC_MARKER, gpuAvailable && needsGuestSync);
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_HEAP_MARKER, gpuAvailable && hasDmaheapImport);
    }

    private static void syncUsbSdlHidMarker(File rtDir, boolean active) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.USB_SDL_HID_MARKER, active);
    }

    /**
     * Synchronizes {@code <rtDir>/usb-sdl-hid} across all currently running instances so toggling
     * SDL HID via libusb (or triggering the USB kill-switch) takes effect immediately for newly
     * launched games and emulators without disturbing existing processes.
     */
    public static void syncUsbSdlHidMarkerAll(Context ctx) {
        boolean want = ctx != null
            && PrefsStore.isUsbBridgeEnabled(ctx)
            && PrefsStore.isUsbSdlHidLibusbEnabled(ctx)
            && UsbServer.isRunning();
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        for (InstanceSession sess : sessions) {
            if (sess == null || sess.closed || sess.rtDir == null) continue;
            syncUsbSdlHidMarker(sess.rtDir, want && sess.usbRegistered);
        }
    }

    private static void syncVgbmWrapper(File rtDir, boolean active) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        File binDir = new File(rtDir, "bin");
        File wrapper = new File(binDir, GuestConfigLogic.VGBM_WRAPPER_NAME);
        if (active) {
            try {
                binDir.mkdirs();
                PosixFs.writeTextIfChanged(wrapper, GuestConfigLogic.buildVgbmWrapperScript());
                Os.chmod(wrapper.getPath(), 0755);
            } catch (Throwable e) {
                Log.w(TAG, "Failed to write " + GuestConfigLogic.VGBM_WRAPPER_NAME + " wrapper in " + binDir, e);
            }
        } else if (wrapper.exists()) {
            wrapper.delete();
        }
    }

    private static boolean hasRuntimeBind(String[] binds) {
        return hasBindGuest(binds, "/run/user/0");
    }

    private static boolean hasBindGuest(String[] binds, String guestPath) {
        if (binds == null || guestPath == null || guestPath.isEmpty()) return false;
        String exact = ":" + guestPath;
        String ro = exact + ":ro";
        String rw = exact + ":rw";
        for (String b : binds) {
            if (b != null && (b.endsWith(exact) || b.endsWith(ro) || b.endsWith(rw))) return true;
        }
        return false;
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

    private static String[] buildSessionBinds(Context ctx, Instance inst, String[] userBinds, File wlDir,
                                              File rtDir, File vinputDir, File vusbDir, File usbToolsDir,
                                              File vttyDir, File usbStorageDir, File vapiDir, File apiToolsDir,
                                              boolean wlOk, boolean paOk, boolean gpOk, boolean usbOk,
                                              boolean usbStorageOk, boolean apiOk) {
        List<String> sysBinds = new ArrayList<>();
        String nixBind = SharedNixStore.sharedNixBindSpec(ctx, inst.rootfsDir());
        if (nixBind != null) sysBinds.add(nixBind);
        String sshBind = InstanceProvisioner.sharedSshBindSpec(ctx, inst);
        if (sshBind != null) sysBinds.add(sshBind);
        String gpuBind = GuestGpuStore.guestGpuBindSpec(ctx, inst.rootfsDir());
        if (gpuBind != null) sysBinds.add(gpuBind);
        if (rtDir != null) {
            new File(inst.rootfsDir(), "run/user/0").mkdirs();
            sysBinds.add(rtDir.getPath() + ":/run/user/0");
            if (wlOk) sysBinds.add(new File(wlDir, "wayland-0").getPath() + ":/run/user/0/wayland-0");
            if (paOk) {
                sysBinds.add(new File(wlDir, PulseServer.COOKIE_NAME).getPath()
                    + ":/run/user/0/" + PulseServer.COOKIE_NAME);
            }
        }
        if (wlOk) {
            String nativeLibDir = ctx.getApplicationInfo().nativeLibraryDir;
            File shim = new File(nativeLibDir, "libzinkkopper.so");
            if (shim.isFile()) {
                sysBinds.add(shim.getAbsolutePath() + ":" + GuestConfigLogic.ZINK_SHIM_GUEST);
            }
            File vgbmShim = new File(nativeLibDir, "libvgbm.so");
            if (vgbmShim.isFile()) {
                sysBinds.add(vgbmShim.getAbsolutePath() + ":" + GuestConfigLogic.VGBM_SHIM_GUEST);
            }
        }
        if (gpOk && vinputDir != null) {
            new File(inst.rootfsDir(), "run/udev/data").mkdirs();
            sysBinds.add(new File(vinputDir, "dev").getPath() + ":/dev/input");
            sysBinds.add(new File(vinputDir, "sys-class-input").getPath() + ":/sys/class/input");
            sysBinds.add(new File(vinputDir, "sys-dev-input").getPath() + ":/sys/devices/virtual/input");
            sysBinds.add(new File(vinputDir, "sys-dev-char").getPath() + ":/sys/dev/char");
            sysBinds.add(new File(vinputDir, "udev-data").getPath() + ":/run/udev/data");
        }
        if (usbOk && vusbDir != null) {
            new File(inst.rootfsDir(), "dev/bus/usb").mkdirs();
            new File(inst.rootfsDir(), "sys/bus/usb/devices").mkdirs();
            sysBinds.add(new File(vusbDir, "dev").getPath() + ":/dev/bus/usb");
            sysBinds.add(new File(vusbDir, "sys-dev-usb").getPath() + ":/sys/devices/virtual/usb");
            sysBinds.add(new File(vusbDir, "sys-usb-devices").getPath() + ":/sys/bus/usb/devices");
            if (rtDir != null) {
                sysBinds.add(new File(vusbDir, "ctl").getPath() + ":/run/user/0/usb.sock");
            }
            if (!gpOk || vinputDir == null) {
                new File(inst.rootfsDir(), "run/udev/data").mkdirs();
                sysBinds.add(new File(vusbDir, "sys-dev-char").getPath() + ":/sys/dev/char");
                sysBinds.add(new File(vusbDir, "udev-data").getPath() + ":/run/udev/data");
            }
            if (usbToolsDir != null) {
                String toolsBind = UsbToolsLogic.buildUsbToolsBindSpec(usbToolsDir.getPath());
                if (toolsBind != null && ensureSafeRunOronixSubdir(inst.rootfsDir(), "usb-tools")) {
                    sysBinds.add(toolsBind);
                }
            }
            if (vttyDir != null) {
                String vttyBind = UsbToolsLogic.buildVttyBindSpec(vttyDir.getPath());
                if (vttyBind != null && ensureSafeRunOronixSubdir(inst.rootfsDir(), "vtty")) {
                    sysBinds.add(vttyBind);
                }
            }
        }
        if (usbStorageOk && usbStorageDir != null && UsbStorageLogic.canAutoBindUsbStorage(userBinds)) {
            new File(inst.rootfsDir(), "mnt/usb").mkdirs();
            new File(inst.rootfsDir(), "mnt/.android-storage").mkdirs();
            sysBinds.add(UsbStorageLogic.HOST_STORAGE_ROOT + ":" + UsbStorageLogic.GUEST_STORAGE_BACKING_DIR);
            sysBinds.add(usbStorageDir.getPath() + ":" + UsbStorageLogic.GUEST_MOUNT_DIR);
        }
        if (apiOk && vapiDir != null) {
            if (rtDir != null) {
                sysBinds.add(new File(vapiDir, "ctl").getPath() + ":" + ApiBridgeLogic.DEFAULT_GUEST_SOCK);
            }
            if (apiToolsDir != null) {
                String apiBind = ApiToolsLogic.buildApiToolsBindSpec(apiToolsDir.getPath());
                if (apiBind != null && ensureSafeRunOronixSubdir(inst.rootfsDir(), "api-tools")) {
                    sysBinds.add(apiBind);
                }
            }
        }
        return GuestConfigLogic.mergeBinds(sysBinds, userBinds);
    }

    public static InstanceSession startInstance(Context ctx, Instance inst, BooleanSupplier canCommit) {
        synchronized (SESSIONS) {
            if (!canCommit.getAsBoolean()) return null;
            InstanceSession existing = SESSIONS.get(inst.id);
            if (existing != null) return existing;
        }
        boolean wlOk = false, paOk = false, gpAcquired = false, gpRegistered = false;
        boolean usbAcquired = false, usbRegistered = false, usbStorageRegistered = false;
        boolean apiAcquired = false, apiRegistered = false;
        PortalBridge.Session portal = null;
        XwaylandSupervisor xwl = null;
        VttySupervisor vtty = null;
        File rtDir = null;
        File vinputDir = null;
        File vusbDir = null;
        File usbToolsDir = null;
        File vttyDir = null;
        File usbStorageDir = null;
        File vapiDir = null;
        File apiToolsDir = null;
        String runtimeId = shortRuntimeId(inst.id);
        acquireRuntimeId(runtimeId);
        try {
            File rootDir = inst.rootfsDir();
            if (!rootDir.isDirectory()) throw new IllegalStateException(I18n.t(S.svc_err_root_missing));
            GuestFsSync.syncRuntimeConfig(ctx, inst);
            File wlDir = waylandDir(ctx);
            ensurePrivateRuntimeDir(wlDir);
            wlOk = WaylandServer.acquire(ctx, new File(wlDir, "wayland-0").getAbsolutePath());
            PulseServer.setMicConfig(
                PrefsStore.isMicEffectivelyEnabled(ctx),
                AudioFocusLogic.micPresetNativeCode(PrefsStore.getMicPreset(ctx)));
            paOk = wlOk && PulseServer.acquire(wlDir) > 0;
            File inRoot = vinputRootDir(ctx);
            ensurePrivateRuntimeDir(inRoot);
            vinputDir = new File(inRoot, runtimeId);
            PosixFs.deleteRecursive(vinputDir);
            ensurePrivateRuntimeDir(vinputDir);
            new File(rootDir, "run/udev/data").mkdirs();
            gpAcquired = GamepadServer.acquire(ctx);
            gpRegistered = gpAcquired && GamepadServer.registerInstance(ctx, inst.id, vinputDir);
            String[] userBinds = inst.effectiveBinds(ctx);
            boolean globalUsbEnabled = PrefsStore.isUsbBridgeEnabled(ctx);
            boolean effectiveUsb = UsbToolsLogic.isUsbEffectivelyEnabled(globalUsbEnabled, inst.usbBridgeEnabled);
            if (effectiveUsb) {
                File vusbRoot = vusbRootDir(ctx);
                ensurePrivateRuntimeDir(vusbRoot);
                vusbDir = new File(vusbRoot, runtimeId);
                PosixFs.deleteRecursive(vusbDir);
                ensurePrivateRuntimeDir(vusbDir);
                File udevDataDir = (gpRegistered && vinputDir != null)
                    ? new File(vinputDir, "udev-data")
                    : new File(vusbDir, "udev-data");
                File sysDevCharDir = (gpRegistered && vinputDir != null)
                    ? new File(vinputDir, "sys-dev-char")
                    : new File(vusbDir, "sys-dev-char");
                UsbServer.acquire(ctx);
                usbAcquired = true;
                usbRegistered = UsbServer.registerInstance(ctx, inst.id, vusbDir, udevDataDir, sysDevCharDir);
                if (!usbRegistered) {
                    UsbServer.release();
                    usbAcquired = false;
                    PosixFs.deleteRecursive(vusbDir);
                    vusbDir = null;
                } else {
                    usbToolsDir = UsbToolsExtractor.extractOrReuse(ctx, activeUsbToolsDirNames());
                }
            }
            if (UsbStorageLogic.shouldBindUsbStorage(
                    effectiveUsb,
                    PrefsStore.isUsbStorageMountEnabled(ctx),
                    UsbStorageManager.hasStoragePermission(ctx))
                    && UsbStorageLogic.canAutoBindUsbStorage(userBinds)) {
                File usbStorRoot = usbStorageRootDir(ctx);
                ensurePrivateRuntimeDir(usbStorRoot);
                usbStorageDir = new File(usbStorRoot, runtimeId);
                PosixFs.deleteRecursive(usbStorageDir);
                ensurePrivateRuntimeDir(usbStorageDir);
                usbStorageRegistered = UsbStorageManager.registerInstance(ctx, inst.id, usbStorageDir);
                if (!usbStorageRegistered) {
                    PosixFs.deleteRecursive(usbStorageDir);
                    usbStorageDir = null;
                }
            }
            boolean effectiveApi = ApiToolsLogic.isApiEffectivelyEnabled(
                PrefsStore.isApiBridgeEnabled(ctx), inst.apiBridgeEnabled);
            if (effectiveApi) {
                File vapiRoot = vapiRootDir(ctx);
                ensurePrivateRuntimeDir(vapiRoot);
                vapiDir = new File(vapiRoot, runtimeId);
                PosixFs.deleteRecursive(vapiDir);
                ensurePrivateRuntimeDir(vapiDir);
                ApiServer.acquire(ctx);
                apiAcquired = true;
                apiRegistered = ApiServer.registerInstance(ctx, inst.id, vapiDir);
                if (!apiRegistered) {
                    ApiServer.release();
                    apiAcquired = false;
                    PosixFs.deleteRecursive(vapiDir);
                    vapiDir = null;
                } else {
                    apiToolsDir = ApiToolsExtractor.extractOrReuse(
                        ctx, PrefsStore.isApiTermuxCompatEnabled(ctx), activeApiToolsDirNames());
                }
            }
            if (!hasRuntimeBind(userBinds)) {
                File rtRoot = rtRootDir(ctx);
                ensurePrivateRuntimeDir(rtRoot);
                rtDir = new File(rtRoot, runtimeId);
                ensurePrivateRuntimeDir(rtDir);
                XwaylandSupervisor.cleanRuntimeFiles(rtDir);
                new File(rtDir, "oronix-wm.sock").delete();
                PosixFs.deleteRecursive(new File(rtDir, ".sysv"));
                PosixFs.deleteRecursive(new File(rtDir, "dnd"));
                boolean gpuAvail = wlOk && WaylandServer.isGpuAvailable();
                syncDmabufMarker(rtDir, gpuAvail,
                    gpuAvail && WaylandServer.needsGuestPresentSync(),
                    gpuAvail && WaylandServer.hasDmaheapImport());
                syncUsbSdlHidMarker(rtDir,
                    usbRegistered
                        && PrefsStore.isUsbBridgeEnabled(ctx)
                        && PrefsStore.isUsbSdlHidLibusbEnabled(ctx)
                        && UsbServer.isRunning());
                syncVgbmWrapper(rtDir, wlOk);
            }
            if (UsbToolsLogic.shouldStartVtty(effectiveUsb && usbRegistered, usbToolsDir != null, rtDir != null)) {
                File vttyRoot = vttyRootDir(ctx);
                ensurePrivateRuntimeDir(vttyRoot);
                vttyDir = new File(vttyRoot, runtimeId);
                PosixFs.deleteRecursive(vttyDir);
                ensurePrivateRuntimeDir(vttyDir);
            }
            if (usbToolsDir == null) {
                removeEmptyRunOronixSubdir(rootDir, "usb-tools");
            }
            if (vttyDir == null) {
                removeEmptyRunOronixSubdir(rootDir, "vtty");
            }
            if (apiToolsDir == null) {
                removeEmptyRunOronixSubdir(rootDir, "api-tools");
            }
            String[] binds = buildSessionBinds(
                ctx, inst, userBinds, wlDir, rtDir, vinputDir, vusbDir, usbToolsDir, vttyDir,
                usbStorageDir, vapiDir, apiToolsDir,
                wlOk, paOk, gpRegistered, usbRegistered, usbStorageRegistered, apiRegistered);
            String janux = ctx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
            boolean hasRt = rtDir != null && hasRuntimeBind(binds);
            portal = hasRt ? PortalBridge.start(ctx, inst, janux, rtDir, binds) : null;
            if (wlOk && hasRt) {
                xwl = new XwaylandSupervisor(ctx, inst.id, rootDir, inst.shell, inst.fakeRoot,
                    inst.effectiveUsername(), janux, rtDir, binds);
            }
            boolean vttyOk = false;
            if (vttyDir != null && hasRt && usbRegistered && usbToolsDir != null
                    && hasBindGuest(binds, UsbToolsLogic.GUEST_TOOLS_DIR)
                    && hasBindGuest(binds, UsbToolsLogic.GUEST_VTTY_DIR)) {
                vtty = new VttySupervisor(ctx, inst.id, rootDir, inst.shell, janux, vttyDir, binds);
                vttyOk = vtty.startAndAwait(1000L);
            }
            boolean xwlOk = xwl != null && xwl.startAndAwait(1500);
            boolean portalOk = portal != null && portal.awaitReady(1000);
            InstanceSession sess = new InstanceSession(inst, binds, runtimeId, rtDir,
                vinputDir, vusbDir, usbToolsDir, vttyDir, usbStorageDir, vapiDir, apiToolsDir,
                wlOk, paOk, gpAcquired, gpRegistered,
                usbAcquired, usbRegistered, usbStorageRegistered,
                apiAcquired, apiRegistered, portal, xwl, vtty);
            long vttyStopGen = 0L;
            boolean usbDisabledDuringStart = false;
            boolean apiDisabledDuringStart = false;
            synchronized (SESSIONS) {
                if (!canCommit.getAsBoolean()) {
                    throw new InterruptedException("Service destroyed during instance start");
                }
                SESSIONS.put(inst.id, sess);
                if (usbRegistered && !PrefsStore.isUsbBridgeEnabled(ctx)) {
                    usbDisabledDuringStart = true;
                    if (vtty != null) {
                        vttyStopGen = vtty.markStopping();
                    }
                }
                if (apiRegistered && !PrefsStore.isApiBridgeEnabled(ctx)) {
                    apiDisabledDuringStart = true;
                }
            }
            if (usbDisabledDuringStart) {
                if (vtty != null) {
                    vtty.stopIfGeneration(vttyStopGen);
                    vttyOk = false;
                }
                if (rtDir != null) {
                    syncUsbSdlHidMarker(rtDir, false);
                }
            }
            if (apiDisabledDuringStart && !PrefsStore.isApiBridgeEnabled(ctx)) {
                ApiServer.disconnectAllSessions();
            }
            String xwlDisp = xwl != null ? xwl.display() : null;
            Log.i(TAG, "Started instance " + inst.id + " wl=" + wlOk + " pa=" + paOk
                + " gp=" + gpRegistered + " usb=" + usbRegistered
                + " usbTools=" + (usbToolsDir != null) + " vtty=" + vttyOk
                + " usbStor=" + usbStorageRegistered
                + " api=" + apiRegistered + " apiTools=" + (apiToolsDir != null)
                + " portal=" + portalOk + " xwl=" + xwlOk
                + (xwlOk && xwlDisp != null ? "(" + xwlDisp + ")" : ""));
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                "Instance started · " + inst.name + " (" + (wlOk ? "Wayland ready" : "no Wayland")
                + (paOk ? " · Audio ready" : "") + (gpRegistered ? " · Gamepad ready" : "")
                + (usbRegistered ? " · USB ready" : "")
                + (vttyOk ? " · vTTY ready" : "")
                + (usbStorageRegistered ? " · USB-Storage ready" : "")
                + (apiRegistered ? " · API ready" : "")
                + (portalOk ? " · Portal ready" : "")
                + (xwlOk && xwlDisp != null ? " · Xwayland " + xwlDisp : "") + ")");
            notifyStateChanged();
            return sess;
        } catch (Throwable t) {
            if (vtty != null) vtty.close();
            if (xwl != null) xwl.close();
            if (portal != null) portal.close();
            if ((vtty != null && vtty.hadSpawnAttempt())
                    || (xwl != null && xwl.hadSpawnAttempt()) || portal != null) {
                PtyBridge.killInstanceProcesses(
                    inst.rootfsPath, rtDir != null ? rtDir.getAbsolutePath() : null);
            }
            if (rtDir != null) PosixFs.deleteRecursive(rtDir);
            if (vttyDir != null) PosixFs.deleteRecursive(vttyDir);
            removeEmptyRunOronixSubdir(inst.rootfsDir(), "usb-tools");
            removeEmptyRunOronixSubdir(inst.rootfsDir(), "vtty");
            removeEmptyRunOronixSubdir(inst.rootfsDir(), "api-tools");
            if (apiRegistered) ApiServer.unregisterInstance(inst.id);
            if (vapiDir != null) PosixFs.deleteRecursive(vapiDir);
            if (usbStorageRegistered) UsbStorageManager.unregisterInstance(inst.id);
            if (usbStorageDir != null) PosixFs.deleteRecursive(usbStorageDir);
            if (usbRegistered) UsbServer.unregisterInstance(inst.id);
            if (vusbDir != null) PosixFs.deleteRecursive(vusbDir);
            if (gpRegistered) GamepadServer.unregisterInstance(inst.id);
            if (vinputDir != null) PosixFs.deleteRecursive(vinputDir);
            releaseRuntimeId(runtimeId);
            if (apiAcquired) ApiServer.release();
            if (usbAcquired) UsbServer.release();
            if (gpAcquired) GamepadServer.release();
            if (paOk) PulseServer.release();
            if (wlOk) WaylandServer.release();
            if (!canCommit.getAsBoolean() && t instanceof InterruptedException) {
                Log.i(TAG, "Aborted starting instance " + inst.id + " because service was destroyed");
            } else {
                Log.e(TAG, "Failed to start instance " + inst.id, t);
                AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                    "Instance start failed: " + t.getMessage());
            }
            notifyStateChanged();
            return null;
        }
    }

    public static boolean stopInstance(String instId) {
        if (instId == null) return false;
        InstanceSession sess;
        synchronized (SESSIONS) {
            sess = SESSIONS.remove(instId);
        }
        if (sess == null) return false;
        closeSessionResources(sess);
        AppLogStore.append(instId, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + sess.label);
        notifyStateChanged();
        return true;
    }

    public static void stopAll() {
        List<InstanceSession> copy;
        synchronized (SESSIONS) {
            copy = new ArrayList<>(SESSIONS.values());
            SESSIONS.clear();
        }
        for (InstanceSession s : copy) {
            closeSessionResources(s);
            AppLogStore.append(s.id, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + s.label);
        }
        notifyStateChanged();
    }

    public static List<InstanceSession> detachAllForDestroy(BooleanSupplier onDestroyUnderLock) {
        synchronized (SESSIONS) {
            if (!onDestroyUnderLock.getAsBoolean() || SESSIONS.isEmpty()) return null;
            List<InstanceSession> leftover = new ArrayList<>(SESSIONS.values());
            SESSIONS.clear();
            return leftover;
        }
    }

    public static void flushPendingStartFailed(String instId) {
        flushPendingStarts(instId, false);
        flushPendingTerms(instId, null);
    }

    public static void startAndFlushWaiters(Context ctx, String instId, BooleanSupplier isActive,
                                     java.util.function.Function<Instance, InstanceSession> starter) {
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
        if (sess != null) {
            flushPendingStarts(instId, true);
            String url = hasPendingTerms(instId) ? TerminalSessionManager.ensureSharedTerminal(ctx, sess) : null;
            flushPendingTerms(instId, url);
        } else {
            flushPendingStartFailed(instId);
        }
    }

    public static void closeLeftoverAsync(List<InstanceSession> leftover) {
        if (leftover == null || leftover.isEmpty()) return;
        Thread cleanup = new Thread(() -> {
            for (InstanceSession s : leftover) {
                closeSessionResources(s);
                AppLogStore.append(s.id, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + s.label);
            }
            notifyStateChanged();
        }, "OronixSvcDestroy");
        cleanup.setDaemon(false);
        cleanup.start();
    }

    static void closeSessionResources(InstanceSession sess) {
        sess.closed = true;
        TerminalSessionManager.closeInstanceTerminals(sess.id);
        AppProcessRunner.stopAllForInstance(sess.id);
        if (sess.vtty != null) sess.vtty.close();
        if (sess.xwayland != null) sess.xwayland.close();
        if (sess.portal != null) sess.portal.close();
        int orphans = PtyBridge.killInstanceProcesses(
            sess.rootfs, sess.rtDir != null ? sess.rtDir.getAbsolutePath() : null);
        if (orphans > 0) {
            Log.i(TAG, "Killed " + orphans + " orphan process(es) for " + sess.id);
            AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "instance",
                "Cleaned up " + orphans + " orphan process(es)");
        }
        if (sess.rtDir != null) {
            syncDmabufMarker(sess.rtDir, false, false, false);
            syncUsbSdlHidMarker(sess.rtDir, false);
            syncVgbmWrapper(sess.rtDir, false);
            XwaylandSupervisor.cleanRuntimeFiles(sess.rtDir);
            new File(sess.rtDir, "oronix-wm.sock").delete();
            PosixFs.deleteRecursive(new File(sess.rtDir, ".sysv"));
            PosixFs.deleteRecursive(new File(sess.rtDir, "dnd"));
            PosixFs.deleteRecursive(sess.rtDir);
        }
        if (sess.vttyDir != null) PosixFs.deleteRecursive(sess.vttyDir);
        if (sess.rootfs != null) {
            File rf = new File(sess.rootfs);
            removeEmptyRunOronixSubdir(rf, "usb-tools");
            removeEmptyRunOronixSubdir(rf, "vtty");
            removeEmptyRunOronixSubdir(rf, "api-tools");
        }
        if (sess.apiRegistered) ApiServer.unregisterInstance(sess.id);
        if (sess.vapiDir != null) PosixFs.deleteRecursive(sess.vapiDir);
        if (sess.usbStorageRegistered) UsbStorageManager.unregisterInstance(sess.id);
        if (sess.usbStorageDir != null) PosixFs.deleteRecursive(sess.usbStorageDir);
        if (sess.usbRegistered) UsbServer.unregisterInstance(sess.id);
        if (sess.vusbDir != null) PosixFs.deleteRecursive(sess.vusbDir);
        if (sess.gamepadRegistered) GamepadServer.unregisterInstance(sess.id);
        if (sess.vinputDir != null) PosixFs.deleteRecursive(sess.vinputDir);
        releaseRuntimeId(sess.runtimeId);
        if (sess.apiAcquired) ApiServer.release();
        if (sess.usbAcquired) UsbServer.release();
        if (sess.gamepadAcquired) GamepadServer.release();
        if (sess.pulseAcquired) PulseServer.release();
        if (sess.waylandAcquired) WaylandServer.release();
    }

    /**
     * Marks active {@code xwayland-satellite} processes as intentionally stopped before
     * {@link WaylandServer} tears down client sockets during a compositor restart, preventing
     * benign {@code BrokenPipe} ({@code code=101}) exits from logging false-alarm warnings or
     * incrementing crash backoff.
     *
     * <p>Lock order: invoked under {@code WaylandServer.class}; acquires {@code SESSIONS} briefly
     * (snapshot only, released before iterating), then {@code XwaylandSupervisor.lock} ->
     * {@code ReliabilityMonitor.USER_KILL_LOCK}. None of those locks ever acquire
     * {@code WaylandServer.class}.
     */
    public static void onBeforeWaylandRestart() {
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        for (InstanceSession sess : sessions) {
            if (sess.closed || !sess.waylandAcquired || sess.xwayland == null) continue;
            sess.xwayland.markUserStoppedBeforeWaylandRestart();
        }
    }

    public static void onWaylandRestarted() {
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        long waylandGen = WaylandServer.startGeneration();
        boolean gpuAvail = WaylandServer.isGpuAvailable();
        boolean needsGuestSync = gpuAvail && WaylandServer.needsGuestPresentSync();
        boolean hasDmaheapImport = gpuAvail && WaylandServer.hasDmaheapImport();
        List<InstanceSession> toRespawn = new ArrayList<>();
        for (InstanceSession sess : sessions) {
            if (sess.closed) continue;
            if (sess.rtDir != null) {
                ensurePrivateRuntimeDir(sess.rtDir);
                boolean instGpu = sess.waylandAcquired && gpuAvail;
                syncDmabufMarker(sess.rtDir, instGpu, instGpu && needsGuestSync, instGpu && hasDmaheapImport);
                syncVgbmWrapper(sess.rtDir, sess.waylandAcquired);
            }
            if (!sess.waylandAcquired || sess.xwayland == null) continue;
            sess.xwayland.markUserStoppedForRestart(waylandGen);
            toRespawn.add(sess);
        }
        if (toRespawn.isEmpty()) {
            notifyStateChanged();
            return;
        }
        Thread t = new Thread(() -> {
            for (InstanceSession sess : toRespawn) {
                if (sess.closed) continue;
                try {
                    sess.xwayland.respawnAfterWaylandRestart(1500, waylandGen);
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
