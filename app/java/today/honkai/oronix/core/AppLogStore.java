package today.honkai.oronix.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

public final class AppLogStore {
    public static final int CAT_APP = 0;
    public static final int CAT_WAYLAND = 1;
    public static final int CAT_EVENT = 2;
    public static final int MAX_ABNORMAL_EXITS = 5;
    public static final int MAX_ABNORMAL_EXIT_TAIL_LINES = 20;
    public static final int MAX_ABNORMAL_EXIT_LINE_CHARS = 240;
    public static final int MAX_ABNORMAL_EXIT_CMD_CHARS = 240;
    private static final int MAX_ABNORMAL_EXIT_INST_CHARS = 64;
    private static final int MAX_ABNORMAL_EXIT_APP_CHARS = 120;
    private static final int MAX_ENTRIES = 1000;
    private static final int DEFAULT_LOGCAT_LIMIT = 400;
    private static final Pattern ANSI_OSC = Pattern.compile("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)");
    private static final Pattern ANSI_CSI = Pattern.compile("\u001b\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern ANSI_ESC2 = Pattern.compile("\u001b[@-_]");
    static final String[] LOGCAT_TAGS = {
        "Oronix:V",
        "OronixWL:V",
        "OronixGPU:V",
        "OronixPA:V",
        "OronixGP:V",
        "Oronix.Reliability:V",
        "Oronix.Distro:V"
    };

    static final class Entry {
        final long ts;
        final String instanceId;
        final int category;
        final String source;
        final String line;

        Entry(long ts, String instanceId, int category, String source, String line) {
            this.ts = ts;
            this.instanceId = instanceId;
            this.category = category;
            this.source = source;
            this.line = line;
        }
    }

    public static final class AbnormalExitRecord {
        public final long timestampMs;
        public final String instanceId;
        public final String appName;
        public final int pid;
        public final int exitCode;
        public final boolean wasSignaled;
        public final int signalNumber;
        public final long uptimeMs;
        public final String launchCmd;
        public final List<String> tailLines;

        public AbnormalExitRecord(long timestampMs, String instanceId, String appName,
                                  int pid, int exitCode, boolean wasSignaled, int signalNumber,
                                  long uptimeMs, String launchCmd, List<String> tailLines) {
            this.timestampMs = timestampMs;
            this.instanceId = boundSingleLine(instanceId, MAX_ABNORMAL_EXIT_INST_CHARS);
            this.appName = boundSingleLine(appName, MAX_ABNORMAL_EXIT_APP_CHARS);
            this.pid = pid;
            this.exitCode = exitCode;
            this.wasSignaled = wasSignaled;
            this.signalNumber = wasSignaled
                ? (signalNumber > 0 ? signalNumber : signalNumberOf(exitCode, true))
                : 0;
            this.uptimeMs = Math.max(-1L, uptimeMs);
            this.launchCmd = boundSingleLine(launchCmd, MAX_ABNORMAL_EXIT_CMD_CHARS);
            this.tailLines = boundTailLines(tailLines, MAX_ABNORMAL_EXIT_TAIL_LINES, MAX_ABNORMAL_EXIT_LINE_CHARS);
        }
    }

    private static final Deque<Entry> APP_LOGS = new ArrayDeque<>(MAX_ENTRIES);
    private static final Deque<Entry> EVENT_LOGS = new ArrayDeque<>(MAX_ENTRIES);
    private static final Deque<AbnormalExitRecord> ABNORMAL_EXITS = new ArrayDeque<>(MAX_ABNORMAL_EXITS);
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    /** Extracts POSIX signal number from a {@code waitPidDetailed} exit code when {@code wasSignaled} is true. */
    public static int signalNumberOf(int exitCode, boolean wasSignaled) {
        return (wasSignaled && exitCode > 128) ? (exitCode - 128) : 0;
    }

    /** Formats a POSIX signal number as {@code SIGNAME(N)} (or {@code SIG<N>} fallback). */
    public static String formatSignal(int signalNumber) {
        if (signalNumber <= 0) return "";
        switch (signalNumber) {
            case 1: return "SIGHUP(1)";
            case 2: return "SIGINT(2)";
            case 3: return "SIGQUIT(3)";
            case 4: return "SIGILL(4)";
            case 5: return "SIGTRAP(5)";
            case 6: return "SIGABRT(6)";
            case 7: return "SIGBUS(7)";
            case 8: return "SIGFPE(8)";
            case 9: return "SIGKILL(9)";
            case 11: return "SIGSEGV(11)";
            case 13: return "SIGPIPE(13)";
            case 14: return "SIGALRM(14)";
            case 15: return "SIGTERM(15)";
            case 31: return "SIGSYS(31)";
            default: return "SIG" + signalNumber;
        }
    }

    /** Formats an elapsed process uptime in milliseconds concisely. */
    public static String formatUptime(long uptimeMs) {
        if (uptimeMs < 0L) return "unknown";
        if (uptimeMs < 1000L) return uptimeMs + "ms";
        if (uptimeMs < 60_000L) return String.format(Locale.US, "%.1fs", uptimeMs / 1000.0);
        long totalSec = uptimeMs / 1000L;
        if (totalSec < 3600L) {
            return String.format(Locale.US, "%dm%02ds", totalSec / 60L, totalSec % 60L);
        }
        return String.format(Locale.US, "%dh%02dm%02ds",
            totalSec / 3600L, (totalSec % 3600L) / 60L, totalSec % 60L);
    }

    /** Formats structured exit metadata for {@link #CAT_EVENT} process exit entries. */
    public static String formatExitDetails(int pid, int exitCode, boolean wasSignaled,
                                           int signalNumber, long uptimeMs, boolean userStopped) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("pid=").append(pid)
            .append(", rc=").append(exitCode)
            .append(", signaled=").append(wasSignaled);
        if (wasSignaled) {
            int sig = signalNumber > 0 ? signalNumber : signalNumberOf(exitCode, true);
            String sigName = formatSignal(sig);
            if (!sigName.isEmpty()) {
                sb.append(" (").append(sigName).append(')');
            }
        }
        sb.append(", uptime=").append(formatUptime(uptimeMs))
            .append(", userStopped=").append(userStopped);
        return sb.toString();
    }

