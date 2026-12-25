package cn.aslight.workhub.service.test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * TestHub 的只读接口（REQ-e28a2785，Design 3.5 ⑤）：登录、读 AI 用例列表、登出。
 *
 * <p>凭据只在一次桥接请求的内存里用：不落库、不写日志、不进异常信息——所有失败都是固定文案。
 * 只跟 DRF 的两个接口打交道，{@code /api/auth/login/}（SimpleJWT）和 {@code /api/ai-all-in-one/generated-cases/}。
 * 读到的字段按名字宽松取：分页可能是 {@code results} 也可能是数组，字段可能是下划线也可能是驼峰。</p>
 */
@Component
public class TestHubClient {
    /** 一次最多读多少条、每页多少、最多翻几页：TestHub 现在是 91 条，留足余量又不至于拖死。 */
    static final int MAX_CASES = 1000;
    static final int PAGE_SIZE = 100;
    static final int MAX_PAGES = 20;
    private static final int JSON_LIMIT = 8 * 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String LOGIN_FAILED = "TestHub 登录失败，请检查地址、账号和密码";
    private static final String UNREACHABLE = "连不上 TestHub，请检查地址和网络";
    private static final String BAD_RESPONSE = "TestHub 返回的数据不是预期的格式";
    private static final String BAD_URL = "TestHub 地址要以 http:// 或 https:// 开头，只写协议、主机和端口，不带路径参数";
    private static final Pattern DIGITS = Pattern.compile("\\d{1,18}");

    /** 登录拿到的令牌。只在内存里传递，任何地方都不要把它写进日志或响应。 */
    public record Session(String accessToken, String refreshToken) {
    }

    /** TestHub 的一条分步。 */
    public record RawStep(Integer stepNumber, String action, String expected) {
    }

    /** TestHub 的一条 AI 用例，字段原样。 */
    public record RawCase(Long id, String title, String preconditions, List<RawStep> steps, String expectedResult,
                          String dataRequirements, String priority, String caseType) {
    }

    private final ObjectMapper mapper;
    private final HttpClient http;

    @Autowired
    public TestHubClient(ObjectMapper mapper) {
        this(mapper, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
    }

    TestHubClient(ObjectMapper mapper, HttpClient http) {
        this.mapper = mapper;
        this.http = http;
    }

    /** 地址规范化并校验：只认 http / https，必须带主机，不带用户信息、查询串和片段。返回时末尾补上斜杠。 */
    static URI base(String baseUrl) {
        String text = baseUrl == null ? "" : baseUrl.strip();
        URI uri;
        try {
            uri = URI.create(text.replaceAll("/+$", "") + "/");
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(BAD_URL);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) throw new IllegalArgumentException(BAD_URL);
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(BAD_URL);
        }
        return uri;
    }

    public Session login(URI base, String username, String password) {
        String body = mapper.writeValueAsString(Map.of("username", username, "password", password));
        HttpRequest request = HttpRequest.newBuilder(base.resolve("api/auth/login/"))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        JsonNode response = send(request, LOGIN_FAILED);
        String access = response.path("access").asText("");
        if (access.isBlank()) throw new IllegalArgumentException(LOGIN_FAILED);
        return new Session(access, response.path("refresh").asText(null));
    }

    /** AI 用例列表，按分页读到底（有上限）。{@code project} 是 TestHub 里的项目编号，空则不筛。 */
    public List<RawCase> generatedCases(URI base, String accessToken, String project) {
        List<RawCase> cases = new ArrayList<>();
        String next = null;
        for (int page = 1; page <= MAX_PAGES && cases.size() < MAX_CASES; page++) {
            URI target;
            if (next == null) {
                StringBuilder path = new StringBuilder("api/ai-all-in-one/generated-cases/?page_size=").append(PAGE_SIZE)
                        .append("&page=").append(page);
                if (project != null && !project.isBlank()) path.append("&project=").append(project);
                target = base.resolve(path.toString());
            } else {
                target = sameHost(base, next);
            }
            JsonNode body = send(authorized(target, accessToken).build(), BAD_RESPONSE);
            JsonNode results = body.isArray() ? body : body.path("results");
            if (!results.isArray()) throw new IllegalArgumentException(BAD_RESPONSE);
            for (JsonNode item : results) {
                RawCase raw = read(item);
                if (raw != null) cases.add(raw);
                if (cases.size() >= MAX_CASES) break;
            }
            next = body.isArray() ? null : body.path("next").asText(null);
            if (next == null || next.isBlank()) break;
        }
        return cases;
    }

