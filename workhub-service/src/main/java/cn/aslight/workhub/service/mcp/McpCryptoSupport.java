package cn.aslight.workhub.service.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * MCP OAuth 令牌、PKCE 与冻结参数指纹安全工具类。
 */
public final class McpCryptoSupport {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private McpCryptoSupport() {
    }

    public static String randomToken(String prefix, int randomBytes) {
        byte[] bytes = new byte[Math.max(16, randomBytes)];
        SECURE_RANDOM.nextBytes(bytes);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        return (prefix == null ? "" : prefix) + encoded;
    }

    public static String sha256Hex(String input) {
        if (input == null) {
            return "";
        }
        return HexFormat.of().formatHex(sha256Bytes(input));
    }

    public static boolean verifyPkceS256(String codeVerifier, String expectedChallenge) {
        if (codeVerifier == null || codeVerifier.length() < 43 || codeVerifier.length() > 128
                || expectedChallenge == null || expectedChallenge.isBlank()) {
            return false;
        }
        String computed = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256Bytes(codeVerifier));
        return constantTimeEquals(computed, expectedChallenge.trim());
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static String canonicalJson(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "{}";
        }
        try {
            Object raw = CANONICAL_MAPPER.treeToValue(node, Object.class);
            return CANONICAL_MAPPER.writeValueAsString(raw);
        } catch (Exception ignored) {
            return node.toString();
        }
    }

    private static byte[] sha256Bytes(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
