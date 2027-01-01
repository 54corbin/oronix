package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import today.honkai.oronix.platform.WaylandSession.Binding;
import today.honkai.oronix.platform.WaylandSession.Launch;

public final class WaylandSessionTest {
    private static final String RT = "/managed:/run/user/0";
    private static final String HOST = "/wl/wayland-0";
    private static final String SOCKET = HOST + ":/run/user/0/wayland-0";
    private static final String CUSTOM = "/other:/run/user/0/wayland-0/:ro";
    private static int checks;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }

    private static Binding binding(boolean runtime, boolean leased, List<String> system, String... user) {
        return WaylandSession.binding(SessionResourceStack.mergeBinds(new ArrayList<>(system), user), runtime, leased, HOST);
    }

    private static void projections() {
        check(binding(true, true, List.of(RT, SOCKET), CUSTOM) == Binding.BUILTIN,
            "system socket wins over user bind to the same guest path");
        check(binding(true, false, List.of(RT), CUSTOM) == Binding.CUSTOM, "effective custom socket");
        check(binding(true, false, List.of(RT), SOCKET) == Binding.MISSING, "no borrowed lease");
        for (String[] user : List.of(new String[]{CUSTOM, SOCKET}, new String[]{SOCKET, CUSTOM})) {
            String[] merged = SessionResourceStack.mergeBinds(new ArrayList<>(List.of(RT)), user);
            check(merged.length == 2 && merged[1].equals(user[0]), "keep only the first user socket");
        }
        check(binding(true, true, List.of(RT)) == Binding.MISSING, "lease alone");
        check(binding(true, true, List.of(SOCKET)) == Binding.MISSING, "no runtime projection");
        check(binding(false, false, List.of(), "/user:/run/user/0///:rw") == Binding.CUSTOM,
            "user runtime without a compositor lease");
        check(binding(false, false, List.of(), "/user:/run/user/0:ro") == Binding.CUSTOM,
            "user runtime without a lease");
        WaylandSession custom = new WaylandSession(Binding.CUSTOM, () -> true, () -> 8, () -> {
            throw new AssertionError("custom display tried to recover the compositor");
        });
        check(custom.prepareApp("", "").generation == 0 && custom.prepareDesktop() == null,
            "only ordinary apps can use a custom display");
        WaylandSession unbound = new WaylandSession(Binding.MISSING, () -> true, () -> 8, () -> 0);
        check(unbound.prepareTerminal() && !unbound.refresh(8, () -> { throw new AssertionError(); }),
            "CLI without a lease cannot be upgraded by a sibling's recovery");
    }

    private static void launchEnvironment() {
        String user = "/user:/run/user/0";
        for (String[] binds : List.of(new String[]{user}, new String[]{user, CUSTOM}, new String[]{user, SOCKET},
                new String[]{user + ":ro", CUSTOM}, new String[]{RT, CUSTOM}, new String[]{RT, SOCKET})) {
            Binding binding = WaylandSession.binding(binds, binds[0].equals(RT), false, HOST);
            WaylandSession display = new WaylandSession(binding, () -> true, () -> 0, () -> 0);
            GuestLaunchSpec spec = GuestLaunchSpec.forSession("/root", "/bin/sh", binds, true, null, false,
                new GuestLaunchSpec.Endpoints(display.defaultDisplay(binds), null, null, null));
            List<String> shell = List.of(GuestEnvBuilder.build(spec, Map.of(), "", ""));
            boolean socket = binds.length > 1 && binds[1].equals(CUSTOM) && !binds[0].endsWith(":ro");
            check(shell.contains("WAYLAND_DISPLAY=wayland-0") == socket, "effective socket " + List.of(binds));
            if (binds[0].equals(RT)) {
                Map<String, String> activation = GuestEnvBuilder.buildDbusActivationEnv(spec, null, false, false, null);
                check(activation.containsKey("WAYLAND_DISPLAY") == socket, "activation follows the same binding");
            }
        }
    }

    private static void overrides() {
        WaylandSession cli = new WaylandSession(binding(true, false, List.of(RT)), () -> true,
            () -> 9, () -> { throw new AssertionError("unbound GUI attempted recovery"); });
        check(cli.prepareDesktop() == null, "a running sibling cannot supply a desktop");
        String external = "WAYLAND_DISPLAY=other\r\nDISPLAY=:7";
        for (String reset : List.of("unset WAYLAND_DISPLAY\n!DISPLAY", "WAYLAND_DISPLAY=\nDISPLAY=",
                "WAYLAND_DISPLAY=wayland-0\nunset\tDISPLAY",
                "WAYLAND_DISPLAY=/run/user/0/wayland-0\n!DISPLAY")) {
            check(cli.prepareApp(external, reset) == null, reset);
        }
        for (String defaults : List.of("", "GDK_BACKEND=x11\nQT_QPA_PLATFORM=xcb",
                "# DISPLAY=:4\nWAYLAND_DISPLAY=wayland-0", "DISPLAY=stale\n!DISPLAY")) {
            check(cli.prepareApp(defaults, null) == null, "default display " + defaults);
        }
        for (String other : List.of("DISPLAY=remote:2", "WAYLAND_DISPLAY=/custom/wl",
                "DISPLAY=:4\n!WAYLAND_DISPLAY", "unset DISPLAY\nWAYLAND_DISPLAY=wayland-2")) {
            check(cli.prepareApp(other, "").generation == 0, "instance override " + other);
            check(cli.prepareApp("WAYLAND_DISPLAY=wayland-0", other).generation == 0,
                "app override " + other);
        }
    }

    private static void recovery() {
        AtomicLong live = new AtomicLong(1);
        AtomicInteger calls = new AtomicInteger();
        WaylandSession session = new WaylandSession(Binding.BUILTIN, () -> true, live::get, () -> {
            calls.incrementAndGet();
            return live.get();
        });
        Launch first = session.prepareApp(null, null);
        check(first.generation == 1 && first.valid(), "pending launch captures the checked run");
        check(!session.refresh(1, () -> { throw new AssertionError(); }), "initial run already prepared");
        live.set(0);
        check(!first.valid() && !session.isCurrent(1) && !session.sameRun(0), "old DISPLAY invalid immediately");
        check(session.prepareApp("", "") == null && session.prepareDesktop() == null, "recovery failure");
        check(session.prepareTerminal() && calls.get() == 4, "new PTY checks but accepts CLI");
        check(session.prepareApp("DISPLAY=:9", "").valid() && calls.get() == 4, "external GUI while stopped");

        AtomicInteger markers = new AtomicInteger();
        live.set(2); // Another instance's acquire published a replacement.
        check(session.refresh(2, markers::incrementAndGet), "restore old holder");
        check(!session.refresh(2, markers::incrementAndGet) && !session.refresh(1, markers::incrementAndGet)
            && markers.get() == 1, "one refresh per run, no rollback");
        Launch desktop = session.prepareDesktop();
        check(desktop.generation == 2 && desktop.valid() && !first.valid(), "desktop after recovery");
        String intent = desktop.desktopId();
        WaylandSession replacement = new WaylandSession(Binding.BUILTIN, () -> true, live::get, live::get);
        check(session.resolveDesktop(intent) == 2 && session.resolveDesktop(null) == 0, "desktop intent binding");
        check(replacement.resolveDesktop(intent) == 0, "stale desktop intent reused the same compositor run");
        live.set(3);
        check(session.resolveDesktop(intent) == 0, "stale desktop intent crossed runs");
        check(!desktop.valid() && !session.isCurrent(2), "queued desktop and old Xwayland cannot cross runs");
        check(!session.refresh(3, () -> live.set(4)), "stop during marker work cancels respawn");
        check(session.refresh(4, markers::incrementAndGet) && markers.get() == 2, "successor can restore");
        WaylandSession late = new WaylandSession(Binding.BUILTIN, () -> true, live::get, () -> 3);
        check(late.prepareDesktop() == null && late.prepareApp("", "") == null,
            "an old health result cannot borrow the live generation");
    }

    private static void concurrentRefresh() throws Exception {
        AtomicLong live = new AtomicLong(1);
        WaylandSession session = new WaylandSession(Binding.BUILTIN, () -> true, live::get, live::get);
        live.set(2);
        CountDownLatch writing = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        CompletableFuture<Boolean> publication = CompletableFuture.supplyAsync(() -> session.refresh(2, () -> {
            writing.countDown();
            release.join();
        }));
        check(writing.await(5, TimeUnit.SECONDS), "publication is writing markers");
        CompletableFuture<Boolean> demand = CompletableFuture.supplyAsync(() ->
            session.refresh(2, () -> { throw new AssertionError("duplicate marker write"); }));
        release.complete(null);
        check(publication.get(5, TimeUnit.SECONDS) && !demand.get(5, TimeUnit.SECONDS),
            "publication and demand share one refresh");
    }

    private static void cancellation() throws Exception {
        InstanceLifecycleState<Object> sessions = new InstanceLifecycleState<>();
        Object original = new Object();
        sessions.beginStart("A");
        sessions.commitStart("A", original);
        CountDownLatch checking = new CountDownLatch(1);
        CompletableFuture<Long> ready = new CompletableFuture<>();
        AtomicLong live = new AtomicLong(5);
        WaylandSession session = new WaylandSession(Binding.BUILTIN,
            () -> sessions.getRunningSession("A") == original, live::get, () -> {
                checking.countDown();
                return ready.join();
            });
        Launch queued = session.prepareApp("", "DISPLAY=:7");
        CompletableFuture<Launch> pending = CompletableFuture.supplyAsync(session::prepareDesktop);
        check(checking.await(5, TimeUnit.SECONDS), "desktop entered health check");
        sessions.beginStop("A");
        sessions.finishStop("A", original);
        sessions.beginStart("A");
        sessions.commitStart("A", new Object());
        ready.complete(5L);
        check(pending.get(5, TimeUnit.SECONDS) == null && !queued.valid(), "replacement with same id and run");
        check(!session.prepareTerminal() && !session.isCurrent(5), "detached session cannot spawn");
        live.set(6);
        check(!session.refresh(6, () -> { throw new AssertionError(); }), "detached callback ignored");
    }

    public static void main(String[] args) throws Exception {
        projections();
        launchEnvironment();
        overrides();
        recovery();
        concurrentRefresh();
        cancellation();
        System.out.println("WaylandSessionTest: " + checks + " passed");
    }
}
