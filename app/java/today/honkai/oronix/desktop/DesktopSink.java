package today.honkai.oronix.desktop;

import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;

/** MAIN owns the sink. Only the token crosses to the serial IPC worker. */
final class DesktopSink {
    private enum Ipc { IDLE, STARTING, LISTENING }

    private final Executor worker, main;
    private final LongConsumer stopIpc;
    private final Runnable resetWm;
    private volatile long token;
    private Ipc ipc = Ipc.IDLE;
    private boolean connected;

    DesktopSink(Executor worker, Executor main, LongConsumer stopIpc, Runnable resetWm) {
        this.worker = worker;
        this.main = main;
        this.stopIpc = stopIpc;
        this.resetWm = resetWm;
    }

    long token() { return token; }
    boolean listening() { return ipc == Ipc.LISTENING; }
    boolean connected() { return connected; }

    boolean opened(long next) {
        // Native replacement can fail on either side of closing the old sink.
        // Keep its token for the caller's normal, owner-checked teardown.
        if (next <= 0) return false;
        close();
        token = next;
        return true;
    }

    void startIpc(BooleanSupplier currentHost, LongFunction<String> bind, Consumer<String> done) {
        long owner = token;
        if (owner == 0 || ipc != Ipc.IDLE || !currentHost.getAsBoolean()) return;
        ipc = Ipc.STARTING;
        worker.execute(() -> {
            if (token != owner) return;
            String error = tryBind(owner, bind);
            if (token != owner) return; // close already queued the matching stop
            if (error != null) stopIpc.accept(owner);
            main.execute(() -> {
                if (token != owner) return;
                ipc = error == null ? Ipc.LISTENING : Ipc.IDLE;
                if (error != null) connected = false;
                if (currentHost.getAsBoolean()) done.accept(error);
                else retire(owner);
            });
        });
    }

    private static String tryBind(long owner, LongFunction<String> bind) {
        try {
            return bind.apply(owner);
        } catch (RuntimeException e) {
            return "ipc_bind_failed";
        }
    }

    // A manual client can complete HELLO before the worker posts bind success.
    boolean clientState(boolean value) {
        if (ipc == Ipc.IDLE) return false;
        connected = value;
        return true;
    }

    private void retire(long owner) {
        // Queue behind even an in-flight bind. Never read the next token at execution time.
        if (ipc != Ipc.IDLE) worker.execute(() -> stopIpc.accept(owner));
        ipc = Ipc.IDLE;
        connected = false;
    }

    long close() {
        long old = token;
        token = 0;
        if (old > 0) {
            retire(old);
            resetWm.run();
        }
        return old;
    }
}