    /** 登出。尽力而为：TestHub 没有这个接口、或者令牌已经过期，都不影响导入结果。 */
    public void logout(URI base, String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) return;
        HttpRequest request = HttpRequest.newBuilder(base.resolve("api/auth/logout/"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("refresh", refreshToken))))
                .build();
        try {
            // 登不出就算了：访问令牌 30 分钟后自己过期，平台没有保存它
            http.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (IOException ex) {
            // 同上
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ex) {
            // 同上
        }
    }

    private static HttpRequest.Builder authorized(URI target, String accessToken) {
        return HttpRequest.newBuilder(target).timeout(TIMEOUT).header("Accept", "application/json")
                .header("Authorization", "Bearer " + accessToken).GET();
    }

    /** 分页里的 next 必须还是同一台 TestHub：令牌不能跟着一个陌生的地址发出去。 */
    private static URI sameHost(URI base, String next) {
        URI target;
        try {
            target = URI.create(next);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(BAD_RESPONSE);
        }
        if (target.getHost() == null || !target.getHost().equalsIgnoreCase(base.getHost())
                || !Objects.equals(target.getScheme(), base.getScheme())) {
            throw new IllegalArgumentException(BAD_RESPONSE);
        }
        return target;
    }

    private JsonNode send(HttpRequest request, String failure) {
        HttpResponse<byte[]> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException ex) {
            throw new IllegalArgumentException(UNREACHABLE);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException(UNREACHABLE);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IllegalArgumentException(failure);
        byte[] body = response.body();
        if (body == null || body.length == 0 || body.length > JSON_LIMIT) throw new IllegalArgumentException(BAD_RESPONSE);
        try {
            JsonNode node = mapper.readTree(body);
            if (node == null) throw new IllegalArgumentException(BAD_RESPONSE);
            return node;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException(BAD_RESPONSE);
        }
    }

    private static RawCase read(JsonNode item) {
        if (item == null || !item.isObject()) return null;
        JsonNode idNode = item.path("id");
        String id = idNode.isTextual() || idNode.isIntegralNumber() ? idNode.asText() : null;
        if (id == null || !DIGITS.matcher(id).matches()) return null;
        List<RawStep> steps = new ArrayList<>();
        for (JsonNode step : item.path("steps")) {
            if (!step.isObject()) continue;
            steps.add(new RawStep(step.path("step_number").asInt(0), text(step, "action"), text(step, "expected")));
        }
        steps.sort((a, b) -> Integer.compare(a.stepNumber() == null ? 0 : a.stepNumber(), b.stepNumber() == null ? 0 : b.stepNumber()));
        return new RawCase(Long.parseLong(id), text(item, "title"), text(item, "preconditions"), steps,
                first(item, "expected_result", "expectedResult"), dataRequirements(item),
                first(item, "priority"), first(item, "case_type", "caseType", "test_type", "testType"));
    }

    /**
     * 测试数据要求。TestHub 存的是对象数组（每项 {@code name / type / description}，或 {@code name / source / type}），
     * 也可能是一段文字。数组拼成每行一条，不然导入时这一列会被悄悄读成空。
     */
    static String dataRequirements(JsonNode item) {
        JsonNode value = item.get("data_requirements");
        if (value == null || value.isNull()) value = item.get("dataRequirements");
        if (value == null || value.isNull()) return null;
        if (value.isTextual()) return value.asText();
        if (!value.isArray()) return value.toString();
        StringBuilder text = new StringBuilder();
        for (JsonNode entry : value) {
            if (entry.isTextual()) {
                if (!text.isEmpty()) text.append('\n');
                text.append("- ").append(entry.asText());
                continue;
            }
            if (!entry.isObject()) continue;
            String name = text(entry, "name");
            String type = first(entry, "type");
            String description = first(entry, "description", "desc", "value", "example", "source");
            StringBuilder line = new StringBuilder(name == null ? "" : name);
            if (type != null) line.append(name == null ? "" : "（").append(type).append(name == null ? "" : "）");
            if (description != null) line.append(line.isEmpty() ? "" : "：").append(description);
            if (!line.isEmpty()) {
                if (!text.isEmpty()) text.append('\n');
                text.append("- ").append(line);
            }
        }
        return text.isEmpty() ? null : text.toString();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static String first(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null) return value;
        }
        return null;
    }
}
