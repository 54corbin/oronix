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
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;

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
        void onExited();
        void onSigkill(ReliabilityMonitor.Incident inc);
    }

    interface DedicatedTerminalUi {
        Activity activity();
        boolean isAlive();
        void onReady(String instanceId, String pageUrl);
        void onStartFailed(String statusText, String toastText);
        void onExited(ReliabilityMonitor.Incident sigkillIncident);
        void closeFromManager();
    }

    static final class DedicatedLaunchTarget {
        final int termId;
        final String instanceId;
        final String appKey;
        final Uri intentData;
        final Activity aliveActivity;

        DedicatedLaunchTarget(int termId, String instanceId, String appKey, Uri intentData, Activity aliveActivity) {
            this.termId = termId;
            this.instanceId = instanceId;
            this.appKey = appKey;
            this.intentData = intentData;
            this.aliveActivity = aliveActivity;
        }
    }

    // Both kinds stay registered through rollback or reader completion, including
    // asynchronous user stops. Only a dedicated UI can retain a settled snapshot.
    private enum Phase { WAITING, STARTING, OPEN, STOPPING, SETTLED }

    private static final class Session {
        final int termId; // zero for the shared shell
        final String instanceId, title, appKey;
        final Uri intentData;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        Phase phase = Phase.WAITING;
        WeakReference<DedicatedTerminalUi> ui = new WeakReference<>(null);
        Consumer<DedicatedTerminalUi> snapshot;
        GuestProcess process;
        TermServer server;

        Session(int termId, String instanceId, String title, String appKey, Uri data) {
            this.termId = termId;
            this.instanceId = instanceId;
            this.title = title;
            this.appKey = appKey;
            this.intentData = data;
        }

        int pid() {
            return process != null && !process.hasExited() ? process.pid() : -1;
        }

        // Capture both identities under SESSIONS. A delayed ready event must not
        // overwrite exit, or target an Activity that has since been replaced.
        Runnable delivery() {
            DedicatedTerminalUi target = ui.get();
            Consumer<DedicatedTerminalUi> event = snapshot;
            if (target == null || event == null) return () -> {};
            return () -> target.activity().runOnUiThread(() -> {
                synchronized (SESSIONS) {
                    if (ui.get() != target || snapshot != event) return;
                    if (phase == Phase.OPEN && (pid() <= 0 || !server.isOpen())) return;
                }
                if (target.isAlive()) event.accept(target);
            });
        }
    }

    private static final AtomicInteger NEXT_TERM_ID = new AtomicInteger(1);
    private static final List<Session> SESSIONS = new ArrayList<>();
    private static final List<SharedTerminalUi> SHARED_UIS = new ArrayList<>();

    private TerminalSessionManager() {}

    static int allocateTermId() {
        return NEXT_TERM_ID.getAndIncrement();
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

    private static void sharedUi(String id, Consumer<SharedTerminalUi> action) {
        List<SharedTerminalUi> targets = new ArrayList<>();
        synchronized (SHARED_UIS) {
            SHARED_UIS.removeIf(ui -> !ui.isAlive());
            for (SharedTerminalUi ui : SHARED_UIS) {
                if (id.equals(ui.instanceId())) targets.add(ui);
            }
        }
        targets.forEach(action);
    }

    // The service worker serializes shared-shell opens. Do not hold the registry
    // across display recovery, filesystem operations, fork, or socket setup.
    public static String ensureSharedTerminal(Context ctx, SessionManager.InstanceSession owner) {
        if (ctx == null || owner == null) return null;
        Session shell;
        synchronized (SESSIONS) {
            if (owner.closed) return null;
            for (Session s : SESSIONS) {
                if (s.termId == 0 && owner.id.equals(s.instanceId) && s.phase == Phase.OPEN
                        && s.pid() > 0) return s.server.pageUrl();
            }
            shell = new Session(0, owner.id, owner.label, null, null);
            shell.phase = Phase.STARTING;
            SESSIONS.add(shell);
        }
        return start(ctx.getApplicationContext(), shell, owner, null, null);
    }

    /** Called on MAIN after the service posts an open result. A URL identifies
     * one transport, including when another shell already replaced it. */
    static boolean attachSharedUi(SharedTerminalUi ui, String url) {
        synchronized (SESSIONS) {
            for (Session s : SESSIONS) {
                if (s.termId != 0 || s.phase != Phase.OPEN || !s.instanceId.equals(ui.instanceId())
                        || s.pid() <= 0 || !s.server.isOpen() || !s.server.pageUrl().equals(url)) continue;
                WeakReference<SharedTerminalUi> ref = new WeakReference<>(ui);
                s.done.thenRun(() -> {
                    SharedTerminalUi target = ref.get();
                    if (target != null && target.isAlive()) target.onExited();
                });
                return true;
            }
        }
        return false;
    }

    static void attachOrStartDedicated(Context ctx, int termId, Instance inst, AppCatalog.LinuxApp app,
                                       Uri intentData, DedicatedTerminalUi ui) {
        if (ctx == null || inst == null || app == null || ui == null || termId <= 0) return;
        Session target;
        Runnable replay;
        synchronized (SESSIONS) {
            target = dedicated(termId);
            if (target == null) {
                target = new Session(termId, inst.id, app.name, app.key, intentData);
                replay = null;
                SESSIONS.add(target);
                target.ui = new WeakReference<>(ui);
            } else {
                target.ui = new WeakReference<>(ui);
                replay = target.phase == Phase.STOPPING ? ui::closeFromManager : target.delivery();
            }
        }
        if (replay != null) {
            replay.run();
            return;
        }
        Session s = target;
        Context appCtx = ctx.getApplicationContext();
        SessionManager.notifyStateChanged();
        try {
            ReliabilityUi.maybeWarnHeavyWorkload(ctx);
            LinuxService.ensureInstanceRunning(appCtx, inst.id, ok -> {
                SessionManager.InstanceSession owner = ok ? SessionManager.getRunningSession(inst.id) : null;
                synchronized (SESSIONS) {
                    if (s.phase != Phase.WAITING) return;
                    s.phase = Phase.STARTING;
                }
                if (owner == null) {
                    failed(s, null, I18n.t(S.term_err_open_instance));
                    return;
                }
                try {
                    Thread worker = new Thread(() -> start(appCtx, s, owner, inst, app),
                        "StartDedicatedTerm-" + termId);
                    worker.setDaemon(true);
                    worker.start();
                } catch (Throwable error) {
                    failed(s, error, null);
                }
            });
        } catch (Throwable error) {
            failed(s, error, null);
        }
    }

    private static String start(Context ctx, Session s, SessionManager.InstanceSession owner,
                                Instance inst, AppCatalog.LinuxApp app) {
        GuestProcess child = null;
        TermServer server = null;
        String url;
        Runnable ready;
        try {
            String script = app == null ? null : AppCatalog.buildLaunchScript(ctx, inst, app);
            String command = app == null ? "" : DesktopEntryLogic.extractExecLine(script, app.execClean);
            GuestLaunchSpec spec = owner.resources.display().prepareTerminal() ? owner.captureLaunchSpec(ctx) : null;
            if (spec != null) GuestFsSync.syncGuestTimezone(ctx, new File(spec.rootfsPath));
            Supplier<GuestProcess> launch = spec == null ? null
                : GuestProcessLauncher.preparePty(ctx, spec, script, 80, 24);
            if (launch != null && SessionManager.getRunningSession(s.instanceId) == owner && starting(s)) {
                child = launch.get();
            }
            if (child == null) {
                failed(s, null, null);
                return null;
            }
            GuestProcess process = child;
            server = new TermServer(ctx.getAssets()::open, new TermServer.InputSink() {
                @Override public void onInput(byte[] data) { process.write(data); }
                @Override public void onResize(int cols, int rows) { process.resize(cols, rows); }
            });
            TermServer transport = server;
            process.onExit(transport::endOutput);
            url = server.pageUrl();
            long started = SystemClock.elapsedRealtime();
            Thread reader = new Thread(() -> readTerminal(ctx, s, owner, process, transport, started, command),
                "Terminal-" + process.pid());
            reader.setDaemon(true);
            synchronized (SESSIONS) {
                if (s.phase == Phase.STARTING && !owner.closed) {
                    s.process = process;
                    s.server = server;
                    s.phase = Phase.OPEN;
                    s.snapshot = ui -> ui.onReady(s.instanceId, url);
                    ready = s.delivery();
                    reader.start();
                } else {
                    ready = null;
                }
            }
        } catch (Throwable error) {
            if (server != null) server.close();
            if (child != null) child.close();
            failed(s, error, null);
            return null;
        }
        if (ready == null) {
            server.close();
            child.close();
            failed(s, null, null);
            return null;
        }
        AppLogStore.append(s.instanceId, AppLogStore.CAT_EVENT, "terminal",
            (s.termId == 0 ? "Opened terminal session" : "Opened dedicated terminal: " + s.title)
                + " (pid=" + child.pid() + ")");
        SessionManager.notifyStateChanged();
        ready.run();
        return url;
    }

    private static boolean starting(Session s) {
        synchronized (SESSIONS) { return s.phase == Phase.STARTING; }
    }

    private static void failed(Session s, Throwable error, String toast) {
        if (error != null) Log.e(TAG, "Terminal start failed", error);
        String status = error == null ? I18n.t(S.term_start_failed)
            : I18n.t(S.term_start_failed_detail, error.getMessage());
        settle(s, ui -> ui.onStartFailed(status, toast));
        AppLogStore.append(s.instanceId, AppLogStore.CAT_EVENT, "terminal", status);
    }

    private static void readTerminal(Context ctx, Session s, SessionManager.InstanceSession owner,
                                     GuestProcess process, TermServer server, long started, String command) {
        ReliabilityMonitor.Incident incident = null;
        try {
            try {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = process.read(buffer)) > 0) {
                    server.publishOutput(buffer, 0, n);
                    ReliabilityMonitor.sampleIfStale(ctx);
                }
            } catch (Throwable failure) {
                process.requestStop();
                Log.e(TAG, "Terminal output failed", failure);
            } finally {
                process.finishOutput();
            }
            long status = process.awaitExit();
            boolean stopped;
            synchronized (SESSIONS) { stopped = s.phase == Phase.STOPPING; }
            incident = recordExit(ctx, s, process.pid(), server, started, command, status,
                stopped || owner.closed || ReliabilityMonitor.wasRecentlyUserKilled(process.pid()));
        } finally {
            server.close();
            ReliabilityMonitor.Incident result = incident;
            settle(s, ui -> ui.onExited(result));
        }
    }

    private static ReliabilityMonitor.Incident recordExit(Context ctx, Session s, int pid,
            TermServer server, long started, String command, long status, boolean userStop) {
        int rc = PtyBridge.exitCodeOf(status);
        String label = s.termId == 0 || s.title == null || s.title.isEmpty()
            ? I18n.t(S.rel_src_terminal) : s.title;
        if (s.termId != 0) {
            boolean signaled = PtyBridge.wasSignaled(status);
            int sig = AppLogStore.signalNumberOf(rc, signaled);
            long uptime = Math.max(0L, SystemClock.elapsedRealtime() - started);
            AppLogStore.append(s.instanceId, AppLogStore.CAT_EVENT, "terminal",
                "Dedicated terminal exited: " + label + " ("
                + AppLogStore.formatExitDetails(pid, rc, signaled, sig, uptime, userStop) + ")");
            if (rc != 0 && !userStop) {
                List<String> tail = DiagnosticsLogic.extractBoundedTailLines(server.recentTextTail(4096),
                    AppLogStore.MAX_ABNORMAL_EXIT_TAIL_LINES, AppLogStore.MAX_ABNORMAL_EXIT_LINE_CHARS);
                AppLogStore.recordAbnormalExit(s.instanceId, label, pid, rc, signaled, sig, uptime, command, tail);
                for (int i = Math.max(0, tail.size() - 15); i < tail.size(); i++) {
                    AppLogStore.append(s.instanceId, AppLogStore.CAT_APP, label, tail.get(i));
                }
            }
        } else if (userStop) {
            AppLogStore.append(s.instanceId, AppLogStore.CAT_EVENT, "terminal", "Closed terminal session");
        }
        if (rc != 137 || userStop) return null;
        ReliabilityMonitor.Incident inc = ReliabilityMonitor.recordSigkill(
            ctx, label, s.instanceId, status, true, false, server.recentTextTail(2048));
        if (s.termId == 0 && inc != null && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
            sharedUi(s.instanceId, ui -> ui.onSigkill(inc));
        }
        return inc;
    }

    private static void settle(Session s, Consumer<DedicatedTerminalUi> result) {
        Runnable delivery;
        synchronized (SESSIONS) {
            s.process = null;
            s.server = null;
            if (s.termId == 0 || s.phase == Phase.STOPPING) {
                SESSIONS.remove(s);
                s.snapshot = null;
            } else {
                s.snapshot = result;
            }
            s.phase = Phase.SETTLED;
            delivery = s.delivery();
        }
        s.done.complete(null);
        SessionManager.notifyStateChanged();
        delivery.run();
    }

    private static boolean stop(Session s) {
        GuestProcess process;
        TermServer server;
        DedicatedTerminalUi ui;
        synchronized (SESSIONS) {
            if (s.phase == Phase.STOPPING || !SESSIONS.contains(s)) return false;
            // A queued instance callback owns no resources. Waiting for it here
            // would block the very service worker that must dispatch it.
            if (s.phase == Phase.WAITING || s.phase == Phase.SETTLED) {
                SESSIONS.remove(s);
                s.done.complete(null);
            }
            s.phase = Phase.STOPPING;
            process = s.process;
            server = s.server;
            ui = s.ui.get();
            s.snapshot = null;
        }
        if (process != null && process.requestStop()) ReliabilityMonitor.markUserKilledPid(process.pid());
        if (server != null) CompletableFuture.runAsync(server::close);
        if (ui != null && ui.isAlive()) ui.closeFromManager();
        SessionManager.notifyStateChanged();
        return true;
    }

    public static boolean closeSharedTerminal(String instanceId) {
        Session target = null;
        synchronized (SESSIONS) {
            for (Session s : SESSIONS) {
                if (s.termId == 0 && s.instanceId.equals(instanceId) && s.phase != Phase.STOPPING) target = s;
            }
        }
        if (target == null || !stop(target)) return false;
        sharedUi(instanceId, SharedTerminalUi::closeUi);
        return true;
    }

    static void closeInstanceTerminals(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return;
        List<Session> targets = new ArrayList<>();
        synchronized (SESSIONS) {
            for (Session s : SESSIONS) if (instanceId.equals(s.instanceId)) targets.add(s);
        }
        for (Session s : targets) stop(s);
        sharedUi(instanceId, SharedTerminalUi::closeUi);
        for (Session s : targets) s.done.join();
    }

    private static Session dedicated(int termId) {
        if (termId > 0) for (Session s : SESSIONS) if (s.termId == termId) return s;
        return null;
    }

    static void detachDedicatedUi(int termId, DedicatedTerminalUi ui, boolean userFinished) {
        Session s;
        synchronized (SESSIONS) {
            s = dedicated(termId);
            if (s == null || s.ui.get() != ui) return;
            s.ui.clear();
        }
        if (userFinished) stop(s);
    }

    static boolean closeDedicatedTerminal(int termId) {
        Session s;
        synchronized (SESSIONS) { s = dedicated(termId); }
        return s != null && stop(s);
    }

    static DedicatedLaunchTarget findDedicatedForBringToFront(int termId) {
        synchronized (SESSIONS) {
            Session s = dedicated(termId);
            if (s == null || s.phase == Phase.STOPPING) return null;
            DedicatedTerminalUi ui = s.ui.get();
            Activity act = ui != null && ui.isAlive() ? ui.activity() : null;
            return new DedicatedLaunchTarget(termId, s.instanceId, s.appKey, s.intentData, act);
        }
    }

    public static List<SharedTerminalInfo> listSharedTerminals(String filter) {
        List<SharedTerminalInfo> out = new ArrayList<>();
        synchronized (SESSIONS) {
            for (Session s : SESSIONS) {
                if (s.termId != 0 || s.phase != Phase.OPEN) continue;
                if (filter != null && !filter.isEmpty() && !filter.equals(s.instanceId)) continue;
                int pid = s.pid();
                if (pid > 0) out.add(new SharedTerminalInfo(s.instanceId, s.title, pid));
            }
        }
        return out;
    }

    static List<TerminalActivity.DedicatedTerminalInfo> listDedicatedTerminals(String filter) {
        List<TerminalActivity.DedicatedTerminalInfo> out = new ArrayList<>();
        synchronized (SESSIONS) {
            for (Session s : SESSIONS) {
                if (s.termId == 0 || s.phase == Phase.STOPPING || s.phase == Phase.SETTLED) continue;
                if (filter != null && !filter.isEmpty() && !filter.equals(s.instanceId)) continue;
                out.add(new TerminalActivity.DedicatedTerminalInfo(s.termId, s.instanceId, s.appKey, s.title, s.pid()));
            }
        }
        return out;
    }

    static int[] terminalPids() {
        synchronized (SESSIONS) {
            return SESSIONS.stream().mapToInt(Session::pid).filter(pid -> pid > 0).toArray();
        }
    }
}
