package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import today.honkai.oronix.platform.AppLaunchLifecycle.Request;

public final class AppLaunchLifecycleTest {
    private static void check(boolean condition, String msg) {
        if (!condition) throw new AssertionError(msg);
    }

    private static Request<String> prepare(AppLaunchLifecycle<String> launches, String id) {
        Request<String> r = launches.claim(launches.submit(id, "editor").token);
        check(launches.bind(r), "bind failed");
        return r;
    }

    private static void testCancellation() {
        List<String> actions = new ArrayList<>();
        AppLaunchLifecycle<String> launches = new AppLaunchLifecycle<>(actions::add);
        int queued = launches.submit("A", "editor").token;
        check(launches.cancel(queued) && launches.claim(queued) == null, "cancelled command executed");
        check(!launches.fail(queued), "service abort after cancel reported failure");
        int starting = launches.submit("A", "editor").token;
        Request<String> r = launches.claim(starting);
        check(launches.claim(starting) == null, "duplicate service command");
        check(launches.cancel(starting) && !launches.bind(r), "cancelled starter acquired a session");
        r = prepare(launches, "A");
        check(launches.cancel(r.token) && !launches.beginSpawn(r, () -> {
            throw new AssertionError("window registration after cancellation");
        }), "cancelled probe led to fork");
        r = prepare(launches, "A");
        check(launches.beginSpawn(r, () -> () -> actions.add("revoke")), "spawn rejected");
        check(launches.cancel(r.token) && !launches.cancel(r.token), "duplicate stop accepted");
        check(!launches.publish(r, "child", () -> actions.add("reader")), "cancelled spawn published");
        check(!launches.fail(r.token) && !launches.active(r), "cancelled spawn reported failure");
        check(actions.equals(List.of("revoke")), "expected exactly one revoke and no reader");
    }

    private static void testFailuresAndSuccess() {
        List<String> actions = new ArrayList<>();
        AppLaunchLifecycle<String> launches = new AppLaunchLifecycle<>(actions::add);
        Request<String> r = prepare(launches, "A");
        launches.beginSpawn(r, () -> () -> actions.add("fork failed"));
        check(launches.fail(r.token) && !launches.fail(r.token), "duplicate launch failure");
        r = prepare(launches, "A");
        launches.beginSpawn(r, () -> () -> actions.add("reader failed"));
        try {
            launches.publish(r, "child", () -> { throw new IllegalStateException("injected"); });
            throw new AssertionError("reader unexpectedly started");
        } catch (IllegalStateException expected) {
            check(launches.running(null).isEmpty() && launches.fail(r.token), "unstarted reader published");
        }
        r = prepare(launches, "A");
        launches.beginSpawn(r, () -> () -> actions.add("launcher"));
        check(launches.publish(r, "launcher", () -> {}), "launcher missing");
        check(!launches.fail(r.token), "late service failure retired running child");
        check(launches.exited(r, true), "success lost");
        launches.finish(r);
        check(!launches.cancel(r.token), "success not retired");
        check(actions.equals(List.of("fork failed", "reader failed")), "lost successful window registration");
        launches.cancel(r);
        launches.cancel(r);
        check(actions.equals(List.of("fork failed", "reader failed", "launcher")),
            "cancel while waiting for a background window must revoke once");
    }

    private static void testInstanceDrain() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        AppLaunchLifecycle<String> launches = new AppLaunchLifecycle<>(child -> {
            check(child.equals("first"), "stopped another instance");
            stopped.countDown();
        });
        Request<String> a = prepare(launches, "A");
        Request<String> b = prepare(launches, "B");
        Request<String> creating = prepare(launches, "A");
        int next = launches.submit("A", "next").token;
        launches.beginSpawn(a, () -> () -> {});
        launches.beginSpawn(b, () -> () -> {});
        launches.beginSpawn(creating, () -> () -> {});
        launches.publish(a, "first", () -> {});
        launches.publish(b, "second", () -> {});
        CompletableFuture<Void> drain = CompletableFuture.runAsync(() -> launches.stopAll("A", token -> {
            check(token == creating.token, "wrong abort");
            aborted.countDown();
        }));
        check(stopped.await(2, TimeUnit.SECONDS) && aborted.await(2, TimeUnit.SECONDS), "stop not dispatched");
        check(!drain.isDone(), "teardown did not wait");
        check(!launches.exited(a, true), "lost user stop");
        launches.finish(a);
        check(!drain.isDone(), "teardown did not wait for rollback");
        check(!launches.publish(creating, "late", () -> {}), "late spawn attached");
        check(!launches.fail(creating.token), "late spawn failed twice");
        drain.get(2, TimeUnit.SECONDS);
        check(launches.running(null).equals(List.of("second")), "cross-instance teardown");
        check(launches.claim(next) != null, "next service command lost");
    }

    public static void main(String[] args) throws Exception {
        testCancellation();
        testFailuresAndSuccess();
        testInstanceDrain();
        System.out.println("AppLaunchLifecycleTest passed");
    }
}
