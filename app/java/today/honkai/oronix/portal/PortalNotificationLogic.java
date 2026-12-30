package today.honkai.oronix.portal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM notification parsing, markup stripping, urgency/timeout normalization,
 * ID allocation, and rate-limiting logic (no Android deps).
 */
public final class PortalNotificationLogic {
    public static final int MAX_ACTIVE_NOTIFS_PER_INSTANCE = 32;
    public static final int MAX_ACTIONS = 3;
    public static final int MAX_TITLE_CHARS = 200;
    public static final int MAX_BODY_CHARS = 1000;
    public static final int MAX_APP_NAME_CHARS = 80;
    public static final int MAX_ID_CHARS = 128;
    public static final int MIN_EXPIRE_MS = 1000;
    public static final int MAX_EXPIRE_MS = 60000;

    public static final int URGENCY_LOW = 0;
    public static final int URGENCY_NORMAL = 1;
    public static final int URGENCY_CRITICAL = 2;

    public static final int CLOSE_REASON_EXPIRED = 1;
    public static final int CLOSE_REASON_DISMISSED = 2;
    public static final int CLOSE_REASON_CLOSED = 3;
    public static final int CLOSE_REASON_UNDEFINED = 4;

    public static final int ANDROID_NOTIF_ID_BASE = 4000;
    public static final int ANDROID_NOTIF_ID_COUNT = 1000;

    public static final int RATE_BURST = 10;
    public static final long RATE_REFILL_MS = 500L;

    private PortalNotificationLogic() {}

    public static final class ActionItem {
        public final String key;
        public final String label;

