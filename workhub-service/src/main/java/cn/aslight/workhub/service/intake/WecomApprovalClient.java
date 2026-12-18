package cn.aslight.workhub.service.intake;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** 原生审批只读接口。仅接受编号，访问地址和凭据均由服务端控制。 */
@Component
public class WecomApprovalClient {
    private static final String BASE = "https://qyapi.weixin.qq.com/cgi-bin/";
    private static final int JSON_LIMIT = 4 * 1024 * 1024;
    private static final int FILE_LIMIT = 20 * 1024 * 1024;
    private static final int TIMEOUT_SECONDS = 25;
    private static final String INVALID_RESPONSE = "企微返回的数据异常，请稍后重试";
    private static final String RATE_LIMIT = "企微接口调用频繁，请稍后重试";

    private final ObjectMapper mapper;
    private final HttpClient http;
    private byte[] credentialHash;
    private String cachedToken;
    private Instant validUntil;

    @Autowired
    public WecomApprovalClient(ObjectMapper mapper) {
        this(mapper, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    WecomApprovalClient(ObjectMapper mapper, HttpClient http) {
        this.mapper = mapper;
        this.http = http;
    }

    public record ListPage(List<String> codes, String nextCursor) {}
    public record Download(String filename, String contentType, byte[] bytes) {}

    public ListPage list(String corpId, String secret, String templateId, long startTime, long endTime, String cursor) {
        return list(corpId, secret, templateId, startTime, endTime, cursor, 10);
    }

    /** pageSize 上限是企微接口的上限；页面列表不再直接调企微，一次 100 张只供后台同步使用。 */
    public ListPage list(String corpId, String secret, String templateId, long startTime, long endTime,
                         String cursor, int pageSize) {
        if (templateId == null || templateId.isBlank() || startTime < 0 || endTime <= startTime
                || endTime - startTime > Duration.ofDays(31).toSeconds() || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("企微审批查询范围无效");
        }
        Map<String, Object> body = Map.of(
                "starttime", Long.toString(startTime), "endtime", Long.toString(endTime),
                "new_cursor", cursor == null ? "" : cursor, "size", pageSize,
                "filters", List.of(Map.of("key", "template_id", "value", templateId)));
        JsonNode result = authorized(corpId, secret, token -> post("oa/getapprovalinfo", token, body));
        JsonNode numbers = result.path("sp_no_list");
        if (!numbers.isArray() || numbers.size() > pageSize) {
            throw new IllegalArgumentException(INVALID_RESPONSE);
        }
        List<String> codes = new ArrayList<>();
        for (JsonNode number : numbers) {
            if (!number.isTextual() || number.asText().isBlank()) {
                throw new IllegalArgumentException(INVALID_RESPONSE);
            }
            codes.add(number.asText());
        }
        String next = result.path("new_next_cursor").asText("");
        return new ListPage(List.copyOf(codes), next.isBlank() || next.equals(cursor) ? null : next);
    }

    public JsonNode detail(String corpId, String secret, String approvalCode) {
        if (approvalCode == null || approvalCode.isBlank()) {
            throw new IllegalArgumentException("审批编号不能为空");
        }
        JsonNode result = authorized(corpId, secret, token ->
                post("oa/getapprovaldetail", token, Map.of("sp_no", approvalCode)));
        JsonNode info = result.path("info");
        if (!approvalCode.equals(info.path("sp_no").asText())) {
            throw new IllegalArgumentException("企微审批单不存在或无权访问");
        }
        return info;
    }

    public Download download(String corpId, String secret, String mediaId, int maxBytes) {
        if (mediaId == null || mediaId.isBlank() || maxBytes <= 0) {
            throw new IllegalArgumentException("企微附件编号为空或已超过附件大小限制");
        }
        return authorized(corpId, secret, token -> {
            HttpRequest request = request("media/get?access_token=" + token + "&media_id=" + encode(mediaId))
                    .GET().build();
            HttpResponse<byte[]> response = send(request, Math.min(maxBytes, FILE_LIMIT));
            String type = response.headers().firstValue("Content-Type").orElse("application/octet-stream")
                    .split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            byte[] bytes = response.body();
            String name = filename(response);
            // 部分素材错误以 HTTP 200 和非 JSON 的 Content-Type 返回，不能作为原件入库。
            if (type.contains("json") || startsWithObject(bytes)) {
                JsonNode document = readJson(bytes);
                if (document.has("errcode")) {
                    checkResult(document);
                    throw new IllegalArgumentException("企微未返回附件原件");
                }
                if (name == null) {
                    throw new IllegalArgumentException("企微附件响应异常");
                }
            }
            if (type.equals("text/html") && name == null) {
                throw new IllegalArgumentException("企微附件响应异常");
            }
            return new Download(name, type, bytes);
        });
    }

    private <T> T authorized(String corpId, String secret, Function<String, T> operation) {
        String token = accessToken(corpId, secret, null);
        try {
            return operation.apply(encode(token));
        } catch (ExpiredToken ignored) {
            return operation.apply(encode(accessToken(corpId, secret, token)));
        }
    }

    /** 凭据变化自动失效。并发收到旧令牌错误时复用其他线程已刷新的令牌。 */
    private synchronized String accessToken(String corpId, String secret, String rejectedToken) {
        if (corpId == null || corpId.isBlank() || secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("企微审批应用凭据未配置");
        }
        byte[] key;
        try {
            key = MessageDigest.getInstance("SHA-256").digest((corpId + "\0" + secret).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法校验企微应用凭据");
        }
        Instant now = Instant.now();
        if (cachedToken != null && MessageDigest.isEqual(key, credentialHash)
                && !cachedToken.equals(rejectedToken) && now.isBefore(validUntil)) {
            return cachedToken;
        }
        HttpRequest request = request("gettoken?corpid=" + encode(corpId) + "&corpsecret=" + encode(secret)).GET().build();
        JsonNode result = readJson(send(request, 64 * 1024).body());
        checkResult(result);
        String token = result.path("access_token").asText("");
        int lifetime = result.path("expires_in").asInt();
        if (token.isBlank() || lifetime <= 0) {
            throw new IllegalArgumentException("企微未返回有效的访问令牌");
        }
        credentialHash = key;
        cachedToken = token;
        validUntil = now.plusSeconds(lifetime - Math.min(60, lifetime / 2));
        return token;
    }

    private JsonNode post(String path, String token, Map<String, Object> body) {
        HttpRequest request = request(path + "?access_token=" + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
        JsonNode result = readJson(send(request, JSON_LIMIT).body());
        checkResult(result);
        return result;
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(BASE + path)).timeout(Duration.ofSeconds(TIMEOUT_SECONDS));
    }

    private HttpResponse<byte[]> send(HttpRequest request, int limit) {
        // 读取时限制字节数，包含无 Content-Length 的分块响应。总时限覆盖响应正文。
        var future = http.sendAsync(request, HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), limit));
        try {
            HttpResponse<byte[]> response = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (response.statusCode() == 429) {
                throw new IllegalArgumentException(RATE_LIMIT);
            }
            if (response.body() != null && response.body().length > limit) {
                throw new TooLarge();
            }
            if (response.statusCode() != 200 || response.body() == null || response.body().length == 0) {
                throw new IllegalArgumentException("企微请求失败，响应为空或不可用");
            }
            return response;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("企微请求已中断");
        } catch (ExecutionException | TimeoutException ex) {
            if (ex instanceof ExecutionException failure && exceedsCapacity(failure)) {
                throw new TooLarge();
            }
            // 原始异常可能包含带密钥的请求 URL，不透传到全局异常日志。
            throw new IllegalArgumentException("企微请求失败，请检查网络或超时");
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    /**
     * 限长订阅器超限时会带着固定措辞的 IOException 结束。对不上（比如 JDK 改了措辞）就按普通失败处理，
     * 调用方只是多重试几次，不会误判。
     */
    private static boolean exceedsCapacity(ExecutionException ex) {
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof java.io.IOException io && io.getMessage() != null
                    && io.getMessage().startsWith("body exceeds capacity")) {
                return true;
            }
        }
        return false;
    }

    private JsonNode readJson(byte[] body) {
        try {
            return mapper.readTree(body);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(INVALID_RESPONSE);
        }
    }

    private static void checkResult(JsonNode result) {
        switch (result.path("errcode").asInt(Integer.MIN_VALUE)) {
            case 0 -> { }
            case 40014, 42001 -> throw new ExpiredToken();
            case 45009, 45011 -> throw new IllegalArgumentException(RATE_LIMIT);
            case 40001, 40013 -> throw new IllegalArgumentException("企微应用凭据无效，请联系管理员");
            case 60020 -> throw new IllegalArgumentException("请联系管理员核对企微应用可信 IP");
            case 48002, 301055 -> throw new IllegalArgumentException("企微应用缺少审批读取权限，请联系管理员");
            case 40007, 41005 -> throw new IllegalArgumentException("企微附件不存在或已失效");
            default -> throw new IllegalArgumentException("企微审批数据不可用或无权访问，请核对单据和应用权限");
        }
    }

    /**
     * 响应正文超过读取上限。附件放不下不是临时故障，调用方据此直接记为不再重试；
     * 其余失败（网络、限流、素材失效等）仍是普通的 IllegalArgumentException。
     */
    static final class TooLarge extends IllegalArgumentException {
        TooLarge() {
            super("企微返回的数据超过大小上限");
        }
    }

    private static final class ExpiredToken extends IllegalArgumentException {
        private ExpiredToken() {
            super("企微访问令牌已失效，请稍后重试");
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean startsWithObject(byte[] bytes) {
        int i = bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf ? 3 : 0;
        while (i < bytes.length && Character.isWhitespace(bytes[i])) {
            i++;
        }
        return i < bytes.length && bytes[i] == '{';
    }

    private static String filename(HttpResponse<byte[]> response) {
        try {
            String name = response.headers().firstValue("Content-Disposition")
                    .map(ContentDisposition::parse).map(ContentDisposition::getFilename).orElse(null);
            if (name == null) {
                return null;
            }
            name = name.replace('\\', '/');
            name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}:]", "_").trim();
            return name.isBlank() || name.equals(".") || name.equals("..") ? null : name;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
