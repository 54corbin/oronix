package today.honkai.oronix.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class AppLogStoreTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testSignalAndExitFormatting() {
        checkEq("SIGHUP(1)", AppLogStore.formatSignal(1), "SIGHUP");
        checkEq("SIGINT(2)", AppLogStore.formatSignal(2), "SIGINT");
        checkEq("SIGQUIT(3)", AppLogStore.formatSignal(3), "SIGQUIT");
        checkEq("SIGILL(4)", AppLogStore.formatSignal(4), "SIGILL");
        checkEq("SIGTRAP(5)", AppLogStore.formatSignal(5), "SIGTRAP");
        checkEq("SIGABRT(6)", AppLogStore.formatSignal(6), "SIGABRT");
        checkEq("SIGBUS(7)", AppLogStore.formatSignal(7), "SIGBUS");
        checkEq("SIGFPE(8)", AppLogStore.formatSignal(8), "SIGFPE");
        checkEq("SIGKILL(9)", AppLogStore.formatSignal(9), "SIGKILL");
        checkEq("SIGSEGV(11)", AppLogStore.formatSignal(11), "SIGSEGV");
        checkEq("SIGPIPE(13)", AppLogStore.formatSignal(13), "SIGPIPE");
        checkEq("SIGALRM(14)", AppLogStore.formatSignal(14), "SIGALRM");
        checkEq("SIGTERM(15)", AppLogStore.formatSignal(15), "SIGTERM");
        checkEq("SIGSYS(31)", AppLogStore.formatSignal(31), "SIGSYS");
        checkEq("SIG10", AppLogStore.formatSignal(10), "fallback SIG10");
        checkEq("SIG17", AppLogStore.formatSignal(17), "fallback SIG17");
        checkEq("SIG64", AppLogStore.formatSignal(64), "fallback SIG64");
        checkEq("", AppLogStore.formatSignal(0), "zero signal -> empty");
        checkEq("", AppLogStore.formatSignal(-3), "negative signal -> empty");

        checkEq(6, AppLogStore.signalNumberOf(134, true), "signaled 134 -> 6");
        checkEq(9, AppLogStore.signalNumberOf(137, true), "signaled 137 -> 9");
        checkEq(11, AppLogStore.signalNumberOf(139, true), "signaled 139 -> 11");
        checkEq(0, AppLogStore.signalNumberOf(134, false), "explicit exit 134 -> 0");
        checkEq(0, AppLogStore.signalNumberOf(139, false), "explicit exit 139 -> 0");
        checkEq(0, AppLogStore.signalNumberOf(1, true), "rc <= 128 -> 0");
        checkEq(0, AppLogStore.signalNumberOf(-1, true), "negative rc -> 0");

        checkEq("unknown", AppLogStore.formatUptime(-1L), "negative uptime");
        checkEq("0ms", AppLogStore.formatUptime(0L), "0ms uptime");
        checkEq("44ms", AppLogStore.formatUptime(44L), "44ms uptime");
        checkEq("670ms", AppLogStore.formatUptime(670L), "670ms uptime");
        checkEq("1.0s", AppLogStore.formatUptime(1000L), "1.0s uptime");
        checkEq("19.2s", AppLogStore.formatUptime(19_200L), "19.2s uptime");
        checkEq("3m00s", AppLogStore.formatUptime(180_639L), "3m00s uptime");
        checkEq("1h01m05s", AppLogStore.formatUptime(3_665_000L), "1h01m05s uptime");

        checkEq("pid=3421, rc=139, signaled=true (SIGSEGV(11)), uptime=670ms, userStopped=false",
            AppLogStore.formatExitDetails(3421, 139, true, 11, 670L, false),
            "signaled SIGSEGV exit details");
        checkEq("pid=3383, rc=134, signaled=false, uptime=19.2s, userStopped=false",
            AppLogStore.formatExitDetails(3383, 134, false, 0, 19_200L, false),
            "explicit exit 134 details");
        checkEq("pid=4000, rc=0, signaled=false, uptime=2m05s, userStopped=true",
            AppLogStore.formatExitDetails(4000, 0, false, 0, 125_000L, true),
            "userStopped exit details");
        checkEq("pid=4100, rc=138, signaled=true (SIG10), uptime=44ms, userStopped=false",
            AppLogStore.formatExitDetails(4100, 138, true, 10, 44L, false),
            "fallback signal exit details");
    }

    private static void testRingCapAndFifoEviction() {
        AppLogStore.clearAbnormalExits();
        check(AppLogStore.recentAbnormalExits(5).isEmpty(), "empty ring returns empty");
        check(AppLogStore.recentAbnormalExits(0).isEmpty(), "maxCount=0 returns empty");
        check(AppLogStore.recentAbnormalExits(-2).isEmpty(), "negative maxCount returns empty");

        for (int i = 1; i <= 7; i++) {
            AppLogStore.recordAbnormalExit(
                "inst-" + i, "app-" + i, 1000 + i, 128 + i, i % 2 == 0, i % 2 == 0 ? i : 0,
                i * 100L, "/bin/app-" + i, Collections.singletonList("err-" + i));
        }

        List<AppLogStore.AbnormalExitRecord> all = AppLogStore.recentAbnormalExits(10);
        checkEq(AppLogStore.MAX_ABNORMAL_EXITS, all.size(), "ring capped at 5");
        checkEq("app-3", all.get(0).appName, "FIFO evicted app-1 and app-2");
        checkEq("app-4", all.get(1).appName, "second retained is app-4");
        checkEq("app-5", all.get(2).appName, "third retained is app-5");
        checkEq("app-6", all.get(3).appName, "fourth retained is app-6");
        checkEq("app-7", all.get(4).appName, "newest retained is app-7");
        checkEq(1007, all.get(4).pid, "newest pid matches");
        check(all.get(4).timestampMs > 0L, "timestamp populated");

        List<AppLogStore.AbnormalExitRecord> lastTwo = AppLogStore.recentAbnormalExits(2);
        checkEq(2, lastTwo.size(), "maxCount=2 returns 2 newest");
        checkEq("app-6", lastTwo.get(0).appName, "lastTwo[0] is app-6");
        checkEq("app-7", lastTwo.get(1).appName, "lastTwo[1] is app-7");

        /* Returned collections are immutable */
        boolean listImmutable = false;
        try { all.add(all.get(0)); } catch (UnsupportedOperationException e) { listImmutable = true; }
        check(listImmutable, "recentAbnormalExits list is unmodifiable");

        boolean tailImmutable = false;
        try { all.get(0).tailLines.add("mutated"); } catch (UnsupportedOperationException e) { tailImmutable = true; }
        check(tailImmutable, "tailLines list is unmodifiable");

        /* Record normalizes signalNumber consistently with wasSignaled */
        AppLogStore.AbnormalExitRecord nonSig = new AppLogStore.AbnormalExitRecord(
            1234L, "dev", "WorkBuddy", 200, 134, false, 6, 500L, "wb", null);
        checkEq(0, nonSig.signalNumber, "non-signaled forces signalNumber=0");

        AppLogStore.AbnormalExitRecord derivedSig = new AppLogStore.AbnormalExitRecord(
            1234L, "dev", "kitty", 201, 139, true, 0, 500L, "kitty", null);
        checkEq(11, derivedSig.signalNumber, "signaled derives signalNumber from exitCode when 0");
    }

    private static void testIsolationFromCatAppSpam() {
        AppLogStore.clearAbnormalExits();
        AppLogStore.clear("", AppLogStore.CAT_APP);
        AppLogStore.clear("", AppLogStore.CAT_EVENT);

        AppLogStore.recordAbnormalExit(
            "dev", "kitty", 3421, 139, true, 11, 670L, "/nix/store/abc/bin/kitty",
            Arrays.asList("glfw error", "segfault in mesa"));
        AppLogStore.recordAbnormalExit(
            "dev", "VLC", 3500, 1, false, 0, 44L, "/nix/store/def/bin/vlc --started-from-file",
            Collections.singletonList("libvlc init failed"));

        /* Flood CAT_APP and CAT_EVENT well past MAX_ENTRIES (1000) */
        for (int i = 0; i < 2500; i++) {
            AppLogStore.append("dev", AppLogStore.CAT_APP, "orca", "stdout spam line " + i);
            if (i < 1500) {
                AppLogStore.append("dev", AppLogStore.CAT_EVENT, "orca", "event spam line " + i);
            }
        }
        AppLogStore.clear("dev", AppLogStore.CAT_APP);
        AppLogStore.clear("", AppLogStore.CAT_EVENT);

        List<AppLogStore.AbnormalExitRecord> exits = AppLogStore.recentAbnormalExits(5);
        checkEq(2, exits.size(), "abnormal exits survive CAT_APP/CAT_EVENT flood and clear");
        checkEq("kitty", exits.get(0).appName, "first crash preserved");
        checkEq(Arrays.asList("glfw error", "segfault in mesa"), exits.get(0).tailLines, "kitty tail preserved");
        checkEq("VLC", exits.get(1).appName, "second crash preserved");
        checkEq(Collections.singletonList("libvlc init failed"), exits.get(1).tailLines, "VLC tail preserved");
    }

    private static void testLineAndCommandBounding() {
        AppLogStore.clearAbnormalExits();
        StringBuilder longCmd = new StringBuilder("\u001b]0;title\u0007\u001b[31m/bin/tool\u001b[0m --arg=\tval\nnext ");
        for (int i = 0; i < 400; i++) longCmd.append('a');

        List<String> inputLines = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            if (i == 20) {
                inputLines.add("   \t  ");
                continue;
            }
            if (i == 34) {
                StringBuilder longLine = new StringBuilder("\u001b[33moverwrite\r");
                for (int j = 0; j < 350; j++) longLine.append('z');
                inputLines.add(longLine.toString());
            } else {
                inputLines.add("\u001b[32mline-" + i + "\u001b[0m\u0007");
            }
        }

        AppLogStore.recordAbnormalExit(
            "dev\nfake", "app\tname\u0007", 500, 1, false, 0, 12L, longCmd.toString(), inputLines);
        /* Mutating caller list after recording must not affect stored record */
        inputLines.clear();

        List<AppLogStore.AbnormalExitRecord> exits = AppLogStore.recentAbnormalExits(5);
        checkEq(1, exits.size(), "1 record stored");
        AppLogStore.AbnormalExitRecord rec = exits.get(0);
        checkEq("dev fake", rec.instanceId, "instanceId single-line sanitized");
        checkEq("app name", rec.appName, "appName control chars sanitized");
        checkEq(AppLogStore.MAX_ABNORMAL_EXIT_CMD_CHARS, rec.launchCmd.length(), "launchCmd bounded to max chars");
        check(rec.launchCmd.endsWith("..."), "overlong launchCmd ends with ellipsis");
        check(rec.launchCmd.indexOf('\n') < 0 && rec.launchCmd.indexOf('\u001b') < 0,
            "launchCmd stripped ANSI and newlines");
        check(rec.launchCmd.startsWith("/bin/tool --arg= val next "), "launchCmd preserves cleaned prefix");

        checkEq(AppLogStore.MAX_ABNORMAL_EXIT_TAIL_LINES, rec.tailLines.size(), "tailLines capped to 20");
        checkEq("line-15", rec.tailLines.get(0), "oldest kept is line-15 (blank line-20 skipped)");
        checkEq("line-35", rec.tailLines.get(19), "newest kept is line-35");
        String boundedLongLine = rec.tailLines.get(18);
        checkEq(AppLogStore.MAX_ABNORMAL_EXIT_LINE_CHARS, boundedLongLine.length(), "long tail line capped to 240");
        check(boundedLongLine.endsWith("...") && boundedLongLine.startsWith("zzzz"),
            "CR overwrite kept final segment and truncated cleanly: " + boundedLongLine);
    }

    private static void testThreadSafety() throws Exception {
        AppLogStore.clearAbnormalExits();
        int threads = 8;
        int perThread = 50;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread worker = new Thread(() -> {
                try {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < perThread; i++) {
                        AppLogStore.append("inst", AppLogStore.CAT_APP, "w" + tid, "log " + i);
                        AppLogStore.recordAbnormalExit(
                            "inst-" + tid, "app-" + tid + "-" + i, 1000 + tid * 100 + i,
                            139, true, 11, i, "/bin/app " + i,
                            Arrays.asList("lineA " + i, "lineB " + i));
                        List<AppLogStore.AbnormalExitRecord> snap = AppLogStore.recentAbnormalExits(5);
                        if (snap.size() > AppLogStore.MAX_ABNORMAL_EXITS) {
                            throw new AssertionError("Ring exceeded cap: " + snap.size());
                        }
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            }, "AppLogStoreTest-" + tid);
            worker.start();
        }
        startGate.countDown();
        check(done.await(10, TimeUnit.SECONDS), "concurrent workers completed in time");
        if (failure.get() != null) {
            throw new AssertionError("Concurrent test failed", failure.get());
        }
        List<AppLogStore.AbnormalExitRecord> finalSnap = AppLogStore.recentAbnormalExits(10);
        checkEq(AppLogStore.MAX_ABNORMAL_EXITS, finalSnap.size(), "final ring holds exactly 5 records");
        for (AppLogStore.AbnormalExitRecord r : finalSnap) {
            check(r != null && !r.appName.isEmpty() && r.tailLines.size() == 2,
                "every concurrent record is valid and intact");
        }
        AppLogStore.clearAbnormalExits();
    }

    public static void main(String[] args) throws Exception {
        testSignalAndExitFormatting();
        testRingCapAndFifoEviction();
        testIsolationFromCatAppSpam();
        testLineAndCommandBounding();
        testThreadSafety();
        System.out.println("AppLogStoreTest: " + passed + " checks passed");
    }
}
