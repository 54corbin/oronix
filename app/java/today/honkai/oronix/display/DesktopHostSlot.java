package today.honkai.oronix.display;

import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Registration changes on MAIN. The compositor captures the original listener before posting. */
final class DesktopHostSlot<T extends DesktopHostSlot.Host> {
    interface Host {
        long ownerToken();
        boolean isDesktopHostAlive();
    }

    private final Executor events;
    private volatile T host;

    DesktopHostSlot(Executor events) { this.events = events; }

    void register(T next) { host = next; }

    void unregister(T old) {
        if (host == old) host = null;
    }

    T active() {
        T h = host;
        return h != null && h.isDesktopHostAlive() ? h : null;
    }

    void post(long token, Consumer<T> event) {
        T source = host;
        if (source == null) return;
        events.execute(() -> {
            if (source == active() && (token == 0 || token == source.ownerToken())) event.accept(source);
        });
    }
}
