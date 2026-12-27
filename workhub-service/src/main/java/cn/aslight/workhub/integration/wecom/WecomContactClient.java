package cn.aslight.workhub.integration.wecom;

import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 企业微信通讯录只读客户端：手机号或邮箱换取成员 userid、拉取通讯录镜像、Web 登录的 code 换 userid。
 * 访问地址固定，凭据由调用方从系统配置取得。未匹配到成员返回 null；其余失败转成可直接展示的文案，
 * 密钥、令牌和请求地址不进入异常与日志。
 */
@Component
public class WecomContactClient {
    private static final String BASE = "https://qyapi.weixin.qq.com/cgi-bin/";
    private static final int JSON_LIMIT = 64 * 1024;
    /** 通讯录整体返回的体积远大于单次查询，按企业规模放宽。 */
    private static final int DIRECTORY_JSON_LIMIT = 4 * 1024 * 1024;
    private static final int TIMEOUT_SECONDS = 10;
    private static final String REQUEST_FAILED = "企微请求失败，请稍后重试";
    private static final String INVALID_RESPONSE = "企微返回的数据异常，请稍后重试";
    /** 全局错误码 46004：手机号或邮箱不在企业通讯录中，按未匹配处理而不是故障。 */
    private static final int MEMBER_NOT_FOUND = 46004;
    /** 企微成员状态：1 已激活，2 已禁用，4 未激活，5 退出企业。 */
    private static final Set<Integer> EMPLOYED_STATUSES = Set.of(1, 4);

    private final ObjectMapper mapper;
    private final HttpClient http;
    private byte[] credentialHash;
    private String cachedToken;
    private Instant validUntil;

