package today.honkai.oronix.core;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.core.BridgeEndpointRegistry.Registration;

public final class BridgeEndpointRegistryTest {
    private static int passed;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }

    private static boolean unexpectedStart() {
        throw new AssertionError("unexpected bridge start");
    }

    private static void unexpectedStop() {
        throw new AssertionError("unexpected bridge stop");
    }

    private static void checkIdle(BridgeEndpointRegistry<Object> registry) {
        check(!registry.hasHolders() && !registry.isBridgeRunning(), "no lease or running bridge");
        check(registry.activeCount() == 0 && registry.snapshotAll().isEmpty(), "no endpoints");
    }

    private static void testFirstAndLastHolder() {
        BridgeEndpointRegistry<Object> registry = new BridgeEndpointRegistry<>();
        Object a = new Object(), b = new Object();
        int[] starts = {0}, stops = {0};
        Registration<Object> first = registry.commitRegister("A", a, () -> true, () -> ++starts[0] == 1);
        Registration<Object> second = registry.commitRegister("B", b, () -> true,
            BridgeEndpointRegistryTest::unexpectedStart);
        check(first.accepted && first.startedBridge && first.replaced == null, "first starts");
        check(second.accepted && !second.startedBridge && starts[0] == 1, "second shares");
        check(registry.activeCount() == 2 && registry.isBridgeRunning(), "both endpoints active");
        check(registry.detachForUnregister("A") == a && !registry.isEndpointActive(a), "withdraw A");
        check(!registry.finishUnregister("A", BridgeEndpointRegistryTest::unexpectedStop), "B remains");
        check(registry.detachForUnregister("B") == b, "withdraw B");
        check(registry.activeCount() == 0 && registry.hasHolders() && registry.isBridgeRunning(),
            "last accept thread may still be joining");
        check(registry.finishUnregister("B", () -> stops[0]++), "last holder stops");
        check(!registry.finishUnregister("B", BridgeEndpointRegistryTest::unexpectedStop), "idempotent");
        check(stops[0] == 1, "one stop");
        checkIdle(registry);
    }

    private static void testRejectedAndFailedStarts() {
        BridgeEndpointRegistry<Object> registry = new BridgeEndpointRegistry<>();
        boolean[] enabled = {true};
        Object a = new Object();
        check(enabled[0] && registry.detachForReplace("A") == null, "initial check passed");
        enabled[0] = false;
        Registration<Object> disabled = registry.commitRegister("A", a, () -> enabled[0],
            BridgeEndpointRegistryTest::unexpectedStart);
        check(!disabled.accepted && !disabled.startedBridge && disabled.replaced == null,
            "kill-switch before commit");
        checkIdle(registry);
        check(!registry.commitRegister("A", a, () -> true, () -> false).accepted, "start refused");
        checkIdle(registry);
        try {
            registry.commitRegister("A", a, () -> true, () -> { throw new IllegalStateException(); });
            throw new AssertionError("starter failure swallowed");
        } catch (IllegalStateException expected) {
            checkIdle(registry);
        }
        check(registry.commitRegister("A", a, () -> true, () -> true).startedBridge, "retry starts");
        check(!registry.commitRegister("B", new Object(), () -> false,
            BridgeEndpointRegistryTest::unexpectedStart).accepted, "disabled also rejects second holder");
        check(registry.detachForReplace("A") == a && registry.hasHolders(), "rebind retains lease");
        check(!registry.commitRegister("A", new Object(), () -> false,
            BridgeEndpointRegistryTest::unexpectedStart).accepted, "rebind rejected");
        check(registry.finishUnregister("A", () -> {}), "abandoned rebind releases retained lease");
        checkIdle(registry);
    }

    private static void testConcurrentReplacement() throws Exception {
        BridgeEndpointRegistry<Object> registry = new BridgeEndpointRegistry<>();
        Object a = new Object(), b = new Object();
        AtomicInteger starts = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(2);
        FutureTask<Registration<Object>> other = new FutureTask<>(() -> {
            registry.detachForReplace("A");
            ready.countDown();
            ready.await();
            return registry.commitRegister("A", b, () -> true, () -> starts.incrementAndGet() == 1);
        });
        new Thread(other, "competing-registration").start();
        registry.detachForReplace("A");
        ready.countDown();
        check(ready.await(5, TimeUnit.SECONDS), "both registrations prepared");
        Registration<Object> left = registry.commitRegister("A", a, () -> true,
            () -> starts.incrementAndGet() == 1);
        Registration<Object> right = other.get(5, TimeUnit.SECONDS);
        check(left.accepted && right.accepted && left.startedBridge != right.startedBridge,
            "exactly one registration starts the bridge");
        Object winner = left.startedBridge ? b : a;
        Object retired = left.startedBridge ? a : b;
        check((left.startedBridge ? right : left).replaced == retired, "caller receives retired endpoint");
        check(registry.isEndpointActive(winner) && !registry.isEndpointActive(retired),
            "retired workers cannot use the new endpoint");
        check(registry.activeCount() == 1 && starts.get() == 1, "one active endpoint and one start");
        check(registry.detachForReplace("A") == winner, "detach before socket rebind");
        check(registry.commitRegister("A", a, () -> true,
            BridgeEndpointRegistryTest::unexpectedStart).accepted, "rebind shares original lease");
        registry.detachForUnregister("A");
        check(registry.finishUnregister("A", () -> {}), "one release sufficient after replacement");
        checkIdle(registry);
    }

    private static void testDisconnectReconnect() {
        BridgeEndpointRegistry<Object> registry = new BridgeEndpointRegistry<>();
        Object a = new Object(), b = new Object();
        registry.commitRegister("A", a, () -> true, () -> true);
        registry.commitRegister("B", b, () -> true, BridgeEndpointRegistryTest::unexpectedStart);
        List<Object> before = registry.snapshotActive();
        List<Object> disconnected = registry.disconnectAll();
        check(before.equals(List.of(a, b)) && disconnected.equals(before), "independent snapshots");
        check(registry.activeCount() == 0 && registry.snapshotActive().isEmpty(), "no active endpoints");
        check(!registry.isEndpointActive("A") && !registry.isEndpointActive(b), "both checks inactive");
        check(registry.hasHolders() && registry.isBridgeRunning(), "disconnected leases retained");
        check(registry.reconnectAll() && !registry.reconnectAll(), "reconnect reports transition once");
        check(registry.activeCount() == 2 && registry.isEndpointActive("B")
            && registry.isEndpointActive(a), "both active again");
        registry.disconnectAll();
        registry.detachForUnregister("A");
        registry.finishUnregister("A", BridgeEndpointRegistryTest::unexpectedStop);
        check(registry.snapshotAll().equals(List.of(b)) && disconnected.size() == 2, "stable snapshot");
        registry.detachForUnregister("B");
        check(registry.finishUnregister("B", () -> {}), "last disconnected holder stops");
        check(!registry.reconnectAll(), "no resurrection");
        checkIdle(registry);
    }

    private static void testRegistrationDuringTeardown(String nextId) {
        BridgeEndpointRegistry<Object> registry = new BridgeEndpointRegistry<>();
        Object next = new Object();
        registry.commitRegister("A", new Object(), () -> true, () -> true);
        registry.detachForUnregister("A");
        check(registry.commitRegister(nextId, next, () -> true,
            BridgeEndpointRegistryTest::unexpectedStart).accepted, "register during join");
        registry.finishUnregister("A", BridgeEndpointRegistryTest::unexpectedStop);
        check(registry.isBridgeRunning() && registry.hasHolders() && registry.isEndpointActive(next),
            "late finish leaves new endpoint running");
        registry.detachForUnregister(nextId);
        check(registry.finishUnregister(nextId, () -> {}), "new endpoint owns last release");
        checkIdle(registry);
    }

    private static void testReplacementAfterDisconnect() {
        BridgeEndpointRegistry<String> registry = new BridgeEndpointRegistry<>();
        String first = new String("endpoint"), second = new String("endpoint");
        registry.commitRegister("A", first, () -> true, () -> true);
        registry.disconnectAll();
        Registration<String> result = registry.commitRegister("A", second, () -> true,
            BridgeEndpointRegistryTest::unexpectedStart);
        check(result.replaced == first && registry.isEndpointActive("A"), "replacement starts connected");
        check(!registry.isEndpointActive((Object) first) && registry.isEndpointActive((Object) second),
            "equal endpoints distinguished by identity");
        check(!registry.reconnectAll(), "disconnected state belongs to the retired endpoint");
        registry.detachForUnregister("A");
        check(registry.finishUnregister("A", () -> {}), "replacement shares the original lease");
    }

    public static void main(String[] args) throws Exception {
        testFirstAndLastHolder();
        testRejectedAndFailedStarts();
        testConcurrentReplacement();
        testDisconnectReconnect();
        testRegistrationDuringTeardown("B");
        testRegistrationDuringTeardown("A");
        testReplacementAfterDisconnect();
        System.out.println("BridgeEndpointRegistryTest: all " + passed + " checks passed");
    }
}
