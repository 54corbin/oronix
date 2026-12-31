package today.honkai.oronix.platform;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Run just the teardown on a dedicated thread so an idle pool worker cannot look like a blocked join. */
final class TeardownCheck {
    private final FutureTask<Void> drain;
    private final Thread worker;

    TeardownCheck(Runnable teardown) {
        drain = new FutureTask<>(teardown, null);
        worker = new Thread(drain, "Test-Teardown");
        worker.setDaemon(true);
        worker.start();
    }

    void waitsFor(Runnable release, String message) throws Exception {
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (worker.getState() != Thread.State.WAITING) {
                if (drain.isDone()) {
                    drain.get();
                    throw new AssertionError(message);
                }
                if (System.nanoTime() >= deadline) throw new AssertionError("Teardown never blocked: " + message);
                Thread.yield();
            }
        } finally {
            release.run();
        }
        drain.get(3, TimeUnit.SECONDS);
    }
}
