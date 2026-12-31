package today.honkai.oronix.desktop;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

public final class DesktopSinkTest {
    private final ArrayDeque<Runnable> worker = new ArrayDeque<>(), main = new ArrayDeque<>();
    private final List<String> events = new ArrayList<>();
    private final DesktopSink sink = new DesktopSink(worker::add, main::add,
        owner -> events.add("stop " + owner), () -> events.add("reset"));
    private boolean current = true;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private void expect(String... expected) {
        check(events.equals(List.of(expected)), "expected " + List.of(expected) + ", got " + events);
        events.clear();
    }

    private void start(String failure) {
        sink.startIpc(() -> current, owner -> {
            events.add("bind " + owner);
            return failure;
        }, error -> events.add(error == null ? "ready" : error));
    }

    private void replacement() {
        long old = (1L << 32) + 1;
        sink.opened(old);
        start(null);
        start(null);
        check(worker.size() == 1 && events.isEmpty(), "one pending bind, off MAIN");
        worker.remove().run();
        check(!sink.listening() && !sink.connected(), "no metadata before HELLO");
        check(sink.clientState(true), "early manual HELLO");
        main.remove().run();
        check(sink.listening() && sink.connected(), "bind completion preserves early connection");
        expect("bind " + old, "ready");

        check(!sink.opened(0) && sink.close() == old, "failed replacement preserves the owner for teardown");
        check(sink.close() == 0 && !sink.clientState(true), "closed sink rejects late callbacks");
        expect("reset");
        worker.remove().run();
        expect("stop " + old);

        for (String error : List.of("instance_not_running", "ipc_bind_failed")) {
            sink.opened(1);
            start(null);
            worker.remove().run();
            main.remove().run();
            sink.clientState(true);
            check(sink.opened(2) && !sink.connected(), "replacement clears previous connection");
            start(error);
            worker.remove().run();
            worker.remove().run();
            main.remove().run();
            expect("bind 1", "ready", "reset", "stop 1", "bind 2", "stop 2", error);
            check(sink.close() == 2 && worker.isEmpty(), "failed bind already cleaned");
            expect("reset");
        }
    }

    private void cancellation() {
        sink.opened(1);
        start(null);
        sink.opened(2);
        start(null);
        while (!worker.isEmpty()) worker.remove().run();
        expect("reset", "stop 1", "bind 2");
        sink.opened(3);
        start(null);
        while (!worker.isEmpty()) worker.remove().run();
        main.remove().run();
        check(!sink.listening(), "old result cannot complete a newer bind");
        current = false;
        main.remove().run();
        worker.remove().run();
        expect("reset", "stop 2", "bind 3", "stop 3");
        check(!sink.listening() && sink.close() == 3 && worker.isEmpty(), "lost host retains only its sink");
    }

    private void closeDuringBind() {
        sink.opened(5);
        main.add(sink::close);
        sink.startIpc(() -> current, owner -> {
            main.remove().run();
            return null;
        }, events::add);
        worker.remove().run();
        expect("reset");
        worker.remove().run();
        expect("stop 5");
        check(main.isEmpty() && worker.isEmpty(), "in-flight bind retired without publishing success");
    }

    private void retryAfterException() {
        sink.opened(4);
        sink.startIpc(() -> current, owner -> { throw new IllegalStateException(); }, events::add);
        worker.remove().run();
        expect("stop 4");
        main.remove().run();
        expect("ipc_bind_failed");
        start(null);
        worker.remove().run();
        main.remove().run();
        check(sink.listening() && !sink.connected(), "retry waits for new client");
        expect("bind 4", "ready");
    }

    public static void main(String[] args) {
        new DesktopSinkTest().replacement();
        new DesktopSinkTest().cancellation();
        new DesktopSinkTest().closeDuringBind();
        new DesktopSinkTest().retryAfterException();
        System.out.println("DesktopSinkTest passed");
    }
}
