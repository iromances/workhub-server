package cn.aslight.workhub.service.ops.lts;

import cn.aslight.workhub.model.ops.ElkSystemAlertLog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 把 LTS 返回的一条日志（{@code content} 原文加 {@code labels}）解析成平台通用的日志事件（REQ-ac608c0d）。
 * 字段口径与 ES 路径相同：JSON 行按配置的字段名取值；不是 JSON 时整行当作消息，服务名和级别取 {@code labels}。
 */
final class LtsLogContentParser {

    static final int MAX_MESSAGE_LENGTH = 8_000;
    static final int MAX_STACK_LENGTH = 100_000;
    private static final int MAX_SHORT_LENGTH = 255;
    private static final int MAX_ID_LENGTH = 128;
    /** 序列号是「秒（10 位）加纳秒（9 位）」的 19 位数字。 */
    private static final int LINE_NUM_LENGTH = 19;

    /** 解析出的事件；{@code truncated} 表示有字段因为太长被截断。 */
    record Parsed(ElkSystemAlertLog event, boolean truncated) {
    }

    private final ObjectMapper objectMapper;

    LtsLogContentParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    Parsed parse(LtsAlertRuntimeConfig config, String streamId, JsonNode log) {
        String lineNum = text(log, "line_num");
        if (lineNum == null) {
            throw new IllegalStateException("LTS日志缺少序列号");
        }
        Instant occurredAt = eventTime(lineNum);
        JsonNode contentNode = log.get("content");
        if (contentNode == null || contentNode.isNull()) {
            throw new IllegalStateException("LTS日志缺少原文");
        }
        String content = contentNode.isTextual() ? contentNode.asText() : contentNode.toString();
        JsonNode labels = log.path("labels");

        String serviceName;
        String level;
        String logger = null;
        String message;
        String errorType = null;
        String stackTrace = null;
        String traceId = null;
        String requestId = null;
        JsonNode json = isJson(config) ? readObject(content) : null;
        if (json != null) {
            serviceName = firstText(json, labels, config.serviceField());
            level = firstText(json, labels, config.levelField());
            logger = textAt(json, config.loggerField());
            message = textAt(json, config.messageField());
            errorType = textAt(json, config.errorTypeField());
            stackTrace = textAt(json, config.stackTraceField());
            traceId = textAt(json, config.traceIdField());
            requestId = textAt(json, config.requestIdField());
        } else {
            serviceName = textAt(labels, config.serviceField());
            level = textAt(labels, config.levelField());
            message = content;
        }
        level = (level == null ? config.errorLevel() : level).toUpperCase(Locale.ROOT);
        boolean truncated = tooLong(logger, MAX_SHORT_LENGTH) || tooLong(message, MAX_MESSAGE_LENGTH)
                || tooLong(errorType, MAX_SHORT_LENGTH) || tooLong(stackTrace, MAX_STACK_LENGTH)
                || tooLong(traceId, MAX_ID_LENGTH) || tooLong(requestId, MAX_ID_LENGTH);
        ElkSystemAlertLog event = new ElkSystemAlertLog(
                sourceEventId(streamId, lineNum),
                serviceName,
                level,
                truncate(logger, MAX_SHORT_LENGTH),
                truncate(message, MAX_MESSAGE_LENGTH),
                truncate(errorType, MAX_SHORT_LENGTH),
                truncate(stackTrace, MAX_STACK_LENGTH),
                truncate(traceId, MAX_ID_LENGTH),
                truncate(requestId, MAX_ID_LENGTH),
                occurredAt
        );
        return new Parsed(event, truncated);
    }

    /** 事件时间取序列号里的时间并截到毫秒，与 ES 路径的毫秒精度一致；序列号格式不对时报错，不猜。 */
    static Instant eventTime(String lineNum) {
        if (lineNum.length() != LINE_NUM_LENGTH || !lineNum.chars().allMatch(Character::isDigit)) {
            throw new IllegalStateException("LTS日志序列号非法");
        }
        long seconds;
        long nanos;
        try {
            seconds = Long.parseLong(lineNum.substring(0, LINE_NUM_LENGTH - 9));
            nanos = Long.parseLong(lineNum.substring(LINE_NUM_LENGTH - 9));
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("LTS日志序列号非法", ex);
        }
        return Instant.ofEpochSecond(seconds, nanos).truncatedTo(ChronoUnit.MILLIS);
    }

    /** 指纹是「日志流ID:序列号」的摘要，重读不变。 */
    static String sourceEventId(String streamId, String lineNum) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((streamId + ":" + lineNum).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("无法生成LTS事件指纹", ex);
        }
    }

    private static boolean isJson(LtsAlertRuntimeConfig config) {
        return !LtsAlertRuntimeConfigService.FORMAT_TEXT.equalsIgnoreCase(config.contentFormat());
    }

    /** 只认 JSON 对象；别的内容（普通文本、数组、截断的 JSON）按纯文本处理。 */
    private JsonNode readObject(String content) {
        try {
            JsonNode node = objectMapper.readTree(content);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /** 先取 JSON 里的字段，取不到再取 labels（内置字段在 labels 里）。 */
    private static String firstText(JsonNode json, JsonNode labels, String field) {
        String value = textAt(json, field);
        return value != null ? value : textAt(labels, field);
    }

    private static String textAt(JsonNode node, String dottedPath) {
        if (node == null || dottedPath == null) {
            return null;
        }
        JsonNode current = node;
        for (String part : dottedPath.split("\\.")) {
            current = current.path(part);
        }
        return current.isTextual() ? trim(current.asText()) : null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return trim(value.asText());
    }

    private static boolean tooLong(String value, int maximum) {
        return value != null && value.length() > maximum;
    }

    private static String truncate(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static String trim(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
