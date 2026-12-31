package today.honkai.oronix.desktop;

import java.util.function.LongConsumer;

/** MAIN owns the sink. Its WM must retire with the token it started under. */
final class DesktopSink {
    private final LongConsumer stopWm;
    private long token;

    DesktopSink(LongConsumer stopWm) { this.stopWm = stopWm; }

    long token() { return token; }

    boolean opened(long next) {
        // Native replacement can fail on either side of closing the old sink.
        // Keep its token for the caller's normal, owner-checked teardown.
        if (next <= 0) return false;
        close();
        token = next;
        return true;
    }

    long close() {
        long old = token;
        token = 0;
        if (old > 0) stopWm.accept(old);
        return old;
    }
}
