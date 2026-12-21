package cn.aslight.workhub.service.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 轮次工具令牌的短摘要（REQ-a365eca5）。MCP 调用日志和轮次结束日志各记一次同一个值，
 * 事后据此把一次排查里的工具调用聚到同一轮；不写令牌明文，也不为埋点查库。
 */
public final class AgentTurnKey {

    private AgentTurnKey() {
    }

    /** 令牌的 SHA-256 前 8 个字节，写成 16 位小写十六进制；没有令牌时返回 null。 */
    public static String of(String toolToken) {
        if (toolToken == null || toolToken.isBlank()) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(toolToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前运行环境不支持 SHA-256", ex);
        }
    }
}
