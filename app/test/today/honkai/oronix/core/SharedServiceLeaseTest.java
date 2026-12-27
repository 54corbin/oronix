package today.honkai.oronix.core;

public final class SharedServiceLeaseTest {
    private static int passed;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }

    private static void unexpectedStop() {
        throw new AssertionError("unexpected native stop");
    }

    private static void testFailedRestart() {
        SharedServiceLease lease = new SharedServiceLease();
        check(lease.acquire("A", () -> true), "A starts");
        lease.markStopped();
        check(!lease.isRunning() && lease.hasHolders(), "failed restart retains A");
        check(lease.acquire("B", () -> true), "B restarts");
        check(lease.isRunning() && lease.holderCount() == 2, "both instances hold leases");
        lease.release("B", SharedServiceLeaseTest::unexpectedStop);
        lease.release("B", SharedServiceLeaseTest::unexpectedStop);
        check(lease.holderCount() == 1 && lease.isRunning(), "A still running after B exits twice");
        int[] stops = {0};
        lease.release("A", () -> {
            check(!lease.isRunning(), "withdrawn from hot paths before stop");
            stops[0]++;
        });
        lease.release("A", SharedServiceLeaseTest::unexpectedStop);
        check(!lease.hasHolders() && !lease.isRunning() && stops[0] == 1, "last release stops once");
    }

    private static void testRollbackAndReacquire() {
        SharedServiceLease lease = new SharedServiceLease();
        check(!lease.acquire("A", () -> false) && !lease.hasHolders(), "initial failure");
        check(lease.acquire("A", () -> true), "A starts");
        check(lease.acquire("A", () -> { throw new AssertionError("duplicate start"); }),
            "already running");
        check(lease.holderCount() == 1, "duplicate acquire idempotent");
        lease.markStopped();
        check(!lease.acquire("A", () -> false) && lease.holderCount() == 1, "retain old holder");
        check(!lease.acquire("B", () -> false) && lease.holderCount() == 1, "drop failed new holder");
        try {
            lease.acquire("C", () -> {
                lease.markStarted();
                throw new IllegalStateException();
            });
            throw new AssertionError("starter failure swallowed");
        } catch (IllegalStateException expected) {
            check(!lease.isRunning() && lease.holderCount() == 1, "exception rolls back C");
        }
        check(lease.acquire("A", () -> true) && lease.holderCount() == 1, "A restores service");
        lease.markStopped();
        lease.release("A", SharedServiceLeaseTest::unexpectedStop);
        check(!lease.hasHolders(), "last release while stopped");
    }

    private static void testSuccessfulRestart() {
        SharedServiceLease lease = new SharedServiceLease();
        lease.acquire("A", () -> true);
        lease.markStopped();
        lease.markStarted();
        check(lease.acquire("B", () -> false), "restart already restored service");
        lease.release("A", SharedServiceLeaseTest::unexpectedStop);
        check(lease.isRunning() && lease.holderCount() == 1, "B keeps service alive");
        lease.release("B", () -> {});
        check(!lease.isRunning() && !lease.hasHolders(), "no leaked lease");
    }

    public static void main(String[] args) {
        testFailedRestart();
        testRollbackAndReacquire();
        testSuccessfulRestart();
        System.out.println("SharedServiceLeaseTest: all " + passed + " checks passed");
    }
}
