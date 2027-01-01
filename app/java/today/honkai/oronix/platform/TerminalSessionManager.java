package today.honkai.oronix.platform;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.SharedNixStore;

/**
 * Owns shared per-instance shell PTYs and dedicated CLI app PTY sessions ({@code Terminal=true})
 * along with their {@link TermServer} instances and UI registration hooks.
 *
 * Separating PTY lifecycle from {@link TerminalActivity} eliminates {@code LinuxService -> TerminalActivity}
 * upward static calls and ensures Activity recreation (e.g. hardware keyboard hotplug or config changes)
 * detaches/reattaches the WebView without terminating running CLI processes.
 */
public final class TerminalSessionManager {
    private static final String TAG = "Oronix";

    public static final class SharedTerminalInfo {
        public final String instanceId, instanceName;
        public final int pid;

        private SharedTerminalInfo(String instanceId, String instanceName, int pid) {
            this.instanceId = instanceId != null ? instanceId : "";
            this.instanceName = instanceName != null ? instanceName : "";
            this.pid = pid;
        }
    }

    interface SharedTerminalUi {
        String instanceId();
        Activity activity();
        boolean isAlive();
        void closeUi();
        void onExited(ReliabilityMonitor.Incident sigkillIncident);
    }

    interface DedicatedTerminalUi {
        int termId();
        Activity activity();
        boolean isAlive();
        void onReady(String instanceId, String pageUrl);
        void onStartFailed(String statusText, String toastText);
        void onExited(ReliabilityMonitor.Incident sigkillIncident);
        void closeFromManager();
    }

    static final class DedicatedLaunchTarget {
        final int ownerTermId;
        final String instanceId;
        final String appKey;
        final Uri intentData;
        final Activity aliveActivity;

        DedicatedLaunchTarget(int ownerTermId, String instanceId, String appKey, Uri intentData, Activity aliveActivity) {
            this.ownerTermId = ownerTermId;
            this.instanceId = instanceId;
            this.appKey = appKey;
            this.intentData = intentData;
            this.aliveActivity = aliveActivity;
        }
    }

    private static final class SharedSession {
        final String instanceId;
        final String instanceLabel;
        final Object lock = new Object();
        int ptyFd = -1;
        int ptyPid = -1;
        TermServer termServer;
        AtomicBoolean userStopped;

        SharedSession(String instanceId, String instanceLabel) {
            this.instanceId = instanceId;
            this.instanceLabel = instanceLabel != null ? instanceLabel : "";
        }
    }

    private static final class DedicatedSession extends TerminalTabsLogic.Session {
        final String appKey;
        final String title;
        final Uri intentData;
        final Object lock = new Object();
        final AtomicBoolean cleaned = new AtomicBoolean(false);
        int fd = -1;
        volatile int pid = -1;
        TermServer server;
        volatile String pageUrl;
        volatile String startError;
        volatile String startErrorToast;
        volatile ReliabilityMonitor.Incident sigkillIncident;
        volatile boolean userStopped;
        volatile WeakReference<DedicatedTerminalUi> uiRef;

        DedicatedSession(int ownerTermId, String instanceId, String appKey, String title,
                         Uri intentData, DedicatedTerminalUi ui) {
            super(ui.termId(), instanceId, ownerTermId);
            this.appKey = appKey;
            this.title = title;
            this.intentData = intentData;
            this.uiRef = new WeakReference<>(ui);
        }

        DedicatedTerminalUi currentAliveUi() {
            WeakReference<DedicatedTerminalUi> ref = uiRef;
            if (ref == null) return null;
            DedicatedTerminalUi ui = ref.get();
            return (ui != null && ui.isAlive()) ? ui : null;
        }

        private Runnable takeCleanup() {
            if (!cleaned.compareAndSet(false, true)) return null;
            userStopped = true;
            exited = true;
            TermServer ts;
            int p;
            int f;
            synchronized (lock) {
                ts = server;
                p = pid;
                f = fd;
                server = null;
                pid = -1;
                fd = -1;
            }
            if (p > 0) ReliabilityMonitor.markUserKilledPid(p);
            if (ts == null && p <= 0 && f < 0) return null;
            return () -> {
                // close() invokes onExit synchronously. Only the side that took the
                // server owns the wait, so a user close can signal the shell first.
                if (ts != null) ts.close();
                if (p > 0) PtyBridge.killGroup(p, ts != null);
                if (f >= 0) PtyBridge.closeFd(f);
                if (ts != null) AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "terminal",
                    "Closed dedicated terminal: " + title + " (pid=" + p + ")");
            };
        }