        public ActionItem(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    public static final class ParsedActions {
        public final boolean hasDefaultAction;
        public final String defaultActionLabel;
        public final List<ActionItem> buttons;

        public ParsedActions(boolean hasDefaultAction, String defaultActionLabel, List<ActionItem> buttons) {
            this.hasDefaultAction = hasDefaultAction;
            this.defaultActionLabel = defaultActionLabel != null ? defaultActionLabel : "";
            this.buttons = buttons != null
                ? Collections.unmodifiableList(new ArrayList<>(buttons))
                : Collections.emptyList();
        }
    }

    static final class PortalButton {
        final String label;
        final String action;
        final DbusCodec.Variant target;

        PortalButton(String label, String action, DbusCodec.Variant target) {
            this.label = label;
            this.action = action;
            this.target = target;
        }
    }

    /** Deterministic token bucket for notification flood protection (default: burst 10, 2/sec). */
    public static final class TokenBucket {
        private final int burst;
        private final long refillIntervalMs;
        private int tokens;
        private long lastRefillMs;
        private boolean initialized;

        public TokenBucket() {
            this(RATE_BURST, RATE_REFILL_MS);
        }

        public TokenBucket(int burst, long refillIntervalMs) {
            this.burst = Math.max(1, burst);
            this.refillIntervalMs = Math.max(1L, refillIntervalMs);
            this.tokens = this.burst;
        }

        public synchronized boolean tryAcquire(long nowMs) {
            if (!initialized) {
                initialized = true;
                lastRefillMs = nowMs;
            } else if (nowMs > lastRefillMs) {
                long elapsed = nowMs - lastRefillMs;
                long add = elapsed / refillIntervalMs;
                if (add > 0) {
                    if (add >= (long) (burst - tokens)) {
                        tokens = burst;
                        lastRefillMs = nowMs;
                    } else {
                        tokens += (int) add;
                        lastRefillMs += add * refillIntervalMs;
                    }
                }
            } else if (nowMs < lastRefillMs) {
                lastRefillMs = nowMs;
            }
            if (tokens <= 0) return false;
            tokens--;
            return true;
        }

        public synchronized int availableTokens() {
            return tokens;
        }
    }

    /**
     * Strips standard Desktop Notifications Spec 1.2 markup tags ({@code <b>}, {@code <i>},
     * {@code <u>}, {@code <a ...>}, {@code <br>}, {@code <br/>}) and unescapes basic XML entities
     * ({@code &amp;}, {@code &lt;}, {@code &gt;}, {@code &quot;}, {@code &apos;}) in one safe pass
     * without corrupting plain {@code <}/{@code >} expressions such as {@code a < b}.
     */
    public static String stripNotificationMarkup(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String noTags = stripFdoTags(raw);
        return unescapeBasicEntities(noTags);
    }

    private static String stripFdoTags(String s) {
        int n = s.length();
        StringBuilder out = null;
        int lastCopy = 0;
        int i = 0;
        while (i < n) {
            if (s.charAt(i) != '<') {
                i++;
                continue;
            }
            int brEnd = matchBrTag(s, i, n);
            if (brEnd > i) {
                if (out == null) out = new StringBuilder(n);
                out.append(s, lastCopy, i).append('\n');
                i = brEnd;
                lastCopy = i;
                continue;
            }
            int tagEnd = matchSimpleOrAnchorTag(s, i, n);
            if (tagEnd > i) {
                if (out == null) out = new StringBuilder(n);
                out.append(s, lastCopy, i);
                i = tagEnd;
                lastCopy = i;
                continue;
            }
            i++;
        }
        if (out == null) return s;
        out.append(s, lastCopy, n);
        return out.toString();
    }

    private static int matchBrTag(String s, int i, int n) {
        if (i + 3 >= n) return -1;
        if (toAsciiLower(s.charAt(i + 1)) != 'b' || toAsciiLower(s.charAt(i + 2)) != 'r') return -1;
        int q = i + 3;
        while (q < n && isAsciiSpace(s.charAt(q))) q++;
        if (q < n && s.charAt(q) == '/') q++;
        if (q < n && s.charAt(q) == '>') return q + 1;
        return -1;
    }

    private static int matchSimpleOrAnchorTag(String s, int i, int n) {
        int p = i + 1;
        if (p >= n) return -1;
        boolean closing = false;
        if (s.charAt(p) == '/') {
            closing = true;
            p++;
            if (p >= n) return -1;
        }
        char tag = toAsciiLower(s.charAt(p));
        if (tag == 'b' || tag == 'i' || tag == 'u') {
            if (p + 1 < n && s.charAt(p + 1) == '>') return p + 2;
            return -1;
        }
        if (tag != 'a') return -1;
        int q = p + 1;
        if (closing) {
            while (q < n && isAsciiSpace(s.charAt(q))) q++;
            return (q < n && s.charAt(q) == '>') ? q + 1 : -1;
        }
        if (q >= n) return -1;
        if (s.charAt(q) == '>') return q + 1;
        if (!isAsciiSpace(s.charAt(q))) return -1;
        while (q < n && isAsciiSpace(s.charAt(q))) q++;
        if (q >= n) return -1;
        if (s.charAt(q) == '>') return q + 1;
        /* Opening <a ...> attributes must begin with an ASCII attribute name and contain '='. */
        if (!isAsciiAlpha(s.charAt(q))) return -1;
        char quote = 0;
        boolean sawEquals = false;
        while (q < n) {
            char c = s.charAt(q);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '=') {
                sawEquals = true;
            } else if (c == '<') {
                return -1;
            } else if (c == '>') {
                return sawEquals ? (q + 1) : -1;
            }
            q++;
        }
        return -1;
    }

