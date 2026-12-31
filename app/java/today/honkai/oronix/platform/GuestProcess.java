package today.honkai.oronix.platform;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import today.honkai.oronix.PtyBridge;

/**
 * Owns a direct child and its PTY or pipe from fork through the last I/O operation.
 * One reader drains output and calls finishOutput in finally. A stop only requests
 * termination. It never competes with the waiter for the child's exit status.
 */
public final class GuestProcess implements AutoCloseable {
    private final int pid, fd;
    private final int[] wake;
    private final CompletableFuture<Long> exit = new CompletableFuture<>();
    private final CompletableFuture<Void> outputDone = new CompletableFuture<>();
    private final Object reader = new Object();
    private CompletableFuture<Void> termination;
    private int drainBytes = -1;

    private GuestProcess(int pid, int fd, int[] wake) {
        this.pid = pid;
        this.fd = fd;
        this.wake = wake;
    }

    static GuestProcess adopt(int[] child) {
        if (child == null) return null;
        // JNI returns a complete pair or null and rolls back if allocation fails.
        int fd = child[0], pid = child[1];
        int[] wake = null;
        try {
            wake = PtyBridge.createWakePipe();
            if (wake == null || !PtyBridge.setNonBlocking(fd)) {
                throw new IllegalStateException("Cannot prepare guest I/O");
            }
            GuestProcess process = new GuestProcess(pid, fd, wake);
            Thread waiter = new Thread(process::reap, "GuestWait-" + pid);
            waiter.setDaemon(true);
            waiter.start();
            return process;
        } catch (Throwable failure) {
            // No waiter was started, so ownership has not left this thread.
            if (wake != null) {
                PtyBridge.closeFd(wake[0]);
                PtyBridge.closeFd(wake[1]);
            }
            PtyBridge.terminateChild(pid);
            PtyBridge.waitPidDetailed(pid);
            PtyBridge.closeFd(fd);
            throw failure;
        }
    }

    public int pid() { return pid; }

    public boolean requestStop() {
        synchronized (exit) {
            if (termination != null) return false;
            termination = CompletableFuture.runAsync(() -> PtyBridge.terminateChild(pid));
            return true;
        }
    }

    private void reap() {
        // WNOWAIT keeps the PID reserved until all signals (including escalation)
        // are done. Never block a stop behind a wait for a live child.
        PtyBridge.awaitChildExit(pid);
        synchronized (exit) {
            // Seal signal admission before releasing the PID. Never run exit
            // callbacks under this lock or make UI cancellation wait for them.
            if (termination == null) termination = CompletableFuture.completedFuture(null);
        }
        termination.join();
        long status = PtyBridge.waitPidDetailed(pid);
        // POLLIN interrupts the initial drain. Keep HUP available to cancel a
        // subsequent GUI log stream inherited by a background process.
        synchronized (wake) {
            if (wake[1] >= 0) PtyBridge.writeFd(wake[1], new byte[]{1}, 1);
        }
        exit.complete(status);
    }

    void onExit(Runnable action) { exit.thenRun(action); }

    public boolean hasExited() { return exit.isDone(); }

    public long awaitExit() { return exit.join(); }

    int read(byte[] buffer) {
        synchronized (reader) {
            if (outputDone.isDone()) return -1;
            // A still-writing descendant must not keep a completed launch alive.
            if (drainBytes < 0 && exit.isDone()) drainBytes = PtyBridge.drainLimit(fd);
            if (drainBytes == 0) return -1;
            int n = PtyBridge.readProcess(fd, wake[0], buffer, drainBytes);
            if (drainBytes > 0 && n > 0) drainBytes -= n;
            return n;
        }
    }

    /** Drain a daemon's log on its reader thread, including a final unterminated line.
     * EOF releases only the stream. The caller still observes the actual child exit. */
    public void readLines(Consumer<String> consume) {
        try {
            byte[] buffer = new byte[2048];
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int n;
            while ((n = read(buffer)) > 0) {
                int start = 0;
                for (int i = 0; i < n; i++) {
                    if (buffer[i] != '\n') continue;
                    line.write(buffer, start, i - start);
                    emitLine(line, consume);
                    start = i + 1;
                }
                line.write(buffer, start, n - start);
            }
            if (line.size() > 0) emitLine(line, consume);
        } catch (Throwable failure) {
            requestStop();
            throw failure;
        } finally {
            finishOutput();
        }
    }

    private static void emitLine(ByteArrayOutputStream line, Consumer<String> consume) {
        String text = new String(line.toByteArray(), StandardCharsets.UTF_8).trim();
        line.reset();
        if (!text.isEmpty()) consume.accept(text);
    }

    /** Retain only the requested prefix, but keep draining so a verbose helper can exit. */
    public String readText(int maxBytes) {
        try {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            int n;
            while ((n = read(buffer)) > 0) {
                int remain = maxBytes - text.size();
                if (remain > 0) text.write(buffer, 0, Math.min(n, remain));
            }
            return new String(text.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            finishOutput();
        }
    }

    /** The launcher has been reaped. Keep the read end for its descendants
     * without holding up exit delivery or retaining any signalling authority. */
    void drainInherited(byte[] buffer, IntConsumer consume) {
        synchronized (reader) {
            if (!exit.isDone() || outputDone.isDone()) return;
            PtyBridge.readFd(wake[0], new byte[1]);
            int n;
            while ((n = PtyBridge.readProcess(fd, wake[0], buffer, -1)) > 0) consume.accept(n);
        }
    }

    void cancelOutput() {
        synchronized (wake) {
            if (wake[1] < 0) return;
            PtyBridge.closeFd(wake[1]);
            wake[1] = -1;
        }
    }

    int write(byte[] data) {
        synchronized (outputDone) {
            if (outputDone.isDone() || exit.isDone()) return -1;
            return PtyBridge.writeProcess(fd, wake[0], data);
        }
    }

    void resize(int cols, int rows) {
        synchronized (outputDone) {
            if (!outputDone.isDone() && !exit.isDone()) PtyBridge.setWinsize(fd, cols, rows);
        }
    }

    void finishOutput() {
        cancelOutput();
        synchronized (reader) {
            synchronized (outputDone) {
                if (outputDone.isDone()) return;
                PtyBridge.closeFd(fd);
                PtyBridge.closeFd(wake[0]);
                outputDone.complete(null);
            }
        }
    }

    public void awaitCompletion() {
        awaitExit();
        outputDone.join();
    }

    /** Roll back a launch before handing the stream to its reader. */
    @Override public void close() {
        requestStop();
        finishOutput();
        awaitCompletion();
    }
}
