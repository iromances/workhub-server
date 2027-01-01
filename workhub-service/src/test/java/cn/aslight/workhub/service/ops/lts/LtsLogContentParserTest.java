package cn.aslight.workhub.service.ops.lts;

import cn.aslight.workhub.model.ops.ElkSystemAlertLog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LTS 日志行 → 平台日志事件。序列号当时间用、字段名可配、超长截断，这几条是采集和检索共用的口径。 */
class LtsLogContentParserTest {

    /** 2026-12-25T09:34:19Z 加 123456789 纳秒。 */
    private static final String LINE = "1798191259123456789";
    private final ObjectMapper json = new ObjectMapper();
    private final LtsLogContentParser parser = new LtsLogContentParser(json);

    @Test
    void jsonLineIsMappedByTheConfiguredFieldNames() throws Exception {
        var log = json.readTree("{\"line_num\":\"" + LINE + "\",\"labels\":{\"appName\":\"scf-payment\",\"level\":\"ERROR\"},\"content\":"
                + "\"{\\\"appName\\\":\\\"scf-payment\\\",\\\"level\\\":\\\"error\\\",\\\"logger_name\\\":\\\"PayService\\\",\\\"message\\\":\\\"支付回调失败\\\","
                + "\\\"error_type\\\":\\\"IllegalStateException\\\",\\\"stack_trace\\\":\\\"stack\\\",\\\"TID\\\":\\\"trace-1\\\",\\\"request_id\\\":\\\"req-1\\\"}\"}");

        var parsed = parser.parse(config("JSON"), "stream-1", log);

        assertFalse(parsed.truncated());
        assertEquals(new ElkSystemAlertLog(LtsLogContentParser.sourceEventId("stream-1", LINE), "scf-payment", "ERROR", "PayService",
                "支付回调失败", "IllegalStateException", "stack", "trace-1", "req-1", Instant.parse("2026-12-25T09:34:19.123Z")), parsed.event());
    }

    @Test
    void serviceAndLevelFallBackToLabelsAndLevelDefaultsToTheErrorLevel() throws Exception {
        var log = json.readTree("{\"line_num\":\"" + LINE + "\",\"labels\":{\"appName\":\"scf-settlement\"},"
                + "\"content\":\"{\\\"message\\\":\\\"只有消息\\\"}\"}");

        var event = parser.parse(config("JSON"), "stream-1", log).event();

        assertEquals("scf-settlement", event.serviceName());
        // 没有级别字段的行按错误级别处理：LTS 这边是带着级别过滤条件查的，查回来的本来就该是错误日志。
        assertEquals("ERROR", event.level());
        assertEquals("只有消息", event.message());
        assertNull(event.title());
    }

    @Test
    void plainTextLineUsesTheWholeContentAsMessage() throws Exception {
        var log = json.readTree("{\"line_num\":\"" + LINE + "\",\"labels\":{\"appName\":\"scf-payment\",\"level\":\"WARN\"},"
                + "\"content\":\"2026-12-25 09:34:19 WARN  something went wrong\"}");

        var event = parser.parse(config("TEXT"), "stream-1", log).event();

        assertEquals("2026-12-25 09:34:19 WARN  something went wrong", event.message());
        assertEquals("scf-payment", event.serviceName());
        assertEquals("WARN", event.level());
        // JSON 模式下遇到不是 JSON 对象的行，也按纯文本处理，不丢日志。
        assertEquals("not json at all",
                parser.parse(config("JSON"), "stream-1", json.readTree("{\"line_num\":\"" + LINE + "\",\"content\":\"not json at all\"}"))
                        .event().message());
    }

    @Test
    void eventTimeComesFromTheSerialNumberAtMillisecondPrecision() {
        assertEquals(Instant.parse("2026-12-25T09:34:19.123Z"), LtsLogContentParser.eventTime(LINE));
        assertEquals(Instant.parse("2026-12-25T09:34:19Z"), LtsLogContentParser.eventTime("1798191259000000000"));
        for (String bad : new String[]{"1798191259", "179819125912345678", "17981912591234567890", "17981912591234567ab", ""}) {
            assertEquals("LTS日志序列号非法",
                    assertThrows(IllegalStateException.class, () -> LtsLogContentParser.eventTime(bad)).getMessage(), bad);
        }
    }

    @Test
    void rowsWithoutSerialNumberOrContentAreRejectedNotGuessed() throws Exception {
        assertEquals("LTS日志缺少序列号", assertThrows(IllegalStateException.class,
                () -> parser.parse(config("JSON"), "s", json.readTree("{\"content\":\"{}\"}"))).getMessage());
        assertEquals("LTS日志缺少原文", assertThrows(IllegalStateException.class,
                () -> parser.parse(config("JSON"), "s", json.readTree("{\"line_num\":\"" + LINE + "\"}"))).getMessage());
    }

    @Test
    void fingerprintIsStablePerStreamAndSerialNumber() {
        String first = LtsLogContentParser.sourceEventId("stream-1", LINE);
        assertEquals(64, first.length());
        assertTrue(first.matches("[a-f0-9]{64}"));
        assertEquals(sha256("stream-1:" + LINE), first);
        // 换一条日志流，同一条序列号的指纹不同。
        assertNotEquals(first, sha256("stream-2:" + LINE));
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void overlongFieldsAreCutAndFlagged() throws Exception {
        String content = json.writeValueAsString(java.util.Map.of("appName", "a", "level", "ERROR",
                "message", "m".repeat(8_001), "stack_trace", "s".repeat(100_001), "logger_name", "l".repeat(256), "TID", "t".repeat(129)));
        var log = json.readTree(json.createObjectNode().put("line_num", LINE).put("content", content).toString());

        var parsed = parser.parse(config("JSON"), "stream-1", log);

        assertTrue(parsed.truncated());
        assertEquals(8_000, parsed.event().message().length());
        assertEquals(100_000, parsed.event().stackTrace().length());
        // logger 名落在 title 位上，与 ES 路径一致，截到 255。
        assertEquals(255, parsed.event().title().length());
        assertEquals(128, parsed.event().traceId().length());
    }

    private static LtsAlertRuntimeConfig config(String format) {
        return new LtsAlertRuntimeConfig(true, "cn-north-4", "https://lts.cn-north-4.myhuaweicloud.com", "project-1", "ak", "sk",
                5, 30, 500, 2000, 10, true, 4, format, "appName", "level", "ERROR", "logger_name", "message",
                "error_type", "stack_trace", "TID", "request_id");
    }
}
