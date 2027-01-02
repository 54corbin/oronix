package today.honkai.oronix.platform;

import static today.honkai.oronix.platform.SessionManager.SESSIONS;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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

        private final Session shell;

        private SharedTerminalInfo(Session shell, int pid) {
            this.shell = shell;
            this.instanceId = shell.instanceId;
            this.instanceName = shell.title;
            this.pid = pid;
        }

        public boolean current() {
            synchronized (SESSIONS) { return shell.open(); }
        }

        public void close() { stop(shell); }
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
        final int ownerTermId;
        final String instanceId;
        final String appKey;
        final Uri intentData;
        final Activity aliveActivity;

        DedicatedLaunchTarget(int termId, String instanceId, String appKey, Uri intentData, Activity aliveActivity) {
            this.ownerTermId = termId;
            this.instanceId = instanceId;
            this.appKey = appKey;
            this.intentData = intentData;
            this.aliveActivity = aliveActivity;
        }
    }

    // Both kinds stay registered through rollback or reader completion, including
    // asynchronous user stops. Only a dedicated UI can retain a settled snapshot.
    private enum Phase { WAITING, STARTING, OPEN, STOPPING, SETTLED }

    private static final class Session extends SessionTasks.Task {
        String title;
        final String appKey;
        TerminalTabsLogic.Session tab;
        final Uri intentData;
        final List<WeakReference<SharedTerminalUi>> attached = new ArrayList<>();
        Phase phase = Phase.WAITING;
        WeakReference<DedicatedTerminalUi> ui = new WeakReference<>(null);
        Consumer<DedicatedTerminalUi> snapshot;
        GuestProcess process;
        TermServer server;

        Session(String instanceId, String title, String appKey, Uri data) {
            super(instanceId);
            this.title = title;
            this.appKey = appKey;
            this.intentData = data;
        }

        @Override void requestStop() { stop(this); }

        boolean open() {
            return phase == Phase.OPEN && owner.current(instanceId) && pid() > 0 && server.isOpen();
        }

        void remove() {
            if (owner == null) SESSIONS.drop(this);
            else owner.remove(this);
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
                    if (phase == Phase.OPEN && !open()) return;
                }
                if (target.isAlive()) event.accept(target);
            });
        }
    }

    private TerminalSessionManager() {}

    // Under the lifecycle lock, a dedicated launch is either pending or belongs to one session.
    private static List<Session> terminals() {
        List<Session> all = SESSIONS.waiting(Session.class);
        for (SessionManager.InstanceSession owner : SESSIONS.snapshotOwned()) {
            all.addAll(owner.tasks.snapshot(Session.class));
        }
        return all;
    }

    static void detachSharedUi(SharedTerminalUi ui) {
        synchronized (SESSIONS) {
            for (Session s : terminals()) s.attached.removeIf(ref -> ref.get() == ui || ref.get() == null);
        }
    }

    static Activity findAliveSharedActivity(String instId) {
        SessionManager.InstanceSession owner = SessionManager.getRunningSession(instId);
        if (owner == null) return null;
        synchronized (SESSIONS) {
            for (Session s : owner.tasks.snapshot(Session.class)) {
                if (s.token != 0 || !s.open()) continue;
                for (WeakReference<SharedTerminalUi> ref : s.attached) {
                    SharedTerminalUi ui = ref.get();
                    if (ui != null && ui.isAlive()) return ui.activity();
                }
            }
        }
        return null;
    }

    private static void sharedUi(Session s, Consumer<SharedTerminalUi> action) {
        List<SharedTerminalUi> targets = new ArrayList<>();
        synchronized (SESSIONS) {
            for (WeakReference<SharedTerminalUi> ref : s.attached) {
                SharedTerminalUi ui = ref.get();
                if (ui != null && ui.isAlive()) targets.add(ui);
            }
        }
        targets.forEach(action);
    }

    // Shared opens are serialized by the service worker.
    public static String ensureSharedTerminal(Context ctx, SessionManager.InstanceSession owner) {
        if (ctx == null || owner == null) return null;
        Session shell;
        synchronized (SESSIONS) {
            for (Session s : owner.tasks.snapshot(Session.class)) {
                if (s.token == 0 && s.open()) return s.server.pageUrl();
            }
            shell = new Session(owner.id, owner.label, null, null);
            if (!owner.tasks.admit(shell)) return null;
            shell.phase = Phase.STARTING;
        }
        return start(ctx.getApplicationContext(), shell, owner, null, null);
    }

    /** A delayed URL can attach only to its original, still published transport. */
    static boolean attachSharedUi(SharedTerminalUi ui, String url) {
        SessionManager.InstanceSession owner = SessionManager.getRunningSession(ui.instanceId());
        if (owner == null) return false;
        synchronized (SESSIONS) {
            for (Session s : owner.tasks.snapshot(Session.class)) {
                if (s.token != 0 || !s.open() || !s.server.pageUrl().equals(url)) continue;
                s.attached.add(new WeakReference<>(ui));
                return true;
            }
        }
        return false;
    }

    /** A recreated or reordered document can only reattach to its original request. */
    static boolean attachDedicatedUi(int termId, Uri document, DedicatedTerminalUi ui) {
        Runnable replay;
        synchronized (SESSIONS) {
            Session s = dedicated(termId);
            if (s == null || s.tab != null || s.phase == Phase.STOPPING || !Objects.equals(document, s.intentData)
                    || (s.owner != null && !s.owner.current(s.instanceId))) return false;
            s.ui = new WeakReference<>(ui);
            replay = s.delivery();
        }
        replay.run();
        return true;
    }

    static int startDedicated(Context ctx, Instance inst, AppCatalog.LinuxApp app,
                              Uri intentData, DedicatedTerminalUi ui) {
        // Shared shells are admitted directly with token zero. Dedicated documents
        // retain their submission token through binding, exit and UI recreation.
        Session s = new Session(inst.id, app.name, app.key, intentData);
        s.ui = new WeakReference<>(ui);
        SESSIONS.submit(s);
        return launchDedicated(ctx, inst, app, s);
    }

    // Under SESSIONS. Binding moves requests between collections, not between tab positions.
    private static List<TerminalTabsLogic.Session> liveTabs() {
        List<TerminalTabsLogic.Session> tabs = new ArrayList<>();
        for (Session s : terminals()) {
            if (s.tab != null && s.phase != Phase.STOPPING && s.phase != Phase.SETTLED
                    && (s.owner == null || s.owner.current(s.instanceId))
                    && (s.phase != Phase.OPEN || s.open())) tabs.add(s.tab);
        }
        tabs.sort(java.util.Comparator.comparingInt(tab -> tab.termId));
        return tabs;
    }

    static TerminalTabsLogic restoreTabs(String instance, int owner, int requested) {
        synchronized (SESSIONS) {
            return TerminalTabsLogic.restore(liveTabs(), instance, owner, requested);
        }
    }

    static void rememberSelection(String instance, int owner, int selected) {
        synchronized (SESSIONS) {
            TerminalTabsLogic.rememberSelection(liveTabs(), instance, owner, selected);
        }
    }

    static boolean reattachShell(String instance, int owner, int id, DedicatedTerminalUi ui) {
        Runnable replay;
        synchronized (SESSIONS) {
            Session s = dedicated(id);
            if (s == null || s.tab == null || !s.tab.isShellOf(instance, owner)
                    || !liveTabs().contains(s.tab)) return false;
            s.ui = new WeakReference<>(ui);
            replay = s.delivery();
        }
        replay.run();
        return true;
    }

    static int startShell(Context ctx, Instance inst, int owner) {
        Session s = new Session(inst.id, null, "", null);
        synchronized (SESSIONS) {
            if (owner != 0) {
                Session document = dedicated(owner);
                if (document == null || document.tab != null || document.phase == Phase.STOPPING
                        || !inst.id.equals(document.instanceId)
                        || (document.owner != null && !document.owner.current(inst.id))) return 0;
            }
            if (!TerminalTabsLogic.canAddShell(liveTabs(), inst.id, owner)) return 0;
            SESSIONS.submit(s);
            s.tab = new TerminalTabsLogic.Session(s.token, inst.id, owner);
            s.title = I18n.t(S.term_shell_tab, s.token);
        }
        return launchDedicated(ctx, inst, null, s);
    }

    private static int launchDedicated(Context ctx, Instance inst, AppCatalog.LinuxApp app, Session s) {
        Context appCtx = ctx.getApplicationContext();
        SessionManager.notifyStateChanged();
        try {
            ReliabilityUi.maybeWarnHeavyWorkload(ctx);
            LinuxService.ensureInstanceRunning(appCtx, inst.id, owner -> {
                synchronized (SESSIONS) {
                    if (s.phase != Phase.WAITING) return;
                    if (owner != null && owner.tasks.admit(s)) s.phase = Phase.STARTING;
                }
                if (s.owner == null) {
                    failed(s, null, I18n.t(S.term_err_open_instance));
                    return;
                }
                try {
                    Thread worker = new Thread(() -> start(appCtx, s, owner, inst, app),
                        "StartDedicatedTerm-" + s.token);
                    worker.setDaemon(true);
                    worker.start();
                } catch (Throwable error) {
                    failed(s, error, null);
                }
            });
        } catch (Throwable error) {
            failed(s, error, null);
        }
        return s.token;
    }

    private static String start(Context ctx, Session s, SessionManager.InstanceSession owner,
                                Instance inst, AppCatalog.LinuxApp app) {
        GuestProcess child = null;
        TermServer server = null;
        String url;
        Runnable ready;
        try {
            String script = app == null ? null : AppCatalog.buildLaunchScript(ctx, inst, app);
            String command = app == null ? (inst == null ? "" : inst.shell) : DesktopEntryLogic.extractExecLine(script, app.execClean);
            GuestLaunchSpec spec = owner.resources.display().prepareTerminal() ? owner.captureLaunchSpec(ctx) : null;
            if (spec != null) GuestFsSync.syncGuestTimezone(ctx, new File(spec.rootfsPath));
            Supplier<GuestProcess> launch = spec == null ? null
                : GuestProcessLauncher.preparePty(ctx, spec, script, 80, 24);
            if (launch != null && starting(s)) {
                child = launch.get();
            }
            if (child == null) {
                failed(s, null, null);
                return null;
            }
            GuestProcess process = child;
            synchronized (SESSIONS) {
                if (starting(s)) s.process = process;
            }
            if (s.process == null) {
                child.close();
                failed(s, null, null);
                return null;
            }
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
                if (starting(s)) {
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
            (s.token == 0 ? "Opened terminal session" : "Opened dedicated terminal: " + s.title)
                + " (pid=" + child.pid() + ")");
        SessionManager.notifyStateChanged();
        ready.run();
        return url;
    }

    private static boolean starting(Session s) {
        synchronized (SESSIONS) { return s.phase == Phase.STARTING && s.owner.current(s.instanceId); }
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
                stopped || !owner.current() || ReliabilityMonitor.wasRecentlyUserKilled(process.pid()));
        } finally {
            server.close();
            ReliabilityMonitor.Incident result = incident;
            settle(s, ui -> ui.onExited(result));
        }
    }

    private static ReliabilityMonitor.Incident recordExit(Context ctx, Session s, int pid,
            TermServer server, long started, String command, long status, boolean userStop) {
        int rc = PtyBridge.exitCodeOf(status);
        String label = s.token == 0 || s.title == null || s.title.isEmpty()
            ? I18n.t(S.rel_src_terminal) : s.title;
        if (s.token != 0) {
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
        if (s.token == 0 && inc != null && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
            sharedUi(s, ui -> ui.onSigkill(inc));
        }
        return inc;
    }

    private static void settle(Session s, Consumer<DedicatedTerminalUi> result) {
        Runnable delivery;
        synchronized (SESSIONS) {
            s.process = null;
            s.server = null;
            if (s.token == 0 || s.phase == Phase.STOPPING || (s.tab != null && s.ui.get() == null)) {
                s.remove();
                s.snapshot = null;
            } else {
                s.snapshot = result;
            }
            s.phase = Phase.SETTLED;
            delivery = s.delivery();
        }
        s.done.complete(null);
        if (s.token == 0) sharedUi(s, SharedTerminalUi::onExited);
        SessionManager.notifyStateChanged();
        delivery.run();
    }

    private static boolean stop(Session s) {
        GuestProcess process;
        DedicatedTerminalUi ui;
        List<Session> children = new ArrayList<>();
        synchronized (SESSIONS) {
            if (s.phase == Phase.STOPPING || (s.phase == Phase.SETTLED && s.snapshot == null)) return false;
            // A queued instance callback owns no resources. Waiting for it here
            // would block the very service worker that must dispatch it.
            if (s.phase == Phase.WAITING || s.phase == Phase.SETTLED) {
                s.remove();
                s.done.complete(null);
            }
            s.phase = Phase.STOPPING;
            if (s.token != 0 && s.tab == null) {
                for (Session child : terminals()) {
                    if (child.tab != null && child.tab.closesWith(s.token)) children.add(child);
                }
            }
            process = s.process;
            ui = s.ui.get();
            s.snapshot = null;
        }
        children.forEach(TerminalSessionManager::stop);
        if (process != null && process.requestStop()) ReliabilityMonitor.markUserKilledPid(process.pid());
        if (s.token == 0) sharedUi(s, SharedTerminalUi::closeUi);
        if (ui != null && ui.isAlive()) ui.closeFromManager();
        SessionManager.notifyStateChanged();
        return true;
    }

    private static Session dedicated(int termId) {
        if (termId > 0) for (Session s : terminals()) if (s.token == termId) return s;
        return null;
    }

    static void detachDedicatedUi(int termId, DedicatedTerminalUi ui, boolean userFinished) {
        Session s;
        synchronized (SESSIONS) {
            s = dedicated(termId);
            if (s == null || s.ui.get() != ui) return;
            s.ui.clear();
            if (s.tab != null && s.phase == Phase.SETTLED) userFinished = true;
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
            int owner = s.tab == null ? termId : s.tab.ownerTermId;
            if (owner != 0 && owner != termId) {
                s = dedicated(owner);
                if (s == null || s.phase == Phase.STOPPING) return null;
            }
            DedicatedTerminalUi ui = s.ui.get();
            Activity act = ui != null && ui.isAlive() ? ui.activity() : null;
            return new DedicatedLaunchTarget(owner, s.instanceId, s.appKey, s.intentData, act);
        }
    }

    public static List<SharedTerminalInfo> listSharedTerminals(String filter) {
        List<SharedTerminalInfo> out = new ArrayList<>();
        synchronized (SESSIONS) {
            for (Session s : terminals()) {
                if (s.token != 0 || !s.open()) continue;
                if (filter != null && !filter.isEmpty() && !filter.equals(s.instanceId)) continue;
                int pid = s.pid();
                if (pid > 0) out.add(new SharedTerminalInfo(s, pid));
            }
        }
        return out;
    }

    static List<TerminalActivity.DedicatedTerminalInfo> listDedicatedTerminals(String filter) {
        List<TerminalActivity.DedicatedTerminalInfo> out = new ArrayList<>();
        synchronized (SESSIONS) {
            for (Session s : terminals()) {
                if (s.token == 0 || s.phase == Phase.STOPPING || s.phase == Phase.SETTLED
                        || (s.owner != null && !s.owner.current(s.instanceId))) continue;
                if (filter != null && !filter.isEmpty() && !filter.equals(s.instanceId)) continue;
                out.add(new TerminalActivity.DedicatedTerminalInfo(s.token, s.instanceId, s.appKey, s.title, s.pid()));
            }
        }
        return out;
    }

    static int[] terminalPids() {
        synchronized (SESSIONS) {
            return terminals().stream().mapToInt(Session::pid).filter(pid -> pid > 0).toArray();
        }
    }
}