    /** Records an abnormal app/CLI exit into an isolated bounded ring independent of {@link #CAT_APP}. */
    public static void recordAbnormalExit(String instanceId, String appName, int pid,
                                          int exitCode, boolean wasSignaled, int signalNumber,
                                          long uptimeMs, String launchCmd, List<String> tailLines) {
        AbnormalExitRecord rec = new AbnormalExitRecord(
            System.currentTimeMillis(), instanceId, appName, pid,
            exitCode, wasSignaled, signalNumber, uptimeMs, launchCmd, tailLines);
        synchronized (ABNORMAL_EXITS) {
            while (ABNORMAL_EXITS.size() >= MAX_ABNORMAL_EXITS) ABNORMAL_EXITS.pollFirst();
            ABNORMAL_EXITS.addLast(rec);
        }
    }

    /** Returns up to {@code maxCount} most recent abnormal exit records in chronological order. */
    public static List<AbnormalExitRecord> recentAbnormalExits(int maxCount) {
        if (maxCount <= 0) return Collections.emptyList();
        synchronized (ABNORMAL_EXITS) {
            if (ABNORMAL_EXITS.isEmpty()) return Collections.emptyList();
            int size = ABNORMAL_EXITS.size();
            int skip = Math.max(0, size - maxCount);
            List<AbnormalExitRecord> out = new ArrayList<>(size - skip);
            int idx = 0;
            for (AbnormalExitRecord rec : ABNORMAL_EXITS) {
                if (idx++ >= skip) out.add(rec);
            }
            return Collections.unmodifiableList(out);
        }
    }