    private static String unescapeBasicEntities(String s) {
        int amp = s.indexOf('&');
        if (amp < 0) return s;
        int n = s.length();
        StringBuilder out = new StringBuilder(n);
        out.append(s, 0, amp);
        int i = amp;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '&') {
                if (s.startsWith("&amp;", i)) {
                    out.append('&');
                    i += 5;
                    continue;
                }
                if (s.startsWith("&lt;", i)) {
                    out.append('<');
                    i += 4;
                    continue;
                }
                if (s.startsWith("&gt;", i)) {
                    out.append('>');
                    i += 4;
                    continue;
                }
                if (s.startsWith("&quot;", i)) {
                    out.append('"');
                    i += 6;
                    continue;
                }
                if (s.startsWith("&apos;", i)) {
                    out.append('\'');
                    i += 6;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static char toAsciiLower(char c) {
        return (c >= 'A' && c <= 'Z') ? (char) (c + ('a' - 'A')) : c;
    }

    private static boolean isAsciiAlpha(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static boolean isAsciiSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    /** Strips control characters, trims whitespace, and clamps to {@code maxChars}. */
    public static String sanitizeText(String raw, int maxChars, boolean allowNewlines) {
        if (raw == null || raw.isEmpty() || maxChars <= 0) return "";
        int n = raw.length();
        StringBuilder sb = new StringBuilder(Math.min(n, maxChars + 16));
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c == '\r') {
                if (i + 1 < n && raw.charAt(i + 1) == '\n') i++;
                sb.append(allowNewlines ? '\n' : ' ');
            } else if (c == '\n') {
                sb.append(allowNewlines ? '\n' : ' ');
            } else if (c == '\t') {
                sb.append(' ');
            } else if (c < 0x20 || c == 0x7f || (c >= 0x80 && c <= 0x9f)) {
                /* Skip control characters. */
            } else {
                sb.append(c);
            }
        }
        String trimmed = sb.toString().trim();
        if (trimmed.length() <= maxChars) return trimmed;
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(trimmed.charAt(end - 1))) {
            end--;
        }
        return trimmed.substring(0, end);
    }

    /**
     * Parses FDO {@code actions} array ({@code [key0, label0, key1, label1, ...]}).
     * Extracts {@code "default"} for tap handling and up to {@link #MAX_ACTIONS} deduplicated
     * non-default action buttons (skipping empty keys/labels).
     */
    public static ParsedActions parseFdoActions(List<String> rawActions) {
        if (rawActions == null || rawActions.size() < 2) {
            return new ParsedActions(false, "", Collections.emptyList());
        }
        boolean hasDefault = false;
        String defaultLabel = "";
        List<ActionItem> buttons = new ArrayList<>(MAX_ACTIONS);
        Set<String> seenKeys = new LinkedHashSet<>();

        int pairCount = rawActions.size() / 2;
        for (int i = 0; i < pairCount; i++) {
            String rawKey = rawActions.get(i * 2);
            String rawLabel = rawActions.get(i * 2 + 1);
            if (rawKey == null || rawKey.indexOf('\0') >= 0) continue;
            String key = sanitizeText(rawKey, MAX_ID_CHARS, false);
            if (key.isEmpty()) continue;
            String label = sanitizeText(stripNotificationMarkup(rawLabel), MAX_APP_NAME_CHARS, false);
            if ("default".equals(key)) {
                hasDefault = true;
                if (defaultLabel.isEmpty() && !label.isEmpty()) {
                    defaultLabel = label;
                }
                continue;
            }
            if (label.isEmpty() || buttons.size() >= MAX_ACTIONS) continue;
            if (seenKeys.add(key)) {
                buttons.add(new ActionItem(key, label));
            }
        }
        return new ParsedActions(hasDefault, defaultLabel, buttons);
    }

    /** Parses XDG Portal {@code buttons} ({@code aa{sv}}) into up to {@link #MAX_ACTIONS} buttons. */
    static List<PortalButton> parsePortalButtons(Object buttonsVal) {
        if (!(buttonsVal instanceof List)) return Collections.emptyList();
        List<?> rawList = (List<?>) buttonsVal;
        List<PortalButton> out = new ArrayList<>(Math.min(rawList.size(), MAX_ACTIONS));
        for (Object item : rawList) {
            if (out.size() >= MAX_ACTIONS) break;
            if (!(item instanceof Map)) continue;
            Map<?, ?> map = (Map<?, ?>) item;
            String label = sanitizeText(stripNotificationMarkup(extractVariantString(map.get("label"))),
                MAX_APP_NAME_CHARS, false);
            String action = extractVariantString(map.get("action"));
            if (action == null || action.indexOf('\0') >= 0) continue;
            action = sanitizeText(action, MAX_ID_CHARS, false);
            if (label.isEmpty() || action.isEmpty()) continue;
            Object targetObj = map.get("target");
            DbusCodec.Variant target = (targetObj instanceof DbusCodec.Variant)
                ? (DbusCodec.Variant) targetObj
                : null;
            out.add(new PortalButton(label, action, target));
        }
        return Collections.unmodifiableList(out);
    }

