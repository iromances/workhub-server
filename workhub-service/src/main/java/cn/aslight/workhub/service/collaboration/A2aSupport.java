package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.service.mcp.McpCryptoSupport;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/** REQ-79894896：A2A 两方向共用的常量与小工具。默认值集中在这里，其他类只引用，不各自写死。 */
public final class A2aSupport {
    private A2aSupport() {}

    public static final int TEXT_MAX = 12_000;
    public static final int RESULT_MAX = 256 * 1024;
    public static final int DEFAULT_INPUT_MAX = 65_536;
    public static final int PREVIEW_CHARS = 500;
    public static final int MESSAGE_ID_MAX = 100;
    public static final String CREDENTIAL_PREFIX = "wh_a2a_";
    public static final String EVENT_TASK = "TASK";
    public static final String EVENT_DELEGATION = "DELEGATION";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder CODE = Base64.getUrlEncoder().withoutPadding();

    public static String id() { return java.util.UUID.randomUUID().toString(); }

    /** 服务码：12 字节随机数的 URL 安全 Base64，恰好 16 位。 */
    public static String serviceCode() {
        byte[] bytes = new byte[12];
        RANDOM.nextBytes(bytes);
        return CODE.encodeToString(bytes);
    }

    /** 调用凭据的明文，只在创建时出现一次；库里只保存摘要和显示前缀。 */
    public static String credentialToken() { return McpCryptoSupport.randomToken(CREDENTIAL_PREFIX, 32); }

    public static String hash(String data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    /** 紧凑 JSON：字段顺序保留，用作内容摘要和结构化成果的存储格式。 */
    public static String compact(ObjectMapper json, Object value) { return json.writeValueAsString(value); }

    public static List<String> strings(ObjectMapper json, String encoded) {
        return encoded == null || encoded.isBlank() ? List.of() : List.of(json.readValue(encoded, String[].class));
    }

    public static LocalDateTime now(Clock clock) {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    public static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    public static String preview(String value) { return cut(value, PREVIEW_CHARS); }

    /** 任务与委派的每次状态变化写一条只追加的事件；说明里只放标识、状态、原因代码和操作者，不放正文。 */
    public static void event(JdbcTemplate db, String targetType, String targetId, String type, String actor, String detail,
                             LocalDateTime now) {
        db.update("""
            insert into pm_a2a_event(id,target_type,target_id,event_type,actor_ref,detail,created_at)
            values(?,?,?,?,?,?,?)
            """, id(), targetType, targetId, type, cut(actor, 200), cut(detail == null ? type : detail, 500), now);
    }
}
