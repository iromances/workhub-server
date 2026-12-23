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
import java.util.regex.Pattern;

/** 原生审批只读接口。仅接受编号，访问地址和凭据均由服务端控制。 */
@Component
public class WecomApprovalClient {
    private static final String BASE = "https://qyapi.weixin.qq.com/cgi-bin/";
    private static final int JSON_LIMIT = 4 * 1024 * 1024;
    private static final int FILE_LIMIT = 20 * 1024 * 1024;
    private static final int TIMEOUT_SECONDS = 25;
    private static final String INVALID_RESPONSE = "企微返回的数据异常，请稍后重试";
    private static final String RATE_LIMIT = "企微接口调用频繁，请稍后重试";
    private static final Pattern NAME_RANGE = Pattern.compile("bytes 0-0/[1-9][0-9]{0,18}", Pattern.CASE_INSENSITIVE);

    private enum Operation {
        TOKEN("获取企微令牌"), LIST("查询企微审批列表"), DETAIL("读取企微审批详情"),
        MEDIA("下载企微附件");

        final String label;
        Operation(String label) { this.label = label; }
    }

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
        JsonNode result = authorized(corpId, secret, token -> post(Operation.LIST, token, body));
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
                post(Operation.DETAIL, token, Map.of("sp_no", approvalCode)));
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
            HttpRequest request = mediaRequest(token, mediaId).build();
            // 剩余配额很小时也要能读到完整错误码。正常文件仍按原配额校验。
            int limit = Math.min(maxBytes, FILE_LIMIT);
            HttpResponse<byte[]> response = send(request, Math.max(limit, 64 * 1024));
            String type = contentType(response);
            byte[] bytes = response.body();
            String name = filename(response);
            // 部分素材错误以 HTTP 200 和非 JSON 的 Content-Type 返回，不能作为原件入库。
            if (type.contains("json") || startsWithObject(bytes)) {
                JsonNode document = readJson(bytes);
                // 带文件名的 JSON 原件也可能包含示例错误码。不能仅凭文件内容把原件跳过。
                JsonNode code = document.path("errcode");
                boolean namedExample = name != null && code.isIntegralNumber() && code.canConvertToInt()
                        && code.intValue() == 830002;
                if (document.has("errcode") && !namedExample) {
                    checkResult(document, Operation.MEDIA);
                    throw new IllegalArgumentException("企微未返回附件原件");
                }
                if (name == null) {
                    throw new IllegalArgumentException("企微附件响应异常");
                }
            }
            if (type.equals("text/html") && name == null) {
                throw new IllegalArgumentException("企微附件响应异常");
            }
            if (bytes.length > limit) {
                throw new TooLarge();
            }
            return new Download(name, type, bytes);
        });
    }

    /** 仅在原单没有给文件名且企微已明确报 830002 时补查。HEAD 不读取原件，失败保留附件序号。 */
    String mediaFilename(String corpId, String secret, String mediaId) {
        if (mediaId == null || mediaId.isBlank()) {
            return null;
        }
        try {
            return authorized(corpId, secret, token -> {
                HttpRequest request = mediaRequest(token, mediaId)
                        .method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .header("Range", "bytes=0-0").timeout(Duration.ofSeconds(5)).build();
                HttpResponse<byte[]> response = send(request, 1);
                return WecomApprovalContent.safeMediaName(filename(response), mediaId, null);
            });
        } catch (IllegalArgumentException unavailable) {
            return null;
        }
    }

    private static HttpRequest.Builder mediaRequest(String token, String mediaId) {
        return request("media/get?access_token=" + token + "&media_id=" + encode(mediaId)).GET();
    }

    private static String contentType(HttpResponse<?> response) {
        return response.headers().firstValue("Content-Type").orElse("application/octet-stream")
                .split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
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
        checkResult(result, Operation.TOKEN);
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

    private JsonNode post(Operation operation, String token, Map<String, Object> body) {
        String path = operation == Operation.DETAIL ? "oa/getapprovaldetail" : "oa/getapprovalinfo";
        HttpRequest request = request(path + "?access_token=" + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
        JsonNode result = readJson(send(request, JSON_LIMIT).body());
        checkResult(result, operation);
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
            if ("HEAD".equals(request.method())) {
                String range = response.headers().firstValue("Content-Range").orElse("");
                if (response.statusCode() != 206 || !NAME_RANGE.matcher(range).matches()
                        || response.body() == null || response.body().length != 0) {
                    throw new IllegalArgumentException("企微附件文件名不可用");
                }
                return response;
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

    private static void checkResult(JsonNode result, Operation operation) {
        JsonNode raw = result.path("errcode");
        if (!raw.isIntegralNumber() || !raw.canConvertToInt()) {
            throw new IllegalArgumentException(operation.label + "失败，企微返回的错误码无效");
        }
        int code = raw.intValue();
        if (code == 0) {
            return;
        }
        if (code == 830002 && operation == Operation.MEDIA) {
            throw new MediaTooLarge();
        }
        String prefix = operation.label + "失败（企微错误码 " + code + "）";
        String reason = switch (code) {
            case 40014, 42001 -> throw new ExpiredToken(prefix);
            case 45009, 45011 -> RATE_LIMIT;
            case 40001, 40013 -> "企微应用凭据无效，请联系管理员";
            case 60020 -> "请联系管理员核对企微应用可信 IP";
            case 48002, 301055 -> "企微应用缺少审批读取权限，请联系管理员";
            case 40007, 41005 -> "企微附件不存在或已失效";
            default -> "请按错误码核查企微接口";
        };
        throw new IllegalArgumentException(prefix + "，" + reason);
    }

    /**
     * 工作台读取上限依旧阻断收录。只有素材接口明确返回 830002 才允许保留说明。
     */
    static class TooLarge extends IllegalArgumentException {
        TooLarge() {
            this("企微返回的数据超过大小上限");
        }
        private TooLarge(String message) {
            super(message);
        }
    }

    static final class MediaTooLarge extends TooLarge {
        MediaTooLarge() {
            super("企微附件过大，无法下载（企微错误码 830002）");
        }
    }

    private static final class ExpiredToken extends IllegalArgumentException {
        private ExpiredToken(String prefix) {
            super(prefix + "，企微访问令牌已失效，请稍后重试");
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
