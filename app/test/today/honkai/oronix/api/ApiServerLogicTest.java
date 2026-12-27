package today.honkai.oronix.api;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Pure-JVM unit tests for {@link ApiServerLogic}.
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class ApiServerLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void testConstants() {
        check(ApiServerLogic.VAPI_MAGIC == 0x41504931, "VAPI_MAGIC == API1");
        check(ApiServerLogic.VAPI_PROTO_VER == 1, "VAPI_PROTO_VER == 1");
        check(ApiServerLogic.VAPI_HDR_SIZE == 24, "VAPI_HDR_SIZE == 24");
        check(ApiServerLogic.VAPI_MAX_PAYLOAD_LEN == 65536, "VAPI_MAX_PAYLOAD_LEN == 65536");
        check(ApiServerLogic.VAPI_MAX_PACKET_BYTES == 65560, "VAPI_MAX_PACKET_BYTES == 65560");
        check(ApiServerLogic.VAPI_MSG_REQ == 1, "VAPI_MSG_REQ");
        check(ApiServerLogic.VAPI_MSG_RESP == 2, "VAPI_MSG_RESP");
        check(ApiServerLogic.VAPI_MSG_EVENT == 3, "VAPI_MSG_EVENT");
        check(ApiServerLogic.VAPI_MSG_CANCEL == 4, "VAPI_MSG_CANCEL");
        check(ApiServerLogic.VAPI_FLAG_HAS_FD == 1, "VAPI_FLAG_HAS_FD");
        check(ApiServerLogic.VAPI_FLAG_STREAM == 2, "VAPI_FLAG_STREAM");
        check(ApiServerLogic.VAPI_FLAG_EOF == 4, "VAPI_FLAG_EOF");
        check(ApiServerLogic.VAPI_FLAG_ACTION_WAIT == 8, "VAPI_FLAG_ACTION_WAIT");
        check(ApiServerLogic.VAPI_EVENT_DATA == 1, "VAPI_EVENT_DATA");
        check(ApiServerLogic.VAPI_EVENT_ACTION_REQUIRED == 2, "VAPI_EVENT_ACTION_REQUIRED");
        check(ApiServerLogic.VAPI_EVENT_PROGRESS == 3, "VAPI_EVENT_PROGRESS");
        check(ApiServerLogic.VAPI_DEFAULT_TIMEOUT_MS == 15000, "VAPI_DEFAULT_TIMEOUT_MS");
        check(ApiServerLogic.VAPI_ACTION_TIMEOUT_MS == 65000, "VAPI_ACTION_TIMEOUT_MS");
    }

    private static void testPacketHeaderCodec() {
        String body = "{\"method\":\"device.battery\",\"params\":{}}";
        byte[] pkt = ApiServerLogic.encodePacket(
            ApiServerLogic.VAPI_MSG_REQ,
            ApiServerLogic.VAPI_FLAG_HAS_FD | ApiServerLogic.VAPI_FLAG_STREAM,
            0x01020304,
            -13,
            body);
        check(pkt.length == ApiServerLogic.VAPI_HDR_SIZE + body.length(), "encoded packet length");

        /* Little-endian magic 0x41504931 -> 0x31, 0x49, 0x50, 0x41 */
        check((pkt[0] & 0xFF) == 0x31 && (pkt[1] & 0xFF) == 0x49
            && (pkt[2] & 0xFF) == 0x50 && (pkt[3] & 0xFF) == 0x41, "little-endian magic");

        ApiServerLogic.PacketHeader hdr = ApiServerLogic.parseHeader(pkt, 0, pkt.length);
        check(hdr != null, "parseHeader succeeds");
        check(hdr.magic == ApiServerLogic.VAPI_MAGIC, "magic round-trip");
        check(hdr.version == ApiServerLogic.VAPI_PROTO_VER, "version round-trip");
        check(hdr.msgType == ApiServerLogic.VAPI_MSG_REQ, "msgType round-trip");
        check(hdr.flags == (ApiServerLogic.VAPI_FLAG_HAS_FD | ApiServerLogic.VAPI_FLAG_STREAM), "flags round-trip");
        check(hdr.reqId == 0x01020304, "reqId round-trip");
        check(hdr.err == -13, "negative err round-trip");
        check(hdr.payloadLen == body.length(), "payloadLen round-trip");

        /* Parse with non-zero offset */
        byte[] padded = new byte[pkt.length + 12];
        System.arraycopy(pkt, 0, padded, 7, pkt.length);
        ApiServerLogic.PacketHeader offHdr = ApiServerLogic.parseHeader(padded, 7, pkt.length);
        check(offHdr != null && offHdr.reqId == 0x01020304 && offHdr.payloadLen == body.length(),
            "parseHeader at non-zero offset");

        /* Exact max 65536-byte payload */
        StringBuilder maxSb = new StringBuilder(ApiServerLogic.VAPI_MAX_PAYLOAD_LEN);
        for (int i = 0; i < ApiServerLogic.VAPI_MAX_PAYLOAD_LEN; i++) maxSb.append('x');
        byte[] maxPkt = ApiServerLogic.encodePacket(ApiServerLogic.VAPI_MSG_EVENT, 0, 7, 0, maxSb.toString());
        check(maxPkt.length == ApiServerLogic.VAPI_MAX_PACKET_BYTES, "exact 65560-byte packet");
        ApiServerLogic.PacketHeader maxHdr = ApiServerLogic.parseHeader(maxPkt, 0, maxPkt.length);
        check(maxHdr != null && maxHdr.payloadLen == ApiServerLogic.VAPI_MAX_PAYLOAD_LEN, "max packet parses");

        /* Oversized UTF-8 payload clamped without splitting multibyte chars */
        StringBuilder utf8Sb = new StringBuilder();
        for (int i = 0; i < 25000; i++) utf8Sb.append('\u4e2d'); /* 3 bytes each = 75000 bytes */
        byte[] clamped = ApiServerLogic.encodePacket(ApiServerLogic.VAPI_MSG_EVENT, 0, 8, 0, utf8Sb.toString());
        ApiServerLogic.PacketHeader clHdr = ApiServerLogic.parseHeader(clamped, 0, clamped.length);
        check(clHdr != null && clHdr.payloadLen <= ApiServerLogic.VAPI_MAX_PAYLOAD_LEN
            && (clHdr.payloadLen % 3) == 0, "oversized UTF-8 clamped on codepoint boundary");

        /* Invalid headers rejected */
        check(ApiServerLogic.parseHeader(null, 0, 24) == null, "reject null");
        check(ApiServerLogic.parseHeader(pkt, -1, pkt.length) == null, "reject negative off");
        check(ApiServerLogic.parseHeader(pkt, 0, 23) == null, "reject < 24 bytes");
        check(ApiServerLogic.parseHeader(pkt, 0, pkt.length - 1) == null, "reject mismatched len < hdr+payload");
        check(ApiServerLogic.parseHeader(pkt, 4, pkt.length) == null, "reject out-of-bounds slice");

        byte[] badMagic = pkt.clone();
        badMagic[0] ^= 0xFF;
        check(ApiServerLogic.parseHeader(badMagic, 0, badMagic.length) == null, "reject bad magic");

        byte[] badVer = pkt.clone();
        badVer[4] = 2;
        check(ApiServerLogic.parseHeader(badVer, 0, badVer.length) == null, "reject bad version");

        byte[] badType0 = pkt.clone();
        badType0[6] = 0;
        check(ApiServerLogic.parseHeader(badType0, 0, badType0.length) == null, "reject msgType 0");

        byte[] badType5 = pkt.clone();
        badType5[6] = 5;
        check(ApiServerLogic.parseHeader(badType5, 0, badType5.length) == null, "reject msgType 5");

        byte[] badLen = new byte[ApiServerLogic.VAPI_HDR_SIZE];
        System.arraycopy(pkt, 0, badLen, 0, ApiServerLogic.VAPI_HDR_SIZE);
        ApiServerLogic.writeLe32(badLen, 20, ApiServerLogic.VAPI_MAX_PAYLOAD_LEN + 1);
        check(ApiServerLogic.parseHeader(badLen, 0, badLen.length) == null, "reject payloadLen > 65536");
    }

    private static void testRespEventAndErrorEncoders() {
        byte[] okResp = ApiServerLogic.encodeRespPacket(
            42, ApiBridgeLogic.RESULT_OK, "{\"ok\":true,\"code\":0,\"data\":{\"bytes\":123}}", true);
        ApiServerLogic.PacketHeader h = ApiServerLogic.parseHeader(okResp, 0, okResp.length);
        check(h != null && h.msgType == ApiServerLogic.VAPI_MSG_RESP && h.reqId == 42 && h.err == 0,
            "okResp header");
        check(h.flags == (ApiServerLogic.VAPI_FLAG_EOF | ApiServerLogic.VAPI_FLAG_HAS_FD),
            "okResp flags EOF | HAS_FD");

        /* Oversized response gracefully degrades to valid ERR_INTERNAL error JSON without HAS_FD */
        StringBuilder hugeJson = new StringBuilder(ApiServerLogic.VAPI_MAX_PAYLOAD_LEN + 100);
        hugeJson.append("{\"ok\":true,\"data\":\"");
        for (int i = 0; i < ApiServerLogic.VAPI_MAX_PAYLOAD_LEN; i++) hugeJson.append('a');
        hugeJson.append("\"}");
        byte[] overResp = ApiServerLogic.encodeRespPacket(43, ApiBridgeLogic.RESULT_OK, hugeJson.toString(), true);
        ApiServerLogic.PacketHeader oh = ApiServerLogic.parseHeader(overResp, 0, overResp.length);
        check(oh != null && oh.err == ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_INTERNAL),
            "oversized resp degrades to ERR_INTERNAL");
        check((oh.flags & ApiServerLogic.VAPI_FLAG_HAS_FD) == 0 && (oh.flags & ApiServerLogic.VAPI_FLAG_EOF) != 0,
            "oversized resp drops HAS_FD and keeps EOF");
        String overBody = new String(overResp, ApiServerLogic.VAPI_HDR_SIZE, oh.payloadLen, StandardCharsets.UTF_8);
        Map<String, Object> overMap = ApiBridgeLogic.parseJsonObject(overBody);
        check(!ApiBridgeLogic.getJsonBoolean(overMap, "ok", true), "oversized fallback is valid error JSON");

        /* Event encoder: ACTION_REQUIRED sets VAPI_FLAG_ACTION_WAIT; DATA sets 0 */
        byte[] dataEv = ApiServerLogic.encodeEventPacket(
            9, ApiServerLogic.VAPI_EVENT_DATA, "{\"event_type\":1,\"data\":{\"seq\":1}}");
        ApiServerLogic.PacketHeader dh = ApiServerLogic.parseHeader(dataEv, 0, dataEv.length);
        check(dh != null && dh.msgType == ApiServerLogic.VAPI_MSG_EVENT && dh.flags == 0 && dh.err == 0,
            "DATA event header");

        byte[] actEv = ApiServerLogic.encodeEventPacket(
            9, ApiServerLogic.VAPI_EVENT_ACTION_REQUIRED, "{\"event_type\":2,\"data\":{\"action_kind\":\"confirm\"}}");
        ApiServerLogic.PacketHeader ah = ApiServerLogic.parseHeader(actEv, 0, actEv.length);
        check(ah != null && ah.msgType == ApiServerLogic.VAPI_MSG_EVENT
            && ah.flags == ApiServerLogic.VAPI_FLAG_ACTION_WAIT, "ACTION_REQUIRED sets ACTION_WAIT");

        /* Error response encoder */
        byte[] errPkt = ApiServerLogic.encodeErrorRespPacket(
            15, ApiBridgeLogic.ERR_POLICY_DENIED, "Camera is OFF");
        ApiServerLogic.PacketHeader eh = ApiServerLogic.parseHeader(errPkt, 0, errPkt.length);
        check(eh != null && eh.msgType == ApiServerLogic.VAPI_MSG_RESP && eh.reqId == 15
            && eh.flags == ApiServerLogic.VAPI_FLAG_EOF && eh.err == -13, "error resp header");
        String errBody = new String(errPkt, ApiServerLogic.VAPI_HDR_SIZE, eh.payloadLen, StandardCharsets.UTF_8);
        Map<String, Object> errObj = ApiBridgeLogic.parseJsonObject(errBody);
        check(ApiBridgeLogic.getJsonInt(errObj, "code", 0) == ApiBridgeLogic.ERR_POLICY_DENIED, "error code");
        check("Camera is OFF".equals(ApiBridgeLogic.getJsonString(errObj, "message", "")), "error message");

        /* encodeErrorRespPacket with RESULT_OK coerces to ERR_INTERNAL */
        byte[] coercePkt = ApiServerLogic.encodeErrorRespPacket(16, ApiBridgeLogic.RESULT_OK, "oops");
        ApiServerLogic.PacketHeader ch = ApiServerLogic.parseHeader(coercePkt, 0, coercePkt.length);
        check(ch != null && ch.err == -5, "RESULT_OK coerced to ERR_INTERNAL (-5)");
    }

    private static void testRequestParser() {
        ApiServerLogic.ParsedRequest r1 = ApiServerLogic.parseRequestJson(
            "{\"method\":\"device.vibrate\",\"params\":{\"duration_ms\":250,\"force\":true}}");
        check(r1 != null && "device.vibrate".equals(r1.method), "method extracted");
        Map<String, Object> p1 = ApiBridgeLogic.parseJsonObject(r1.paramsJson);
        check(ApiBridgeLogic.getJsonInt(p1, "duration_ms", 0) == 250
            && ApiBridgeLogic.getJsonBoolean(p1, "force", false), "params re-serialized cleanly");

        /* Missing or null params default to "{}" */
        ApiServerLogic.ParsedRequest rMissing = ApiServerLogic.parseRequestJson("{\"method\":\"device.battery\"}");
        check(rMissing != null && "device.battery".equals(rMissing.method) && "{}".equals(rMissing.paramsJson),
            "missing params defaults to {}");

        ApiServerLogic.ParsedRequest rNull = ApiServerLogic.parseRequestJson(
            "{\"method\":\"device.battery\",\"params\":null}");
        check(rNull != null && "{}".equals(rNull.paramsJson), "null params defaults to {}");

        /* Byte-slice overload */
        byte[] raw = "XX{\"method\":\"system.status\"}YY".getBytes(StandardCharsets.UTF_8);
        ApiServerLogic.ParsedRequest rSlice = ApiServerLogic.parseRequestJson(raw, 2, raw.length - 4);
        check(rSlice != null && "system.status".equals(rSlice.method) && "{}".equals(rSlice.paramsJson),
            "byte slice parseRequestJson");

        /* Rejections */
        check(ApiServerLogic.parseRequestJson((String) null) == null, "reject null");
        check(ApiServerLogic.parseRequestJson("") == null, "reject empty");
        check(ApiServerLogic.parseRequestJson("{}") == null, "reject missing method");
        check(ApiServerLogic.parseRequestJson("{\"method\":123}") == null, "reject non-string method");
        check(ApiServerLogic.parseRequestJson("{\"method\":\"BAD.METHOD\"}") == null, "reject invalid method");
        check(ApiServerLogic.parseRequestJson("{\"method\":\"device.battery\",\"params\":[]}") == null,
            "reject array params");
        check(ApiServerLogic.parseRequestJson("{\"method\":\"device.battery\",\"params\":\"str\"}") == null,
            "reject string params");
        check(ApiServerLogic.parseRequestJson("{\"method\":\"device.battery\",\"params\":42}") == null,
            "reject number params");
        check(ApiServerLogic.parseRequestJson("not-json") == null, "reject malformed JSON");
    }

    private static void testActionTokenExtractionAndRedaction() {
        String validTok = "0123456789abcdefdeadbeefcafebabe";
        String nested = "{\"event_type\":2,\"data\":{\"action_token\":\"" + validTok
            + "\",\"action_kind\":\"confirm\",\"ttl_ms\":30000}}";
        check(validTok.equals(ApiServerLogic.extractActionToken(nested)), "extract nested data.action_token");

        String topLevel = "{\"action_token\":\"" + validTok + "\"}";
        check(validTok.equals(ApiServerLogic.extractActionToken(topLevel)), "extract top-level action_token");

        /* Invalid tokens rejected */
        check(ApiServerLogic.extractActionToken("{\"data\":{\"action_token\":\"SHORT\"}}") == null,
            "reject short token");
        check(ApiServerLogic.extractActionToken("{\"data\":{\"action_token\":\"" + validTok.toUpperCase() + "\"}}") == null,
            "reject uppercase token");
        check(ApiServerLogic.extractActionToken("{\"event_type\":2,\"data\":{\"action_kind\":\"confirm\"}}") == null,
            "missing token -> null");
        check(ApiServerLogic.extractActionToken("not-json") == null, "malformed json -> null");
        check(ApiServerLogic.extractActionToken(null) == null, "null -> null");

        /* Redaction removes token while preserving non-secret event fields */
        String redacted = ApiServerLogic.redactActionToken(nested);
        check(!redacted.contains(validTok), "redacted payload drops action_token value");
        check(ApiServerLogic.extractActionToken(redacted) == null, "redacted payload has no extractable token");
        Map<String, Object> rm = ApiBridgeLogic.parseJsonObject(redacted);
        check(ApiBridgeLogic.getJsonInt(rm, "event_type", 0) == ApiServerLogic.VAPI_EVENT_ACTION_REQUIRED,
            "redacted preserves event_type");
        @SuppressWarnings("unchecked")
        Map<String, Object> rdata = (Map<String, Object>) rm.get("data");
        check(rdata != null && "confirm".equals(ApiBridgeLogic.getJsonString(rdata, "action_kind", "")),
            "redacted preserves action_kind");
    }

    @SuppressWarnings("unchecked")
    private static void testSystemStatusBuilder() {
        int sf = ApiBridgeLogic.packStatusFlags(true, true, false, 3);
        int packed = ApiBridgeLogic.defaultDomainPoliciesPacked();
        String json = ApiServerLogic.buildSystemStatusJson(
            "connected", true, true, true, true, 1, sf, packed, 3);
        Map<String, Object> env = ApiBridgeLogic.parseJsonObject(json);
        check(ApiBridgeLogic.getJsonBoolean(env, "ok", false), "envelope ok=true");
        check(ApiBridgeLogic.getJsonInt(env, "code", -1) == 0, "envelope code=0");

        Map<String, Object> data = (Map<String, Object>) env.get("data");
        check(data != null, "envelope has data map");
        check("connected".equals(ApiBridgeLogic.getJsonString(data, "companion_state", "")), "companion_state");
        check(ApiBridgeLogic.getJsonBoolean(data, "enabled_in_oronix", false), "enabled_in_oronix");
        check(ApiBridgeLogic.getJsonBoolean(data, "installed", false), "installed");
        check(ApiBridgeLogic.getJsonBoolean(data, "signature_valid", false), "signature_valid");
        check(ApiBridgeLogic.getJsonBoolean(data, "bound", false), "bound");
        check(ApiBridgeLogic.getJsonInt(data, "protocol_version", 0) == 1, "protocol_version");
        check(ApiBridgeLogic.getJsonInt(data, "status_flags", 0) == sf, "status_flags");
        check(ApiBridgeLogic.getJsonInt(data, "active_calls", -1) == 3, "active_calls");

        Map<String, Object> domains = (Map<String, Object>) data.get("domains");
        check(domains != null && domains.size() == ApiBridgeLogic.DOMAIN_COUNT, "all 5 domains present when bound");
        Map<String, Object> devDom = (Map<String, Object>) domains.get("device");
        check(devDom != null && "allow".equals(ApiBridgeLogic.getJsonString(devDom, "policy", "")),
            "device policy allow");
        Map<String, Object> uiDom = (Map<String, Object>) domains.get("ui");
        check(uiDom != null && "ask".equals(ApiBridgeLogic.getJsonString(uiDom, "policy", "")),
            "ui policy ask");

        /* Unbound status zeroes protocol/flags and returns empty domains map */
        String unboundJson = ApiServerLogic.buildSystemStatusJson(
            "disabled_in_oronix", false, true, true, false, 1, sf, packed, 0);
        Map<String, Object> uenv = ApiBridgeLogic.parseJsonObject(unboundJson);
        Map<String, Object> udata = (Map<String, Object>) uenv.get("data");
        check(udata != null && !ApiBridgeLogic.getJsonBoolean(udata, "bound", true), "unbound bound=false");
        check(ApiBridgeLogic.getJsonInt(udata, "protocol_version", -1) == 0, "unbound protocol_version=0");
        check(ApiBridgeLogic.getJsonInt(udata, "status_flags", -1) == 0, "unbound status_flags=0");
        Map<String, Object> udom = (Map<String, Object>) udata.get("domains");
        check(udom != null && udom.isEmpty(), "unbound domains is empty map");
    }

    public static void main(String[] args) {
        testConstants();
        testPacketHeaderCodec();
        testRespEventAndErrorEncoders();
        testRequestParser();
        testActionTokenExtractionAndRedaction();
        testSystemStatusBuilder();
        System.out.println("ApiServerLogicTest: " + passed + " checks passed");
    }
}
