package cn.aslight.workhub.service.ops.lts;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 华为云 API 的 AK/SK 请求签名，算法名 {@code SDK-HMAC-SHA256}（REQ-ac608c0d）。
 * 只做计算，不发请求。SK 只参与运算，不出现在任何返回值和异常信息里。
 *
 * <p>规范请求依次是：HTTP 方法、规范 URI、规范查询串、规范化头部、已签名头部列表、正文的 SHA-256，各占一行。
 * 待签字符串依次是：算法名、{@code X-Sdk-Date}、规范请求的 SHA-256，各占一行。签名是用 SK 对待签字符串做 HMAC-SHA256。
 * 本项目只调用不带查询串的接口，所以规范查询串恒为空。
 */
final class HuaweiRequestSigner {

    static final String ALGORITHM = "SDK-HMAC-SHA256";
    static final String DATE_HEADER = "X-Sdk-Date";
    static final String SIGNED_HEADERS = "content-type;host;x-sdk-date";
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    /** RFC 3986 的非保留字符；路径段里其余字符按 UTF-8 百分号编码，斜杠是分隔符不编码。 */
    private static final String UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";

    private HuaweiRequestSigner() {
    }

    /** 一次请求要带的两个头：日期和 Authorization。 */
    record Signed(String date, String authorization) {
    }

    static Signed sign(String method, URI uri, String contentType, byte[] body, String ak, String sk, Instant now) {
        String date = DATE_FORMAT.format(now);
        // 本项目调用的接口不带查询串，规范查询串恒为空；单独留成参数是为了能用官方文档的样例校验拼法。
        String canonical = canonicalRequest(method, uri, "", contentType, date, body);
        String toSign = ALGORITHM + "\n" + date + "\n" + sha256(canonical);
        String signature = hmacSha256(sk, toSign);
        return new Signed(date, ALGORITHM + " Access=" + ak + ", SignedHeaders=" + SIGNED_HEADERS + ", Signature=" + signature);
    }

    /**
     * 规范请求，共六段：方法、规范 URI、规范查询串、规范头部、已签名头部列表、正文摘要，段与段之间换行，结尾不带换行。
     * 每个头部行自带换行，头部段与已签名头部列表之间再空一行。
     */
    static String canonicalRequest(String method, URI uri, String canonicalQuery, String contentType, String date, byte[] body) {
        return method.toUpperCase(Locale.ROOT) + "\n"
                + canonicalPath(uri.getRawPath()) + "\n"
                + (canonicalQuery == null ? "" : canonicalQuery) + "\n"
                + "content-type:" + headerValue(contentType) + "\n"
                + "host:" + headerValue(uri.getRawAuthority()) + "\n"
                + DATE_HEADER.toLowerCase(Locale.ROOT) + ":" + date + "\n"
                + "\n"
                + SIGNED_HEADERS + "\n"
                + sha256(body == null ? new byte[0] : body);
    }

    /** 待签字符串：算法名、日期、规范请求的摘要，各占一行。 */
    static String stringToSign(String date, String canonicalRequest) {
        return ALGORITHM + "\n" + date + "\n" + sha256(canonicalRequest);
    }

    /** 用 SK 对待签字符串做 HMAC-SHA256，结果是小写十六进制。 */
    static String signature(String sk, String stringToSign) {
        return hmacSha256(sk, stringToSign);
    }

    static String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().withLowerCase().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception ex) {
            throw new IllegalStateException("无法计算摘要", ex);
        }
    }

    private static String hmacSha256(String sk, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(sk.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().withLowerCase().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("无法计算请求签名", ex);
        }
    }

    /** 头部值去首尾空白后转小写。 */
    private static String headerValue(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    /** 路径按段做 RFC 3986 编码：非保留字符原样，其余按 UTF-8 百分号编码；斜杠是分隔符，不编码。 */
    static String canonicalPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        StringBuilder result = new StringBuilder();
        // 保留开头和结尾的空段：开头的空段就是绝对路径那个斜杠，结尾的空段是末尾斜杠，都不能丢。
        String[] segments = rawPath.split("/", -1);
        for (int index = 0; index < segments.length; index++) {
            if (index > 0) {
                result.append('/');
            }
            byte[] bytes = segments[index].getBytes(StandardCharsets.UTF_8);
            for (byte current : bytes) {
                int unsigned = current & 0xFF;
                char character = (char) unsigned;
                if (unsigned < 128 && UNRESERVED.indexOf(character) >= 0) {
                    result.append(character);
                } else {
                    result.append('%').append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0x0F]);
                }
            }
        }
        return result.toString();
    }
}
