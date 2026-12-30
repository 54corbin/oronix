package today.honkai.oronix.portal;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class PortalNotificationLogicTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) sb.append(c);
        return sb.toString();
    }

    public static void main(String[] args) {
        /* 1. Constants contract */
        check(PortalNotificationLogic.MAX_ACTIVE_NOTIFS_PER_INSTANCE == 32, "max active notifs == 32");
        check(PortalNotificationLogic.MAX_ACTIONS == 3, "max actions == 3");
        check(PortalNotificationLogic.MAX_TITLE_CHARS == 200, "max title chars == 200");
        check(PortalNotificationLogic.MAX_BODY_CHARS == 1000, "max body chars == 1000");
        check(PortalNotificationLogic.MAX_APP_NAME_CHARS == 80, "max app name chars == 80");
        check(PortalNotificationLogic.MAX_ID_CHARS == 128, "max id chars == 128");
        check(PortalNotificationLogic.MIN_EXPIRE_MS == 1000, "min expire == 1000");
        check(PortalNotificationLogic.MAX_EXPIRE_MS == 60000, "max expire == 60000");
        check(PortalNotificationLogic.URGENCY_LOW == 0
            && PortalNotificationLogic.URGENCY_NORMAL == 1
            && PortalNotificationLogic.URGENCY_CRITICAL == 2, "urgency constants");
        check(PortalNotificationLogic.CLOSE_REASON_EXPIRED == 1
            && PortalNotificationLogic.CLOSE_REASON_DISMISSED == 2
            && PortalNotificationLogic.CLOSE_REASON_CLOSED == 3
            && PortalNotificationLogic.CLOSE_REASON_UNDEFINED == 4, "close reason constants");

        /* 2. stripNotificationMarkup: FDO tags, entities, plain '<' / '>' safety */
        check("".equals(PortalNotificationLogic.stripNotificationMarkup(null)), "null markup");
        check("".equals(PortalNotificationLogic.stripNotificationMarkup("")), "empty markup");
        check("Hello bold italic under".equals(PortalNotificationLogic.stripNotificationMarkup(
            "Hello <b>bold</b> <i>italic</i> <u>under</u>")), "basic b/i/u tags");
        check("Upper".equals(PortalNotificationLogic.stripNotificationMarkup("<B><I><U>Upper</U></I></B>")),
            "uppercase tags");
        check("Visit link now".equals(PortalNotificationLogic.stripNotificationMarkup(
            "Visit <a href=\"https://example.com/?a=1&amp;b=2\">link</a> now")), "anchor double-quoted");
        check("Click here".equals(PortalNotificationLogic.stripNotificationMarkup(
            "<A href='http://x.test/a>b'>Click here</A>")), "anchor single-quoted with '>' inside quotes");
        check("Bare".equals(PortalNotificationLogic.stripNotificationMarkup("<a>Bare</a>")), "bare anchor");
        check("Line1\nLine2\nLine3\nLine4".equals(PortalNotificationLogic.stripNotificationMarkup(
            "Line1<br>Line2<br/>Line3<br />Line4")), "br variants -> newline");
        check("& < > \" '".equals(PortalNotificationLogic.stripNotificationMarkup(
            "&amp; &lt; &gt; &quot; &apos;")), "basic XML entities");
        check("<b>literal</b> &lt;".equals(PortalNotificationLogic.stripNotificationMarkup(
            "&lt;b&gt;literal&lt;/b&gt; &amp;lt;")), "entities unescaped after tags without double-unescape");
        check("a < b".equals(PortalNotificationLogic.stripNotificationMarkup("a < b")), "plain a < b preserved");
        check("a < b && c > d".equals(PortalNotificationLogic.stripNotificationMarkup("a < b && c > d")),
            "plain comparison preserved");
        check("if (a<b && b>c)".equals(PortalNotificationLogic.stripNotificationMarkup("if (a<b && b>c)")),
            "tight a<b && b>c preserved");
        check("x<a && b>c".equals(PortalNotificationLogic.stripNotificationMarkup("x<a && b>c")),
            "tight x<a && b>c preserved");
        check("List<String> & <bold>".equals(PortalNotificationLogic.stripNotificationMarkup("List<String> & <bold>")),
            "non-FDO angle brackets preserved");
        check("<a href=\"unclosed".equals(PortalNotificationLogic.stripNotificationMarkup("<a href=\"unclosed")),
            "unclosed anchor tag preserved");
        check("&unknown; &".equals(PortalNotificationLogic.stripNotificationMarkup("&unknown; &")),
            "unknown entity and bare ampersand preserved");

        /* 3. sanitizeText: control chars, newline handling, trimming, clamping & surrogate safety */
        check("".equals(PortalNotificationLogic.sanitizeText(null, 50, true)), "sanitize null");
        check("".equals(PortalNotificationLogic.sanitizeText("abc", 0, true)), "sanitize maxChars=0");
        check("hello world!".equals(PortalNotificationLogic.sanitizeText(
            "  \u0000hello\u0007\tworld\u001b\u007f\u0085!  ", 50, false)), "control chars stripped");
        check("A\nB\nC".equals(PortalNotificationLogic.sanitizeText("A\r\nB\rC", 50, true)),
            "allowNewlines normalizes CRLF/CR");
        check("A B C".equals(PortalNotificationLogic.sanitizeText("A\r\nB\nC", 50, false)),
            "disallowNewlines replaces CRLF/LF with space");
        check(PortalNotificationLogic.sanitizeText(repeat('x', 300), 200, false).length() == 200,
            "clamps to maxChars");
        String withEmoji = "abc\uD83D\uDE00def"; /* surrogate pair at index 3..4 */
        check("abc".equals(PortalNotificationLogic.sanitizeText(withEmoji, 4, false)),
            "clamp avoids dangling high surrogate");
        check("abc\uD83D\uDE00".equals(PortalNotificationLogic.sanitizeText(withEmoji, 5, false)),
            "clamp keeps full surrogate pair when room allows");

        /* 4. parseFdoActions: default binding, dedup, skip empty, cap at MAX_ACTIONS */
        PortalNotificationLogic.ParsedActions emptyAct = PortalNotificationLogic.parseFdoActions(null);
        check(!emptyAct.hasDefaultAction && emptyAct.defaultActionLabel.isEmpty() && emptyAct.buttons.isEmpty(),
            "null actions");
        PortalNotificationLogic.ParsedActions oddAct = PortalNotificationLogic.parseFdoActions(
            Collections.singletonList("orphan"));
        check(!oddAct.hasDefaultAction && oddAct.buttons.isEmpty(), "odd trailing action ignored");

        PortalNotificationLogic.ParsedActions defEmptyLabel = PortalNotificationLogic.parseFdoActions(
            Arrays.asList("default", ""));
        check(defEmptyLabel.hasDefaultAction && defEmptyLabel.defaultActionLabel.isEmpty()
            && defEmptyLabel.buttons.isEmpty(), "default action with empty label binds tap");

        PortalNotificationLogic.ParsedActions richAct = PortalNotificationLogic.parseFdoActions(Arrays.asList(
            "reply", "<b>Reply</b>",
            "reply", "Duplicate Reply",
            "", "Empty Key",
            "empty_lbl", "   ",
            "markup_only", "<i></i>",
            "bad\0key", "NulKey",
            "archive", "Archive",
            "mute", "Mute",
            "extra", "Fourth Ignored",
            "default", "Open Chat"
        ));
        check(richAct.hasDefaultAction && "Open Chat".equals(richAct.defaultActionLabel),
            "default discovered even after 3 buttons");
        check(richAct.buttons.size() == 3, "capped at 3 non-default buttons");
        check("reply".equals(richAct.buttons.get(0).key) && "Reply".equals(richAct.buttons.get(0).label), "btn 0");
        check("archive".equals(richAct.buttons.get(1).key) && "Archive".equals(richAct.buttons.get(1).label), "btn 1");
        check("mute".equals(richAct.buttons.get(2).key) && "Mute".equals(richAct.buttons.get(2).label), "btn 2");

        /* 5. parsePortalButtons: aa{sv} parsing, cap at 3, preserve targets */
        Map<String, Object> pb0 = new LinkedHashMap<>();
        pb0.put("label", new DbusCodec.Variant("s", "<b>Accept</b>"));
        pb0.put("action", new DbusCodec.Variant("s", "app.accept"));
        pb0.put("target", new DbusCodec.Variant("i", 42));
        Map<String, Object> pbBad = new LinkedHashMap<>();
        pbBad.put("label", new DbusCodec.Variant("s", ""));
        pbBad.put("action", new DbusCodec.Variant("s", "app.skip"));
        Map<String, Object> pb1 = new LinkedHashMap<>();
        pb1.put("label", new DbusCodec.Variant("s", "Decline"));
        pb1.put("action", new DbusCodec.Variant("s", "app.decline"));
        Map<String, Object> pb2 = new LinkedHashMap<>();
        pb2.put("label", new DbusCodec.Variant("s", "Later"));
        pb2.put("action", new DbusCodec.Variant("s", "app.later"));
        Map<String, Object> pb3 = new LinkedHashMap<>();
        pb3.put("label", new DbusCodec.Variant("s", "Fourth"));
        pb3.put("action", new DbusCodec.Variant("s", "app.fourth"));
        List<PortalNotificationLogic.PortalButton> pBtns = PortalNotificationLogic.parsePortalButtons(
            Arrays.asList(pb0, pbBad, pb1, pb2, pb3));
        check(pBtns.size() == 3, "portal buttons capped at 3");
        check("Accept".equals(pBtns.get(0).label) && "app.accept".equals(pBtns.get(0).action)
            && pBtns.get(0).target != null && Integer.valueOf(42).equals(pBtns.get(0).target.value),
            "portal btn 0 with target");
        check("Decline".equals(pBtns.get(1).label) && pBtns.get(1).target == null, "portal btn 1 without target");
        check("Later".equals(pBtns.get(2).label), "portal btn 2");

        /* 6. normalizeUrgency & mapPortalPriority */
        check(PortalNotificationLogic.normalizeUrgency((byte) 0) == PortalNotificationLogic.URGENCY_LOW, "byte 0");
        check(PortalNotificationLogic.normalizeUrgency((byte) 1) == PortalNotificationLogic.URGENCY_NORMAL, "byte 1");
        check(PortalNotificationLogic.normalizeUrgency((byte) 2) == PortalNotificationLogic.URGENCY_CRITICAL, "byte 2");
        check(PortalNotificationLogic.normalizeUrgency((byte) 255) == PortalNotificationLogic.URGENCY_NORMAL, "byte 255 -> normal");
        check(PortalNotificationLogic.normalizeUrgency(0) == PortalNotificationLogic.URGENCY_LOW, "int 0");
        check(PortalNotificationLogic.normalizeUrgency(2) == PortalNotificationLogic.URGENCY_CRITICAL, "int 2");
        check(PortalNotificationLogic.normalizeUrgency(-1) == PortalNotificationLogic.URGENCY_NORMAL, "int -1 -> normal");
        check(PortalNotificationLogic.normalizeUrgency(99) == PortalNotificationLogic.URGENCY_NORMAL, "int 99 -> normal");
        check(PortalNotificationLogic.normalizeUrgency(new DbusCodec.Variant("y", (byte) 2)) == PortalNotificationLogic.URGENCY_CRITICAL,
            "Variant(y, 2)");
        check(PortalNotificationLogic.normalizeUrgency(new DbusCodec.Variant("u", 0)) == PortalNotificationLogic.URGENCY_LOW,
            "Variant(u, 0)");
        check(PortalNotificationLogic.normalizeUrgency(null) == PortalNotificationLogic.URGENCY_NORMAL, "null urgency");
        check(PortalNotificationLogic.normalizeUrgency("critical") == PortalNotificationLogic.URGENCY_NORMAL, "string urgency");

        check(PortalNotificationLogic.mapPortalPriority("low") == PortalNotificationLogic.URGENCY_LOW, "priority low");
        check(PortalNotificationLogic.mapPortalPriority("LOW") == PortalNotificationLogic.URGENCY_LOW, "priority LOW");
        check(PortalNotificationLogic.mapPortalPriority("normal") == PortalNotificationLogic.URGENCY_NORMAL, "priority normal");
        check(PortalNotificationLogic.mapPortalPriority("high") == PortalNotificationLogic.URGENCY_CRITICAL, "priority high");
        check(PortalNotificationLogic.mapPortalPriority("urgent") == PortalNotificationLogic.URGENCY_CRITICAL, "priority urgent");
        check(PortalNotificationLogic.mapPortalPriority("Urgent") == PortalNotificationLogic.URGENCY_CRITICAL, "priority Urgent");
        check(PortalNotificationLogic.mapPortalPriority(null) == PortalNotificationLogic.URGENCY_NORMAL, "priority null");
        check(PortalNotificationLogic.mapPortalPriority("bogus") == PortalNotificationLogic.URGENCY_NORMAL, "priority bogus");

        /* 7. clampExpireTimeoutMs */
        check(PortalNotificationLogic.clampExpireTimeoutMs(-1) == 0, "timeout -1 -> 0");
        check(PortalNotificationLogic.clampExpireTimeoutMs(0) == 0, "timeout 0 -> 0");
        check(PortalNotificationLogic.clampExpireTimeoutMs(Integer.MIN_VALUE) == 0, "timeout MIN_VALUE -> 0");
        check(PortalNotificationLogic.clampExpireTimeoutMs(1) == 1000, "timeout 1 -> 1000");
        check(PortalNotificationLogic.clampExpireTimeoutMs(999) == 1000, "timeout 999 -> 1000");
        check(PortalNotificationLogic.clampExpireTimeoutMs(1000) == 1000, "timeout 1000 -> 1000");
        check(PortalNotificationLogic.clampExpireTimeoutMs(5000) == 5000, "timeout 5000 -> 5000");
        check(PortalNotificationLogic.clampExpireTimeoutMs(60000) == 60000, "timeout 60000 -> 60000");
        check(PortalNotificationLogic.clampExpireTimeoutMs(60001) == 60000, "timeout 60001 -> 60000");
        check(PortalNotificationLogic.clampExpireTimeoutMs(Integer.MAX_VALUE) == 60000, "timeout MAX_VALUE -> 60000");

        /* 8. TokenBucket: deterministic burst 10, 1 token per 500ms */
        PortalNotificationLogic.TokenBucket tb = new PortalNotificationLogic.TokenBucket();
        for (int i = 0; i < 10; i++) {
            check(tb.tryAcquire(1000L), "burst token " + i);
        }
        check(tb.availableTokens() == 0, "0 tokens left after burst");
        check(!tb.tryAcquire(1000L), "11th at same ms rejected");
        check(!tb.tryAcquire(1499L), "+499ms still rejected");
        check(tb.tryAcquire(1500L), "+500ms refills 1 token");
        check(!tb.tryAcquire(1500L), "immediately empty again");
        check(!tb.tryAcquire(1750L), "+250ms rejected without losing partial progress");
        check(tb.tryAcquire(2000L), "+500ms since 1500 succeeds");
        check(!tb.tryAcquire(1800L), "backward clock jump stays throttled");
        /* Huge idle refills cleanly to burst=10 without overflow */
        for (int i = 0; i < 10; i++) {
            check(tb.tryAcquire(10_000_000_000L), "post-idle burst " + i);
        }
        check(!tb.tryAcquire(10_000_000_000L), "capped at burst 10 after huge idle");

        /* 9. androidNotifId mapping into [4000, 4999] */
        check(PortalNotificationLogic.androidNotifId(0) == 4000, "slot 0 -> 4000");
        check(PortalNotificationLogic.androidNotifId(31) == 4031, "slot 31 -> 4031");
        check(PortalNotificationLogic.androidNotifId(999) == 4999, "slot 999 -> 4999");
        check(PortalNotificationLogic.androidNotifId(1000) == 4000, "slot 1000 wraps -> 4000");
        check(PortalNotificationLogic.androidNotifId(-1) == 4999, "slot -1 -> 4999");
        int minId = PortalNotificationLogic.androidNotifId(Integer.MIN_VALUE);
        check(minId >= 4000 && minId <= 4999, "slot MIN_VALUE in [4000, 4999]: " + minId);

        /* 10. isValidPortalId */
        check(PortalNotificationLogic.isValidPortalId("notif-123"), "valid portal id");
        check(PortalNotificationLogic.isValidPortalId(repeat('a', 128)), "max len portal id");
        check(!PortalNotificationLogic.isValidPortalId(repeat('a', 129)), "overlong portal id rejected");
        check(!PortalNotificationLogic.isValidPortalId(""), "empty portal id rejected");
        check(!PortalNotificationLogic.isValidPortalId(null), "null portal id rejected");
        check(!PortalNotificationLogic.isValidPortalId("bad\nid"), "ctrl char portal id rejected");

        /* 11. formatNotificationTitle */
        check("".equals(PortalNotificationLogic.formatNotificationTitle("", "")), "both empty");
        check("".equals(PortalNotificationLogic.formatNotificationTitle(null, null)), "both null");
        check("Firefox".equals(PortalNotificationLogic.formatNotificationTitle("Firefox", "")), "summary empty");
        check("Alert".equals(PortalNotificationLogic.formatNotificationTitle("", "Alert")), "app empty");
        check("Firefox: Download complete".equals(
            PortalNotificationLogic.formatNotificationTitle("Firefox", "Download complete")), "app + summary");
        check("firefox".equals(
            PortalNotificationLogic.formatNotificationTitle("Firefox", "firefox")), "same case-insensitive no dup");
        check("Firefox".equals(
            PortalNotificationLogic.formatNotificationTitle("firefox", "Firefox")), "desktop-entry lower app + title summary");
        check("Firefox — Download complete".equals(
            PortalNotificationLogic.formatNotificationTitle("Firefox", "Firefox — Download complete")),
            "summary already prefixed with app + sep");
        check("Telegram: New message".equals(
            PortalNotificationLogic.formatNotificationTitle("Telegram", "Telegram: New message")),
            "summary already prefixed with app + colon");
        check("App: Apple pie".equals(
            PortalNotificationLogic.formatNotificationTitle("App", "Apple pie")),
            "word prefix without separator is NOT deduplicated");
        check(PortalNotificationLogic.formatNotificationTitle("App", repeat('z', 300)).length() == 200,
            "formatted title clamped to MAX_TITLE_CHARS");

        System.out.println("PORTAL_NOTIFICATION_LOGIC_TESTS_OK (" + checks + " checks)");
    }
}