    private static String extractVariantString(Object obj) {
        if (obj instanceof DbusCodec.Variant) {
            DbusCodec.Variant v = (DbusCodec.Variant) obj;
            return ("s".equals(v.sig) && v.value instanceof String) ? (String) v.value : null;
        }
        return (obj instanceof String) ? (String) obj : null;
    }

    /** Normalizes FDO {@code urgency} hint ({@code y}, {@code u}, {@code i}, or {@link DbusCodec.Variant}). */
    public static int normalizeUrgency(Object hintVal) {
        Object val = (hintVal instanceof DbusCodec.Variant) ? ((DbusCodec.Variant) hintVal).value : hintVal;
        if (!(val instanceof Number)) return URGENCY_NORMAL;
        int n = (val instanceof Byte) ? (((Byte) val) & 0xff) : ((Number) val).intValue();
        if (n == URGENCY_LOW) return URGENCY_LOW;
        if (n == URGENCY_CRITICAL) return URGENCY_CRITICAL;
        return URGENCY_NORMAL;
    }

    /** Maps XDG Portal {@code priority} ({@code low}/{@code normal}/{@code high}/{@code urgent}) to urgency. */
    public static int mapPortalPriority(String priority) {
        if (priority == null) return URGENCY_NORMAL;
        String p = priority.trim().toLowerCase(Locale.US);
        if ("low".equals(p)) return URGENCY_LOW;
        if ("high".equals(p) || "urgent".equals(p)) return URGENCY_CRITICAL;
        return URGENCY_NORMAL;
    }

    /** Returns 0 for {@code <= 0} (no forced timer), else clamps to {@code [MIN_EXPIRE_MS, MAX_EXPIRE_MS]}. */
    public static int clampExpireTimeoutMs(int rawTimeoutMs) {
        if (rawTimeoutMs <= 0) return 0;
        if (rawTimeoutMs < MIN_EXPIRE_MS) return MIN_EXPIRE_MS;
        if (rawTimeoutMs > MAX_EXPIRE_MS) return MAX_EXPIRE_MS;
        return rawTimeoutMs;
    }

    /** Maps any slot index cleanly into {@code [4000, 4999]} (non-overlapping with service/portal IDs). */
    public static int androidNotifId(int slot) {
        return ANDROID_NOTIF_ID_BASE + Math.floorMod(slot, ANDROID_NOTIF_ID_COUNT);
    }

    /** Validates an XDG Portal string notification ID. */
    public static boolean isValidPortalId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_ID_CHARS) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    /**
     * Formats a clean display title from {@code appName} and {@code summary}, avoiding duplicating
     * {@code appName} when {@code summary} already starts with it, and falling back cleanly when
     * either input is empty.
     */
    public static String formatNotificationTitle(String appName, String summary) {
        String app = sanitizeText(stripNotificationMarkup(appName), MAX_APP_NAME_CHARS, false);
        String sum = sanitizeText(stripNotificationMarkup(summary), MAX_TITLE_CHARS, false);
        if (app.isEmpty()) return sum;
        if (sum.isEmpty()) return app;
        if (startsWithAppName(sum, app)) return sum;
        return sanitizeText(app + ": " + sum, MAX_TITLE_CHARS, false);
    }

    private static boolean startsWithAppName(String summary, String app) {
        if (summary.length() < app.length()) return false;
        if (!summary.regionMatches(true, 0, app, 0, app.length())) return false;
        if (summary.length() == app.length()) return true;
        return !Character.isLetterOrDigit(summary.charAt(app.length()));
    }
}