    @Autowired
    public WecomContactClient(ObjectMapper mapper) {
        this(mapper, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    WecomContactClient(ObjectMapper mapper, HttpClient http) {
        this.mapper = mapper;
        this.http = http;
    }

    /** 手机号须是通讯录中的号码。未匹配到成员返回 null。 */
    public String useridByMobile(String corpId, String secret, String mobile) {
        return userid(corpId, secret, "user/getuserid", Map.of("mobile", mobile));
    }

    /** emailType：1 企业邮箱，2 个人邮箱。未匹配到成员返回 null。 */
    public String useridByEmail(String corpId, String secret, String email, int emailType) {
        return userid(corpId, secret, "user/get_userid_by_email", Map.of("email", email, "email_type", emailType));
    }

    /** 需要用部门名称展示关联账号的组织。simplelist 只返回 ID 和层级，不能作为有名称的通讯录使用。 */
    public List<Department> departments(String corpId, String secret) {
        JsonNode result = getChecked(corpId, secret, "department/list?access_token={token}&id=1");
        JsonNode items = result.path("department");
        if (!items.isArray() || items.isEmpty()) {
            throw new IllegalArgumentException(INVALID_RESPONSE);
        }
        List<Department> departments = new ArrayList<>();
        for (JsonNode item : items) {
            long id = item.path("id").asLong();
            String name = item.path("name").asString("");
            if (id <= 0 || name.isBlank()) {
                throw new IllegalArgumentException(INVALID_RESPONSE);
            }
            departments.add(new Department(id, name,
                    positiveOrNull(item.path("parentid").asLong()), item.path("order").asInt()));
        }
        return departments;
    }

    /**
     * 应用可见范围内的全部成员。企微可能返回已禁用或已退出的成员，这里原样带回状态，是否在职由调用方按
     * {@link Member#employed()} 判断。
     */
    public List<Member> members(String corpId, String secret) {
        JsonNode result = getChecked(corpId, secret, "user/list?access_token={token}&department_id=1&fetch_child=1");
        JsonNode items = result.path("userlist");
        if (!items.isArray()) {
            throw new IllegalArgumentException(INVALID_RESPONSE);
        }
        List<Member> members = new ArrayList<>();
        for (JsonNode item : items) {
            String userid = item.path("userid").asString("");
            if (userid.isBlank()) {
                continue;
            }
            List<Long> departmentIds = new ArrayList<>();
            item.path("department").forEach(department -> departmentIds.add(department.asLong()));
            Integer status = item.has("status") ? item.path("status").asInt() : null;
            members.add(new Member(userid, item.path("name").asString(""), blankToNull(item.path("position").asString("")),
                    status, positiveOrNull(item.path("main_department").asLong()), List.copyOf(departmentIds)));
        }
        return members;
    }

    /**
     * 企微 Web 登录回调带的 code 换成员 userid。code 一次性且 5 分钟有效；扫码的人不在应用可见范围时企微只返回 openid，
     * 此时返回 null。
     */
    public String useridByLoginCode(String corpId, String secret, String code) {
        JsonNode result = getChecked(corpId, secret, "auth/getuserinfo?access_token={token}&code=" + encode(code));
        String userid = result.path("userid").asString("");
        return userid.isBlank() ? null : userid;
    }

    /** 带令牌的 GET，回调里检查错误码，令牌失效时由 authorized 刷新后重试一次。 */
    private JsonNode getChecked(String corpId, String secret, String pathAndQuery) {
        return authorized(corpId, secret, token -> {
            JsonNode response = get(pathAndQuery.replace("{token}", token));
            checkResult(response);
            return response;
        });
    }

    private JsonNode get(String pathAndQuery) {
        HttpRequest request = request(pathAndQuery).GET().build();
        return readJson(send(request, DIRECTORY_JSON_LIMIT).body());
    }

    public record Department(Long id, String name, Long parentId, int sortOrder) {
    }

    public record Member(String userid, String name, String position, Integer status, Long mainDepartmentId,
                         List<Long> departmentIds) {
        /** 已激活和未激活都算在职；已禁用、退出企业或企微没有给状态时不按在职处理。 */
        public boolean employed() {
            return status != null && EMPLOYED_STATUSES.contains(status);
        }
    }

    private String userid(String corpId, String secret, String path, Map<String, Object> body) {
        // 错误码检查放在 authorized 的回调里，令牌失效时才能刷新后重试。
        JsonNode result = authorized(corpId, secret, token -> {
            JsonNode response = post(path, token, body);
            if (response.has("errcode") && response.path("errcode").asInt() == MEMBER_NOT_FOUND) {
                return null;
            }
            checkResult(response);
            return response;
        });
        if (result == null) {
            return null;
        }
        String userid = result.path("userid").asString("");
        return userid.isBlank() ? null : userid;
    }

    private <T> T authorized(String corpId, String secret, Function<String, T> operation) {
        String token = accessToken(corpId, secret, null);
        try {
            return operation.apply(encode(token));
        } catch (ExpiredToken ignored) {
            return operation.apply(encode(accessToken(corpId, secret, token)));
        }
    }

    /** 缓存只保留凭据指纹，应用或密钥变化时不能继续复用之前的资料。 */
    public static byte[] credentialFingerprint(String corpId, String secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest((corpId + "\0" + secret).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法校验企微通讯录凭据", ex);
        }
    }

    /** 令牌按凭据缓存，凭据变化即失效；并发收到旧令牌错误时复用其他线程已刷新的令牌。 */
    private synchronized String accessToken(String corpId, String secret, String rejectedToken) {
        if (corpId == null || corpId.isBlank() || secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("企微通讯录凭据未配置");
        }
        byte[] key = credentialFingerprint(corpId, secret);
        Instant now = Instant.now();
        if (cachedToken != null && MessageDigest.isEqual(key, credentialHash)
                && !cachedToken.equals(rejectedToken) && now.isBefore(validUntil)) {
            return cachedToken;
        }
        HttpRequest request = request("gettoken?corpid=" + encode(corpId) + "&corpsecret=" + encode(secret)).GET().build();
        JsonNode result = readJson(send(request, JSON_LIMIT).body());
        checkResult(result);
        String token = result.path("access_token").asString("");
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
        return readJson(send(request, JSON_LIMIT).body());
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
                throw new IllegalArgumentException("企微接口调用频繁，请稍后重试");
            }
            if (response.statusCode() != 200 || response.body() == null || response.body().length == 0) {
                throw new IllegalArgumentException(REQUEST_FAILED);
            }
            return response;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("企微请求已中断");
        } catch (ExecutionException | TimeoutException ex) {
            // 原始异常可能带出含密钥的请求地址，不透传到全局异常日志。
            throw new IllegalArgumentException(REQUEST_FAILED);
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private JsonNode readJson(byte[] body) {
        try {
            return mapper.readTree(body);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(INVALID_RESPONSE);
        }
    }

    /** 令牌失效抛内部异常以便刷新后重试一次；其余错误码转成给管理员看的文案，未知的带上错误码。 */
    private static void checkResult(JsonNode result) {
        if (!result.has("errcode")) {
            throw new IllegalArgumentException(INVALID_RESPONSE);
        }
        switch (result.path("errcode").asInt()) {
            case 0 -> { }
            case 40014, 42001 -> throw new ExpiredToken();
            case 45009, 45011 -> throw new IllegalArgumentException("企微接口调用频繁，请稍后重试");
            case 40029 -> throw new IllegalArgumentException("企业微信登录凭证无效或已使用，请重新发起企业微信登录");
            case 40001, 40013 -> throw new IllegalArgumentException("企微通讯录应用凭据无效，请联系管理员核对系统配置 wecom.contact 或 wecom.approval");
            case 60020 -> throw new IllegalArgumentException("服务器 IP 不在企微应用的可信 IP 内，请联系管理员");
            case 60011, 48002 -> throw new IllegalArgumentException("企微应用缺少通讯录查看权限，请联系管理员在企微后台开通");
            default -> throw new IllegalArgumentException("企微返回错误码 " + result.path("errcode").asInt() + "，请稍后重试或联系管理员");
        }
    }

    private static Long positiveOrNull(long value) {
        return value > 0 ? value : null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static final class ExpiredToken extends IllegalArgumentException {
        private ExpiredToken() {
            super("企微访问令牌已失效");
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
