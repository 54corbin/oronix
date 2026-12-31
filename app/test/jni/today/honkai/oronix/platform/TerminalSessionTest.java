package today.honkai.oronix.platform;

import android.app.Activity;
import android.content.res.AssetManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;

/** Exercise real manager, sockets, Janux and PTY with a host Activity and service boundary. */
final class TerminalSessionTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static class Ui extends Activity implements TerminalSessionManager.DedicatedTerminalUi,
            TerminalSessionManager.SharedTerminalUi {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        final Instance instance = new Instance();

        Ui() { getApplicationInfo().nativeLibraryDir = System.getProperty("oronix.test.libdir"); }

        @Override public Activity activity() { return this; }
        @Override public String instanceId() { return instance.id; }
        @Override public boolean isAlive() { return true; }
        @Override public AssetManager getAssets() { return new AssetManager(); }
        @Override public void onReady(String id, String url) { events.add(url); }
        @Override public void onStartFailed(String text, String toast) { events.add("failed"); }
        @Override public void onExited(ReliabilityMonitor.Incident incident) { events.add("exit"); }
        @Override public void onExited() { events.add("exit"); }
        @Override public void onSigkill(ReliabilityMonitor.Incident incident) { events.add("signal"); }
        @Override public void closeFromManager() { events.add("closed"); }
        @Override public void closeUi() { events.add("closed"); }

        void attach(int id, String script) {
            TerminalSessionManager.attachOrStartDedicated(
                this, id, instance, new AppCatalog.LinuxApp(script), null, this);
        }

        String next() throws Exception {
            String event = events.poll(3, TimeUnit.SECONDS);
            check(event != null, "missing terminal event");
            return event;
        }
    }

    static void run(GuestLaunchSpec spec) throws Exception {
        SessionManager.running = new SessionManager.InstanceSession(spec);
        Ui first = new Ui();
        String instance = first.instanceId();
        try {
            int id = TerminalSessionManager.allocateTermId();
            first.attach(id, "printf last-part; exit 37");
            String event = first.next();
            if (event.startsWith("http:")) event = first.next();
            check("exit".equals(event), "fast child stayed ready");
            AppLogStore.AbnormalExitRecord report = AppLogStore.recentAbnormalExits(1).get(0);
            check(report.exitCode == 37 && report.tailLines.contains("last-part"), "lost terminal status or tail");
            TerminalSessionManager.detachDedicatedUi(id, first, false);
            TerminalSessionManager.listDedicatedTerminals(instance);
            Ui next = new Ui();
            next.attach(id, "read -r input");
            check("exit".equals(next.next()), "lost exit during recreation");
            TerminalSessionManager.detachDedicatedUi(id, next, true);

            Ui failed = new Ui() {
                @Override public AssetManager getAssets() { throw new IllegalStateException("injected"); }
            };
            id = TerminalSessionManager.allocateTermId();
            failed.attach(id, "read -r input");
            check("failed".equals(failed.next()), "post-fork failure was not reported");
            TerminalSessionManager.detachDedicatedUi(id, failed, false);
            next.attach(id, "read -r input");
            check("failed".equals(next.next()), "failure became a normal exit");
            TerminalSessionManager.detachDedicatedUi(id, next, true);

            id = TerminalSessionManager.allocateTermId();
            first.attach(id, "read -r input");
            String url = first.next();
            check(url.startsWith("http:"), "terminal did not start");
            int pid = TerminalSessionManager.terminalPids()[0];
            TerminalSessionManager.detachDedicatedUi(id, first, false);
            next.attach(id, "exit 1");
            check(url.equals(next.next()), "reconnect opened a different terminal");
            TerminalSessionManager.detachDedicatedUi(id, first, true);
            String shared = TerminalSessionManager.ensureSharedTerminal(first, SessionManager.running);
            check(shared != null && shared.equals(
                TerminalSessionManager.ensureSharedTerminal(first, SessionManager.running)), "shared shell not reused");
            check(TerminalSessionManager.attachSharedUi(first, shared), "live shared URL rejected");
            check(TerminalSessionManager.terminalPids().length == 2, "stale detach closed live child");
            TerminalSessionManager.closeInstanceTerminals(instance);
            check(Files.notExists(Path.of("/proc/" + pid)), "instance close left a child");
            check(!TerminalSessionManager.attachSharedUi(first, shared), "accepted expired shared URL");
            check("exit".equals(first.next()), "shared close did not reach attached UI");

            CompletableFuture<Void> created = new CompletableFuture<>(), release = new CompletableFuture<>();
            Ui starting = new Ui() {
                @Override public AssetManager getAssets() {
                    created.complete(null);
                    release.join();
                    return super.getAssets();
                }
            };
            starting.attach(TerminalSessionManager.allocateTermId(), "read -r input");
            created.get(3, TimeUnit.SECONDS);
            CompletableFuture<Void> stopped = CompletableFuture.runAsync(
                () -> TerminalSessionManager.closeInstanceTerminals(instance));
            try {
                check("closed".equals(starting.next()), "stop did not detach UI");
                check(!stopped.isDone(), "instance stop skipped in-flight fork");
            } finally {
                release.complete(null);
            }
            stopped.get(3, TimeUnit.SECONDS);
            check(TerminalSessionManager.terminalPids().length == 0, "late child published after stop");
        } finally {
            TerminalSessionManager.closeInstanceTerminals(instance);
            SessionManager.running = null;
        }
        System.out.println("PASS 3L: terminal rollback, replay, reattach, startup cancellation and instance teardown");
    }
}
