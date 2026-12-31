package today.honkai.oronix.desktop;

import java.util.ArrayList;
import java.util.List;

public final class DesktopSinkTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        List<Long> stops = new ArrayList<>();
        DesktopSink sink = new DesktopSink(stops::add);
        long old = (1L << 32) + 1;
        check(sink.opened(old) && !sink.opened(0), "replacement failed");
        check(sink.close() == old && stops.equals(List.of(old)), "old owner available for IPC and sink close");
        check(sink.close() == 0 && stops.size() == 1, "repeated teardown");

        sink.opened(old);
        check(sink.opened(2) && sink.token() == 2, "replacement succeeded");
        check(stops.equals(List.of(old, old)), "old IPC retired before path lookup or bind");
        check(sink.close() == 2 && stops.equals(List.of(old, old, 2L)), "only the new owner remains");
        System.out.println("DesktopSinkTest passed");
    }
}
