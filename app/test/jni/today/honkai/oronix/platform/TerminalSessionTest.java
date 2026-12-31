package today.honkai.oronix.platform;

import android.app.Activity;
import android.content.res.AssetManager;
import android.net.Uri;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.platform.SessionManager.InstanceSession;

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

        int start(String script) {
            return TerminalSessionManager.startDedicated(this, instance, new AppCatalog.LinuxApp(script), null, this);
        }

        boolean reattach(int id) { return TerminalSessionManager.attachDedicatedUi(id, null, this); }

        String next() throws Exception {
            String event = events.poll(3, TimeUnit.SECONDS);
            check(event != null, "missing terminal event");
            return event;
        }
    }

    static void run(GuestLaunchSpec spec) throws Exception {
        Ui first = new Ui();
        String instance = first.instanceId();
        InstanceSession owner = new InstanceSession(instance, spec);
        try {
            int id = first.start("printf last-part; exit 37");
            String event = first.next();
            if (event.startsWith("http:")) event = first.next();
            check("exit".equals(event), "fast child stayed ready");
            AppLogStore.AbnormalExitRecord report = AppLogStore.recentAbnormalExits(1).get(0);
            check(report.exitCode == 37 && report.tailLines.contains("last-part"), "lost terminal status or tail");
            TerminalSessionManager.detachDedicatedUi(id, first, false);
            TerminalSessionManager.listDedicatedTerminals(instance);
            Ui next = new Ui();
            check(next.reattach(id), "original document could not reattach");
            check("exit".equals(next.next()), "lost exit during recreation");
            TerminalSessionManager.detachDedicatedUi(id, next, true);

            Ui failed = new Ui() {
                @Override public AssetManager getAssets() { throw new IllegalStateException("injected"); }
            };
            id = failed.start("read -r input");
            check("failed".equals(failed.next()), "post-fork failure was not reported");
            TerminalSessionManager.detachDedicatedUi(id, failed, false);
            check(next.reattach(id), "original document could not reattach");
            check("failed".equals(next.next()), "failure became a normal exit");
            TerminalSessionManager.detachDedicatedUi(id, next, true);

            id = first.start("read -r input");
            String url = first.next();
            check(url.startsWith("http:"), "terminal did not start");
            int pid = TerminalSessionManager.terminalPids()[0];
            TerminalSessionManager.detachDedicatedUi(id, first, false);
            check(next.reattach(id), "original document could not reattach");
            check(url.equals(next.next()), "reconnect opened a different terminal");
            check(!TerminalSessionManager.attachDedicatedUi(id, new Uri(), first), "wrong document took session");
            TerminalSessionManager.detachDedicatedUi(id, first, true);
            String shared = TerminalSessionManager.ensureSharedTerminal(first, owner);
            check(shared != null && shared.equals(
                TerminalSessionManager.ensureSharedTerminal(first, owner)), "shared shell not reused");
            check(TerminalSessionManager.attachSharedUi(first, shared), "live shared URL rejected");
            check(TerminalSessionManager.terminalPids().length == 2, "stale detach closed live child");
            TerminalSessionManager.SharedTerminalInfo oldShell = TerminalSessionManager.listSharedTerminals(instance).get(0);
            check(TerminalSessionManager.findAliveSharedActivity(instance) == first, "shared UI not attached");

            BlockingQueue<Runnable> posted = new LinkedBlockingQueue<>();
            Ui delayed = new Ui() {
                @Override public void runOnUiThread(Runnable event) { posted.add(event); }
            };
            int pending = delayed.start("read -r input");
            Runnable stale = posted.take();
            int cancelled = delayed.start("exit 1");
            Runnable cancelledStart = posted.take();
            check(TerminalSessionManager.closeDedicatedTerminal(cancelled), "queued close rejected");
            check("closed".equals(delayed.next()), "queued UI not closed");

            InstanceSession other = new InstanceSession("other", spec);
            String otherUrl = TerminalSessionManager.ensureSharedTerminal(first, other);
            check(otherUrl != null && !otherUrl.equals(shared), "sessions shared a transport");
            owner.stop();
            check(Files.notExists(Path.of("/proc/" + pid)), "instance close left a child");
            check(List.of(first.next(), first.next()).containsAll(List.of("closed", "exit")), "shared UI lost close or exit");
            check("closed".equals(next.next()), "dedicated UI not closed");
            check(otherUrl.equals(TerminalSessionManager.ensureSharedTerminal(first, other)), "stopped other owner");
            check(TerminalSessionManager.terminalPids().length == 1, "teardown left a child");
            other.stop();

            InstanceSession replacement = new InstanceSession(instance, spec);
            Ui fresh = new Ui();
            check(!fresh.reattach(id), "restoring a closed document relaunched the old script");
            String newUrl = TerminalSessionManager.ensureSharedTerminal(fresh, replacement);
            check(newUrl != null && TerminalSessionManager.attachSharedUi(fresh, newUrl), "replacement shell missing");
            check(!TerminalSessionManager.attachSharedUi(first, shared), "accepted expired shared URL");
            check(TerminalSessionManager.ensureSharedTerminal(first, owner) == null, "old owner reopened a shell");
            oldShell.close();
            cancelledStart.run();
            stale.run();
            posted.take().run();
            check("failed".equals(delayed.next()), "stale callback attached to replacement");
            TerminalSessionManager.detachDedicatedUi(pending, delayed, true);
            check(!oldShell.current() && newUrl.equals(TerminalSessionManager.ensureSharedTerminal(fresh, replacement))
                && fresh.events.isEmpty() && TerminalSessionManager.terminalPids().length == 1,
                "late request affected new generation");

            CompletableFuture<Void> created = new CompletableFuture<>(), release = new CompletableFuture<>();
            Ui starting = new Ui() {
                @Override public AssetManager getAssets() {
                    created.complete(null);
                    release.join();
                    return super.getAssets();
                }
            };
            starting.start("read -r input");
            created.get(3, TimeUnit.SECONDS);
            AppLaunchLifecycle<GuestProcess> gui = SessionManager.SESSIONS.submit(new AppLaunchLifecycle<>(
                SessionManager.SESSIONS, instance, "gui", GuestProcess::requestStop,
                token -> { throw new AssertionError("aborted published process"); }));
            check(gui.claim() && gui.bind(replacement.tasks) && gui.beginSpawn(() -> () -> {}), "GUI not admitted");
            GuestProcess child = GuestProcessLauncher.preparePipe(first, spec, "while :; do :; done").get();
            check(gui.publish(child, () -> {}), "GUI not published");
            CompletableFuture<Void> stopped = CompletableFuture.runAsync(replacement::stop);
            try {
                check("closed".equals(starting.next()), "stop did not detach UI");
                check("closed".equals(fresh.next()), "did not signal all terminals before waiting");
                CompletableFuture.supplyAsync(child::awaitExit).get(3, TimeUnit.SECONDS);
                child.finishOutput();
                gui.finish();
                check(!stopped.isDone(), "instance stop skipped in-flight fork");
            } finally {
                release.complete(null);
            }
            stopped.get(3, TimeUnit.SECONDS);
            check(TerminalSessionManager.terminalPids().length == 0, "late child published after stop");
        } finally {
            for (InstanceSession session : SessionManager.SESSIONS.snapshotRunning()) session.stop();
        }
        System.out.println("PASS 3L: PTY replay, session isolation, stale callbacks and joint GUI/terminal teardown");
    }
}
