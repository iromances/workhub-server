package cn.aslight.workhub.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * REQ-79894896：A2A 对外入口的调用留痕，做法同 MCP 的审计日志。每次协议调用追加一行 JSON，只记凭据名称、服务、操作、
 * 状态码与耗时，不记正文。401、403 与限流按分钟计数，超过阈值打一条告警日志。
 */
public final class A2aAuditLogger {
    static final int ALERT_PER_MINUTE = 30;
    private static final Logger log = LoggerFactory.getLogger(A2aAuditLogger.class);

    private final Path path;
    private final AtomicLong minute = new AtomicLong(-1);
    private final AtomicInteger refused = new AtomicInteger();
    private volatile boolean alerted;

    public A2aAuditLogger(Path path) {
        this.path = path;
    }

    /** 环境变量 WORKHUB_A2A_AUDIT_LOG 可改路径；默认 logs/a2a-audit.jsonl。 */
    public static A2aAuditLogger create() {
        String configured = System.getenv("WORKHUB_A2A_AUDIT_LOG");
        return new A2aAuditLogger(Path.of(configured == null || configured.isBlank() ? "logs/a2a-audit.jsonl" : configured));
    }

    /** 追加一行。写失败只打日志，不影响请求。 */
    public void record(String credential, String service, String method, String operation, int status, long durationMillis,
                       String remoteAddress, String reason, boolean countsAsRefused) {
        var line = new LinkedHashMap<String, Object>();
        line.put("timestamp", Instant.now().toString());
        line.put("credential", credential);
        line.put("service", service);
        line.put("method", method);
        line.put("operation", operation);
        line.put("status", status);
        line.put("durationMs", durationMillis);
        line.put("remoteAddr", remoteAddress);
        line.put("reason", reason);
        try {
            write(line);
        } catch (IOException ex) {
            log.warn("A2A 审计日志写入失败：{}", ex.getMessage());
        }
        if (countsAsRefused) alert();
    }

    private synchronized void write(Map<String, Object> line) throws IOException {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Files.writeString(path, json(line) + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** 每分钟拒绝或限流超过阈值时告警一次，下一分钟重新计数。 */
    private void alert() {
        long current = System.currentTimeMillis() / 60_000;
        long previous = minute.getAndSet(current);
        if (previous != current) {
            refused.set(0);
            alerted = false;
        }
        if (!alerted && refused.incrementAndGet() > ALERT_PER_MINUTE) {
            alerted = true;
            log.warn("A2A 入口本分钟被拒绝或限流的请求超过 {} 次", ALERT_PER_MINUTE);
        }
    }

    /** 不依赖 JSON 库的手写序列化：字段固定、取值都是简单类型。 */
    static String json(Map<String, Object> line) {
        var out = new StringBuilder("{");
        boolean first = true;
        for (var entry : line.entrySet()) {
            if (!first) out.append(',');
            first = false;
            out.append('"').append(escape(entry.getKey())).append("\":");
            Object value = entry.getValue();
            if (value == null) out.append("null");
            else if (value instanceof Number || value instanceof Boolean) out.append(value);
            else out.append('"').append(escape(String.valueOf(value))).append('"');
        }
        return out.append('}').toString();
    }

    private static String escape(String text) {
        var out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c < 0x20 ? String.format("\\u%04x", (int) c) : c);
            }
        }
        return out.toString();
    }
}