    static void clearAbnormalExits() {
        synchronized (ABNORMAL_EXITS) {
            ABNORMAL_EXITS.clear();
        }
    }

    public static void addListener(Runnable r) {
        if (r != null) LISTENERS.addIfAbsent(r);
    }

    public static void removeListener(Runnable r) {
        if (r != null) LISTENERS.remove(r);
    }

    public static void append(String instanceId, int category, String source, String line) {
        if (line == null) return;
        String clean = line.replace("\r", "");
        if (clean.isEmpty()) return;
        Entry e = new Entry(System.currentTimeMillis(), instanceId != null ? instanceId : "",
            category, source != null ? source : "", clean);
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        synchronized (target) {
            while (target.size() >= MAX_ENTRIES) target.pollFirst();
            target.addLast(e);
        }
        for (Runnable r : LISTENERS) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    public static String format(String instanceId, int category, boolean newestFirst) {
        if (category == CAT_WAYLAND) {
            return readWaylandLogcat(newestFirst);
        }
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        List<Entry> snap = new ArrayList<>();
        synchronized (target) {
            for (Entry e : target) {
                if (instanceId == null || instanceId.isEmpty()
                    || e.instanceId.isEmpty() || instanceId.equals(e.instanceId)) {
                    snap.add(e);
                }
            }
        }
        if (snap.isEmpty()) return "";
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        StringBuilder sb = new StringBuilder(snap.size() * 64);
        int start = newestFirst ? snap.size() - 1 : 0;
        int end = newestFirst ? -1 : snap.size();
        int step = newestFirst ? -1 : 1;
        for (int i = start; i != end; i += step) {
            Entry e = snap.get(i);
            sb.append('[').append(fmt.format(new Date(e.ts))).append("] ");
            if (!e.source.isEmpty()) sb.append('[').append(e.source).append("] ");
            sb.append(e.line).append('\n');
        }
        return sb.toString();
    }

    static void clear(String instanceId, int category) {
        if (category == CAT_WAYLAND) {
            try { Runtime.getRuntime().exec(new String[]{"logcat", "-c"}).waitFor(); }
            catch (Throwable ignored) {}
            return;
        }
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        synchronized (target) {
            if (instanceId == null || instanceId.isEmpty()) {
                target.clear();
            } else {
                target.removeIf(e -> instanceId.equals(e.instanceId));
            }
        }
    }

    /** Returns up to {@code maxLines} most recent formatted lines in chronological order. */
    public static List<String> recentLines(String instanceId, int category, int maxLines) {
        if (maxLines <= 0) return Collections.emptyList();
        if (category == CAT_WAYLAND) {
            return recentLogcatLines(maxLines);
        }
        Deque<Entry> target = category == CAT_EVENT ? EVENT_LOGS : APP_LOGS;
        List<Entry> snap = new ArrayList<>();
        synchronized (target) {
            for (Entry e : target) {
                if (instanceId == null || instanceId.isEmpty()
                    || e.instanceId.isEmpty() || instanceId.equals(e.instanceId)) {
                    snap.add(e);
                }
            }
        }
        if (snap.isEmpty()) return Collections.emptyList();
        int from = Math.max(0, snap.size() - maxLines);
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        List<String> out = new ArrayList<>(snap.size() - from);
        for (int i = from; i < snap.size(); i++) {
            Entry e = snap.get(i);
            StringBuilder sb = new StringBuilder(64);
            sb.append('[').append(fmt.format(new Date(e.ts))).append("] ");
            if (!e.source.isEmpty()) sb.append('[').append(e.source).append("] ");
            sb.append(e.line);
            out.add(sb.toString());
        }
        return out;
    }

    /** Reads up to {@code maxLines} most recent logcat lines across Oronix tags in chronological order. */
    public static List<String> recentLogcatLines(int maxLines) {
        if (maxLines <= 0) return Collections.emptyList();
        List<String> lines = new ArrayList<>();
        Process p = null;
        try {
            List<String> cmd = new ArrayList<>(7 + LOGCAT_TAGS.length);
            Collections.addAll(cmd, "logcat", "-d", "-b", "main", "-v", "time", "-s");
            Collections.addAll(cmd, LOGCAT_TAGS);
            /* Omit -t so logcat filters by tag across the full own-UID buffer rather than only the last N noisy lines */
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.startsWith("--------- beginning of") && !line.trim().isEmpty()) lines.add(line);
                }
            }
            if (lines.size() > maxLines) {
                lines = new ArrayList<>(lines.subList(lines.size() - maxLines, lines.size()));
            }
            p.waitFor();
            return lines;
        } catch (Throwable t) {
            return Collections.singletonList(I18n.t(S.log_err_read_logcat, t.getMessage()).trim());
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static String stripAnsi(String s) {
        if (s == null || s.isEmpty()) return "";
        String out = ANSI_OSC.matcher(s).replaceAll("");
        out = ANSI_CSI.matcher(out).replaceAll("");
        return ANSI_ESC2.matcher(out).replaceAll("");
    }

    private static String stripControlChars(String s, boolean spaceNewlines) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\t' || (spaceNewlines && (c == '\r' || c == '\n'))) {
                sb.append(' ');
            } else if (c >= 0x20 && c != 0x7f) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String truncateChars(String s, int maxChars) {
        if (s == null || s.isEmpty() || maxChars <= 0) return "";
        if (s.length() <= maxChars) return s;
        return maxChars > 3 ? (s.substring(0, maxChars - 3) + "...") : s.substring(0, maxChars);
    }

    private static String boundSingleLine(String raw, int maxChars) {
        if (raw == null || raw.isEmpty()) return "";
        String clean = stripControlChars(stripAnsi(raw), true).trim();
        return truncateChars(clean, maxChars);
    }

    private static List<String> boundTailLines(List<String> rawLines, int maxLines, int maxLineChars) {
        if (rawLines == null || rawLines.isEmpty() || maxLines <= 0 || maxLineChars <= 0) {
            return Collections.emptyList();
        }
        Deque<String> ring = new ArrayDeque<>(maxLines);
        for (String item : rawLines) {
            if (item == null || item.isEmpty()) continue;
            String clean = stripAnsi(item).replace("\r\n", "\n");
            String[] split = clean.split("\n", -1);
            for (String rawLine : split) {
                if (rawLine == null || rawLine.isEmpty()) continue;
                String chosen;
                if (rawLine.indexOf('\r') >= 0) {
                    String[] segs = rawLine.split("\r", -1);
                    chosen = "";
                    for (int i = segs.length - 1; i >= 0; i--) {
                        String cand = stripControlChars(segs[i], false).trim();
                        if (!cand.isEmpty()) {
                            chosen = cand;
                            break;
                        }
                    }
                } else {
                    chosen = stripControlChars(rawLine, false).trim();
                }
                int start = 0;
                while (start < chosen.length() && chosen.charAt(start) == '\uFFFD') start++;
                if (start > 0) chosen = chosen.substring(start).trim();
                if (chosen.isEmpty()) continue;
                String bounded = truncateChars(chosen, maxLineChars);
                while (ring.size() >= maxLines) ring.pollFirst();
                ring.addLast(bounded);
            }
        }
        if (ring.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(ring));
    }

    private static String readWaylandLogcat(boolean newestFirst) {
        List<String> lines = recentLogcatLines(DEFAULT_LOGCAT_LIMIT);
        if (lines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if (newestFirst) {
            for (int i = lines.size() - 1; i >= 0; i--) sb.append(lines.get(i)).append('\n');
        } else {
            for (String l : lines) sb.append(l).append('\n');
        }
        return sb.toString();
    }
}