        void closeAsync() {
            Runnable cleanup = takeCleanup();
            if (cleanup == null) return;
            Thread t = new Thread(cleanup, "CloseDedicatedTerm");
            t.setDaemon(true);
            t.start();
        }

        void closeSync() {
            Runnable cleanup = takeCleanup();
            if (cleanup != null) cleanup.run();
        }
    }

    private static final AtomicInteger NEXT_TERM_ID = new AtomicInteger(1);
    private static final Map<String, SharedSession> SHARED_SESSIONS = new LinkedHashMap<>();
    private static final List<SharedTerminalUi> SHARED_UIS = new ArrayList<>();
    private static final List<DedicatedSession> DEDICATED_SESSIONS = new ArrayList<>();

    private TerminalSessionManager() {}

    static int allocateTermId() {
        return NEXT_TERM_ID.getAndIncrement();
    }

    static TerminalTabsLogic restoreTabs(String instanceId, int ownerTermId, int requestedTabId) {
        synchronized (DEDICATED_SESSIONS) {
            DEDICATED_SESSIONS.removeIf(s -> s.exited && s.isShellOf(instanceId, ownerTermId)
                && s.currentAliveUi() == null);
            return TerminalTabsLogic.restore(DEDICATED_SESSIONS, instanceId, ownerTermId, requestedTabId);
        }
    }

    static void rememberSelection(String instanceId, int ownerTermId, int selectedId) {
        synchronized (DEDICATED_SESSIONS) {
            TerminalTabsLogic.rememberSelection(DEDICATED_SESSIONS, instanceId, ownerTermId, selectedId);
        }
    }

    /* ---------------- Shared Terminal UI Registry ---------------- */

    static void registerSharedUi(SharedTerminalUi ui) {
        if (ui == null) return;
        synchronized (SHARED_UIS) {
            SHARED_UIS.add(ui);
        }
    }

    static void unregisterSharedUi(SharedTerminalUi ui) {
        if (ui == null) return;
        synchronized (SHARED_UIS) {
            SHARED_UIS.remove(ui);
        }
    }

    static Activity findAliveSharedActivity(String instId) {
        if (instId == null || instId.isEmpty()) return null;
        Activity found = null;
        synchronized (SHARED_UIS) {
            for (Iterator<SharedTerminalUi> it = SHARED_UIS.iterator(); it.hasNext(); ) {
                SharedTerminalUi ui = it.next();
                if (!ui.isAlive()) { it.remove(); continue; }
                if (instId.equals(ui.instanceId())) found = ui.activity();
            }
        }
        return found;
    }

    static void closeSharedTerminalUi(String instId) {
        if (instId == null || instId.isEmpty()) return;
        List<SharedTerminalUi> targets = new ArrayList<>();
        synchronized (SHARED_UIS) {
            for (Iterator<SharedTerminalUi> it = SHARED_UIS.iterator(); it.hasNext(); ) {
                SharedTerminalUi ui = it.next();
                if (!ui.isAlive()) { it.remove(); continue; }
                if (instId.equals(ui.instanceId())) targets.add(ui);
            }
        }
        for (SharedTerminalUi ui : targets) ui.closeUi();
    }

    private static void notifySharedTerminalExit(String instId, ReliabilityMonitor.Incident inc) {
        if (instId == null || instId.isEmpty()) return;
        List<SharedTerminalUi> targets = new ArrayList<>();
        synchronized (SHARED_UIS) {
            for (Iterator<SharedTerminalUi> it = SHARED_UIS.iterator(); it.hasNext(); ) {
                SharedTerminalUi ui = it.next();
                if (!ui.isAlive()) { it.remove(); continue; }
                if (instId.equals(ui.instanceId())) targets.add(ui);
            }
        }
        for (SharedTerminalUi ui : targets) ui.onExited(inc);
    }

    /* ---------------- Shared Per-Instance Terminal PTY Ownership ---------------- */

    public static String ensureSharedTerminal(Context ctx, SessionManager.InstanceSession sess) {
        if (ctx == null || sess == null) return null;
        SharedSession shared;
        synchronized (SHARED_SESSIONS) {
            shared = SHARED_SESSIONS.get(sess.id);
            if (shared == null) {
                shared = new SharedSession(sess.id, sess.label);
                SHARED_SESSIONS.put(sess.id, shared);
            }
        }
        final SharedSession s = shared;
        synchronized (s.lock) {
            if (sess.closed) return null;
            if (s.termServer != null && s.termServer.isRunning() && s.ptyFd >= 0) {
                return s.termServer.pageUrl();
            }
            try {
                TermServer prevTs = s.termServer;
                AtomicBoolean prevStop = s.userStopped;
                s.termServer = null;
                s.userStopped = null;
                if (prevStop != null) prevStop.set(true);
                if (s.ptyPid > 0) ReliabilityMonitor.markUserKilledPid(s.ptyPid);
                if (prevTs != null) prevTs.close();
                if (s.ptyPid > 0) { PtyBridge.killGroup(s.ptyPid, true); s.ptyPid = -1; }
                if (s.ptyFd >= 0) { PtyBridge.closeFd(s.ptyFd); s.ptyFd = -1; }

                Context appCtx = ctx.getApplicationContext();
                sess.ensureRuntimeHealthy(appCtx, 1500);
                GuestLaunchSpec spec = sess.captureLaunchSpec(appCtx);
                if (spec == null) return null;
                GuestFsSync.syncGuestTimezone(appCtx, new File(spec.rootfsPath));
                GuestProcessLauncher.SpawnedProcess proc = GuestProcessLauncher.spawnPty(appCtx, spec, null, 80, 24);
                if (proc == null) return null;
                s.ptyFd = proc.fd;
                s.ptyPid = proc.pid;
                final AtomicBoolean termStop = new AtomicBoolean(false);
                final TermServer ts = new TermServer(appCtx.getAssets(), s.ptyFd);
                s.termServer = ts;
                s.userStopped = termStop;
                ts.setOnExit(() -> {
                    int pid = -1;
                    int fd = -1;
                    boolean changed = false;
                    synchronized (s.lock) {
                        if (s.termServer == ts) {
                            s.termServer = null;
                            s.userStopped = null;
                            pid = s.ptyPid; s.ptyPid = -1;
                            fd = s.ptyFd; s.ptyFd = -1;
                            changed = true;
                        }
                    }
                    if (!changed) return;
                    ts.close();
                    long detailed = pid > 0 ? PtyBridge.waitPidDetailed(pid) : 0L;
                    if (fd >= 0) PtyBridge.closeFd(fd);
                    int rc = PtyBridge.exitCodeOf(detailed);
                    boolean userStop = termStop.get() || sess.closed || ReliabilityMonitor.wasRecentlyUserKilled(pid);
                    ReliabilityMonitor.Incident inc = null;
                    if (rc == 137 && !userStop) {
                        inc = ReliabilityMonitor.recordSigkill(
                            appCtx, I18n.t(S.rel_src_terminal), sess.id, detailed, true, false, ts.recentTextTail(2048));
                        if (inc != null && inc.diagnosis.verdict == ReliabilityLogic.Verdict.USER_STOPPED) inc = null;
                    }
                    notifySharedTerminalExit(sess.id, inc);
                    SessionManager.notifyStateChanged();
                });
                if (s.termServer != ts) return null;
                AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "terminal",
                    "Opened terminal session (pid=" + s.ptyPid + ")");
                SessionManager.notifyStateChanged();
                return ts.pageUrl();
            } catch (Throwable t) {
                Log.e(TAG, "ensureTerminal failed", t);
                AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "terminal",
                    "Terminal start failed: " + t.getMessage());
                return null;
            }
        }
    }

    public static List<SharedTerminalInfo> listSharedTerminals(String instIdFilter) {
        List<SharedSession> copy;
        synchronized (SHARED_SESSIONS) { copy = new ArrayList<>(SHARED_SESSIONS.values()); }
        List<SharedTerminalInfo> out = new ArrayList<>();
        for (SharedSession s : copy) {
            if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(s.instanceId)) continue;
            synchronized (s.lock) {
                if (s.termServer != null && s.termServer.isRunning()) {
                    out.add(new SharedTerminalInfo(s.instanceId, s.instanceLabel, s.ptyPid));
                }
            }
        }
        return out;
    }

    static int[] sharedTerminalPids() {
        List<SharedSession> copy;
        synchronized (SHARED_SESSIONS) { copy = new ArrayList<>(SHARED_SESSIONS.values()); }
        List<Integer> pids = new ArrayList<>();
        for (SharedSession s : copy) {
            synchronized (s.lock) {
                if (s.termServer != null && s.termServer.isRunning() && s.ptyPid > 0) {
                    pids.add(s.ptyPid);
                }
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    public static boolean closeSharedTerminal(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return false;
        SharedSession s;
        synchronized (SHARED_SESSIONS) { s = SHARED_SESSIONS.get(instanceId); }
        if (s == null) return false;
        TermServer ts;
        AtomicBoolean termStop;
        int pid, fd;
        synchronized (s.lock) {
            ts = s.termServer;
            termStop = s.userStopped;
            pid = s.ptyPid;
            fd = s.ptyFd;
            s.termServer = null;
            s.userStopped = null;
            s.ptyPid = -1;
            s.ptyFd = -1;
        }
        if (termStop != null) termStop.set(true);
        if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        if (ts == null && pid <= 0 && fd < 0) return false;
        closeSharedTerminalUi(instanceId);
        SessionManager.notifyStateChanged();
        Thread t = new Thread(() -> {
            if (ts != null) ts.close();
            if (pid > 0) PtyBridge.killGroup(pid, true);
            if (fd >= 0) PtyBridge.closeFd(fd);
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "terminal", "Closed terminal session");
            SessionManager.notifyStateChanged();
        }, "CloseTerm-" + instanceId);
        t.setDaemon(true);
        t.start();
        return true;
    }

    static void closeInstanceTerminals(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return;
        closeSharedTerminalUi(instanceId);
        SharedSession s;
        synchronized (SHARED_SESSIONS) { s = SHARED_SESSIONS.remove(instanceId); }
        if (s != null) {
            TermServer ts;
            AtomicBoolean termStop;
            int ptyPid, ptyFd;
            synchronized (s.lock) {
                ts = s.termServer;
                termStop = s.userStopped;
                s.termServer = null;
                s.userStopped = null;
                ptyPid = s.ptyPid;
                s.ptyPid = -1;
                ptyFd = s.ptyFd;
                s.ptyFd = -1;
            }
            if (termStop != null) termStop.set(true);
            if (ptyPid > 0) ReliabilityMonitor.markUserKilledPid(ptyPid);
            if (ts != null) ts.close();
            if (ptyPid > 0) PtyBridge.killGroup(ptyPid, true);
            if (ptyFd >= 0) PtyBridge.closeFd(ptyFd);
        }

        List<DedicatedSession> toClose = new ArrayList<>();
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession ds = it.next();
                if (instanceId.equals(ds.instanceId)) {
                    it.remove();
                    toClose.add(ds);
                }
            }
        }
        for (DedicatedSession ds : toClose) {
            DedicatedTerminalUi ui = ds.currentAliveUi();
            ds.closeSync();
            if (ui != null) ui.closeFromManager();
        }
    }

    /* ---------------- Dedicated CLI PTY Session Ownership ---------------- */

    private static DedicatedSession findDedicatedLocked(int termId) {
        for (DedicatedSession session : DEDICATED_SESSIONS) {
            if (session.termId == termId && !session.cleaned.get()) return session;
        }
        return null;
    }

    /** A close or instance stop can win between the tab snapshot and WebView creation. */
    static boolean reattachShell(String instanceId, int ownerTermId, DedicatedTerminalUi ui) {
        DedicatedSession session;
        synchronized (DEDICATED_SESSIONS) {
            session = findDedicatedLocked(ui.termId());
            if (session == null || session.exited || !session.isShellOf(instanceId, ownerTermId)) return false;
            session.uiRef = new WeakReference<>(ui);
        }
        replayDedicatedState(session, ui);
        return true;
    }

    static boolean attachOrStartDedicated(Context ctx, int ownerTermId, Instance inst, AppCatalog.LinuxApp app,
                                          Uri intentData, DedicatedTerminalUi ui) {
        int termId = ui.termId();
        NEXT_TERM_ID.updateAndGet(next -> Math.max(next, termId + 1));
        DedicatedSession existing;
        DedicatedSession created = null;
        synchronized (DEDICATED_SESSIONS) {
            existing = findDedicatedLocked(termId);
            if (existing == null) {
                if (app == null && !TerminalTabsLogic.canAddShell(DEDICATED_SESSIONS, inst.id, ownerTermId)) {
                    return false;
                }
                created = new DedicatedSession(ownerTermId, inst.id, app != null ? app.key : "",
                    app != null ? app.name : I18n.t(S.term_shell_tab, termId), intentData, ui);
                DEDICATED_SESSIONS.add(created);
            } else {
                if (app == null || existing.ownerTermId != ownerTermId || !existing.instanceId.equals(inst.id)
                        || !existing.appKey.equals(app.key)) return false;
                existing.uiRef = new WeakReference<>(ui);
            }
        }

        if (existing != null) {
            replayDedicatedState(existing, ui);
            return true;
        }

        SessionManager.notifyStateChanged();
        ReliabilityUi.maybeWarnHeavyWorkload(ctx);
        // A null script starts an independent interactive shell for a terminal tab.
        String script = app != null ? AppCatalog.buildLaunchScript(ctx, inst, app) : null;
        String launchCmd = app != null ? DesktopEntryLogic.extractExecLine(script, app.execClean) : inst.shell;
        startDedicatedScript(ctx.getApplicationContext(), created, inst, script, launchCmd);
        return true;
    }

    private static void replayDedicatedState(DedicatedSession session, DedicatedTerminalUi ui) {
        if (session.startError != null) {
            ui.onStartFailed(session.startError, session.startErrorToast);
        } else if (session.exited) {
            ui.onExited(session.sigkillIncident);
        } else if (session.pageUrl != null) {
            ui.onReady(session.instanceId, session.pageUrl);
        }
    }

    private static GuestLaunchSpec buildStandaloneSpec(Context appCtx, Instance inst) {
        List<String> sysBinds = new ArrayList<>(2);
        String nixBind = SharedNixStore.sharedNixBindSpec(appCtx, inst.rootfsDir());
        if (nixBind != null) sysBinds.add(nixBind);
        String sshBind = InstanceProvisioner.sharedSshBindSpec(appCtx, inst);
        if (sshBind != null) sysBinds.add(sshBind);
        String[] fallbackBinds = GuestConfigLogic.mergeBinds(sysBinds, inst.effectiveBinds(appCtx));
        return new GuestLaunchSpec(inst.rootfsPath, inst.shell, fallbackBinds,
            inst.fakeRoot, inst.effectiveUsername(), false, null);
    }

    private static void startDedicatedScript(Context appCtx, DedicatedSession sess, Instance inst,
                                             String script, String launchCmd) {
        final String srcLabel = (sess.title != null && !sess.title.isEmpty())
            ? sess.title
            : ((sess.appKey != null && !sess.appKey.isEmpty()) ? sess.appKey : I18n.t(S.rel_src_terminal));
        LinuxService.ensureInstanceRunning(appCtx, inst.id, ok -> {
            if (sess.cleaned.get()) return;
            if (!ok && !SessionManager.isRunning(inst.id)) {
                String status = I18n.t(S.term_start_failed);
                String toast = I18n.t(S.term_err_open_instance);
                synchronized (sess.lock) {
                    sess.exited = true;
                    sess.startError = status;
                    sess.startErrorToast = toast;
                }
                AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                    "Dedicated terminal failed to open instance: " + srcLabel);
                SessionManager.notifyStateChanged();
                DedicatedTerminalUi ui = sess.currentAliveUi();
                if (ui != null) ui.onStartFailed(status, toast);
                return;
            }
            Thread spawner = new Thread(() -> {
                if (sess.cleaned.get()) return;
                try {
                    SessionManager.InstanceSession runningSess = SessionManager.getRunningSession(inst.id);
                    if (runningSess != null) {
                        runningSess.ensureRuntimeHealthy(appCtx, 1500);
                    }
                    if (sess.cleaned.get()) return;
                    GuestLaunchSpec spec = runningSess != null ? runningSess.captureLaunchSpec(appCtx) : null;
                    if (spec == null) spec = buildStandaloneSpec(appCtx, inst);
                    GuestFsSync.syncGuestTimezone(appCtx, new File(spec.rootfsPath));
                    GuestProcessLauncher.SpawnedProcess proc = GuestProcessLauncher.spawnPty(appCtx, spec, script, 80, 24);
                    if (proc == null) {
                        String status = I18n.t(S.term_start_failed);
                        synchronized (sess.lock) {
                            sess.exited = true;
                            sess.startError = status;
                        }
                        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                            "Dedicated terminal spawn failed: " + srcLabel);
                        SessionManager.notifyStateChanged();
                        DedicatedTerminalUi ui = sess.currentAliveUi();
                        if (ui != null) ui.onStartFailed(status, null);
                        return;
                    }

                    int fd = proc.fd;
                    int pid = proc.pid;
                    final long startElapsedMs = SystemClock.elapsedRealtime();
                    final TermServer ts;
                    synchronized (sess.lock) {
                        if (sess.cleaned.get()) {
                            PtyBridge.killGroup(pid, true);
                            PtyBridge.closeFd(fd);
                            return;
                        }
                        ts = new TermServer(appCtx.getAssets(), fd);
                        sess.fd = fd;
                        sess.pid = pid;
                        sess.server = ts;
                        sess.pageUrl = ts.pageUrl();
                        sess.userStopped = false;
                    }

                    AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                        "Opened dedicated terminal: " + srcLabel + " (pid=" + pid + ")");
                    ts.setOnExit(() -> {
                        int fdToClose;
                        synchronized (sess.lock) {
                            if (sess.server != ts) return;
                            sess.exited = true;
                            sess.server = null;
                            fdToClose = sess.fd;
                            sess.fd = -1;
                        }
                        ts.close();
                        long detailed = PtyBridge.waitPidDetailed(pid);
                        sess.pid = -1;
                        if (fdToClose >= 0) PtyBridge.closeFd(fdToClose);
                        long uptimeMs = Math.max(0L, SystemClock.elapsedRealtime() - startElapsedMs);
                        int rc = PtyBridge.exitCodeOf(detailed);
                        boolean wasSignaled = PtyBridge.wasSignaled(detailed);
                        int sig = AppLogStore.signalNumberOf(rc, wasSignaled);
                        boolean userStop = sess.userStopped || ReliabilityMonitor.wasRecentlyUserKilled(pid);
                        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                            "Dedicated terminal exited: " + srcLabel + " ("
                            + AppLogStore.formatExitDetails(pid, rc, wasSignaled, sig, uptimeMs, userStop) + ")");
                        if (rc != 0 && !userStop) {
                            List<String> tailLines = DiagnosticsLogic.extractBoundedTailLines(
                                ts.recentTextTail(4096), AppLogStore.MAX_ABNORMAL_EXIT_TAIL_LINES,
                                AppLogStore.MAX_ABNORMAL_EXIT_LINE_CHARS);
                            AppLogStore.recordAbnormalExit(
                                inst.id, srcLabel, pid, rc, wasSignaled, sig, uptimeMs, launchCmd, tailLines);
                            int appLogStart = Math.max(0, tailLines.size() - 15);
                            for (int i = appLogStart; i < tailLines.size(); i++) {
                                AppLogStore.append(inst.id, AppLogStore.CAT_APP, srcLabel, tailLines.get(i));
                            }
                        }
                        ReliabilityMonitor.Incident inc = null;
                        if (rc == 137 && !userStop) {
                            inc = ReliabilityMonitor.recordSigkill(
                                appCtx, srcLabel, inst.id, detailed, true, false, ts.recentTextTail(2048));
                        }
                        synchronized (sess.lock) { sess.sigkillIncident = inc; }
                        SessionManager.notifyStateChanged();
                        DedicatedTerminalUi curUi = sess.currentAliveUi();
                        if (curUi != null) {
                            curUi.onExited(inc);
                        }
                    });

                    SessionManager.notifyStateChanged();
                    DedicatedTerminalUi ui = sess.currentAliveUi();
                    if (ui != null && !sess.exited) ui.onReady(inst.id, sess.pageUrl);
                } catch (Throwable t) {
                    Log.e(TAG, "startDedicatedScript failed for " + srcLabel, t);
                    String errMsg = (t.getMessage() != null && !t.getMessage().isEmpty())
                        ? t.getMessage() : t.getClass().getSimpleName();
                    AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                        "Dedicated terminal start failed (" + srcLabel + "): " + errMsg);
                    String status = I18n.t(S.term_start_failed_detail, t.getMessage());
                    synchronized (sess.lock) {
                        sess.exited = true;
                        sess.startError = status;
                    }
                    SessionManager.notifyStateChanged();
                    DedicatedTerminalUi ui = sess.currentAliveUi();
                    if (ui != null) ui.onStartFailed(status, null);
                }
            }, "StartDedicatedTerm-" + sess.termId);
            spawner.setDaemon(true);
            spawner.start();
        });
    }

    /** Dropping a WebView never stops its PTY or detaches a newer UI. */
    static void detachDedicatedUi(DedicatedTerminalUi ui) {
        synchronized (DEDICATED_SESSIONS) {
            DedicatedSession session = findDedicatedLocked(ui.termId());
            if (session != null && session.uiRef != null && session.uiRef.get() == ui) {
                session.uiRef = null;
            }
        }
    }

    static List<TerminalActivity.DedicatedTerminalInfo> listDedicatedTerminals(String instIdFilter) {
        List<TerminalActivity.DedicatedTerminalInfo> out = new ArrayList<>();
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession e = it.next();
                if (e.cleaned.get()) {
                    it.remove();
                    continue;
                }
                if (e.exited) {
                    if (e.currentAliveUi() == null) it.remove();
                    continue;
                }
                if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(e.instanceId)) continue;
                out.add(new TerminalActivity.DedicatedTerminalInfo(e.termId, e.instanceId, e.appKey, e.title, e.pid));
            }
        }
        return out;
    }

    static int[] dedicatedTerminalPids() {
        List<Integer> pids = new ArrayList<>();
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession e = it.next();
                if (e.cleaned.get()) {
                    it.remove();
                    continue;
                }
                if (!e.exited && e.pid > 0) pids.add(e.pid);
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    static DedicatedLaunchTarget findDedicatedForBringToFront(int termId) {
        if (termId <= 0) return null;
        synchronized (DEDICATED_SESSIONS) {
            DedicatedSession session = findDedicatedLocked(termId);
            if (session == null || session.exited) return null;
            DedicatedSession owner = session.ownerTermId == 0 ? session : findDedicatedLocked(session.ownerTermId);
            if (owner == null) return null;
            DedicatedTerminalUi ui = session.currentAliveUi();
            return new DedicatedLaunchTarget(session.ownerTermId, session.instanceId, owner.appKey,
                owner.intentData, ui != null ? ui.activity() : null);
        }
    }

    static boolean closeDedicatedTerminal(int termId) {
        if (termId <= 0) return false;
        List<DedicatedSession> removed = new ArrayList<>();
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession e = it.next();
                // Closing one shell never closes its siblings. A CLI document owns its children.
                if (e.closesWith(termId)) {
                    removed.add(e);
                    it.remove();
                }
            }
        }
        if (removed.isEmpty()) return false;
        for (DedicatedSession session : removed) {
            DedicatedTerminalUi ui = session.currentAliveUi();
            session.closeAsync();
            if (ui != null) ui.closeFromManager();
        }
        SessionManager.notifyStateChanged();
        return true;
    }
}
