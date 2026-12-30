package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.dao.ai.AiProviderConfigMapper;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * REQ-d3447596：验证密钥的请求发往哪里。目标与数字员工轮次实际走的通道一致：API 通道取接入配置的地址与协议，
 * ZCode 通道取服务器 ZCode 个人配置里该模型的供应商地址。上游是本地模拟服务，只记下路径、鉴权头与请求体。
 * 密钥全部是合成的。
 */
class AiKeyVerifierTest {
    private static final String DRAFT = "sk-draft-synthetic-Key1";

    private final AiProviderConfigMapper providers = mock(AiProviderConfigMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer upstream;
    private String seenPath;
    private String seenAuthorization;
    private String seenApiKeyHeader;
    private String seenBody;
    private String answer;
    private String answerBody = "{}";

    @BeforeEach
    void setUp() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            seenPath = exchange.getRequestURI().getPath();
            seenAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
            seenApiKeyHeader = exchange.getRequestHeaders().getFirst("x-api-key");
            seenBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = answerBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(Integer.parseInt(answer), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        answer = "200";
    }

    @AfterEach
    void tearDown() {
        upstream.stop(0);
    }

    @Test
    void apiProvidersAreAskedOnTheProtocolRouteWithATokenBudgetOfOne() throws Exception {
        var verifier = new AiKeyVerifier(providers, json);
        var chat = provider(1L, "API", null, "OPENAI_COMPATIBLE");
        var responses = provider(2L, "API", null, "OPENAI_RESPONSES");
        when(providers.findById(1L)).thenReturn(chat);
        when(providers.findById(2L)).thenReturn(responses);

        var first = verifier.verify(1L, DRAFT);
        assertTrue(first.ok());
        assertEquals(200, first.statusCode());
        assertEquals("/v1/chat/completions", seenPath, "接入地址带着版本段时原样沿用");
        assertEquals("Bearer " + DRAFT, seenAuthorization);
        assertEquals(1, json.readTree(seenBody).path("max_tokens").asInt());

        verifier.verify(2L, DRAFT);
        assertEquals("/v1/responses", seenPath);
        assertEquals(1, json.readTree(seenBody).path("max_output_tokens").asInt());
        assertEquals("test-model", json.readTree(seenBody).path("model").asText());

        // 不指定接入时取第一个能直达 AIServer 的启用接入（按编号），跳过没有地址的
        when(providers.findAll()).thenReturn(List.of(provider(5L, "CLI", "CODEX", null), chat, provider(9L, "API", null, "OPENAI_RESPONSES")));
        var picked = verifier.verify(null, DRAFT);
        assertEquals(1L, picked.providerConfigId());
        assertEquals("/v1/chat/completions", seenPath);

        // 上游拒绝密钥：只回状态码
        answer = "401";
        assertFalse(verifier.verify(1L, DRAFT).ok());
        assertEquals(401, verifier.verify(1L, DRAFT).statusCode());
    }

    /** AIServer 会用 2xx 状态包着错误：只看状态码会把被拒的密钥判成可用。返回内容里的错误码与说明要带出来（压成一行、去掉密钥、截断）。 */
    @Test
    void anErrorWrappedInASuccessStatusIsStillAFailure() {
        when(providers.findById(1L)).thenReturn(provider(1L, "API", null, "OPENAI_COMPATIBLE"));
        var verifier = new AiKeyVerifier(providers, json);

        answerBody = "{\"error\":{\"code\":\"1210\",\"message\":\"参数 thinking 非法，\\n请检查文档 " + DRAFT + "\"}}";
        var rejected = verifier.verify(1L, DRAFT);
        assertFalse(rejected.ok(), "HTTP 200 但内容是错误");
        assertEquals(200, rejected.statusCode());
        assertEquals("错误码 1210：参数 thinking 非法， 请检查文档 [REDACTED]", rejected.upstreamError());

        answerBody = "{\"code\":1210,\"msg\":\"参数非法\"}";
        assertEquals("错误码 1210：参数非法", verifier.verify(1L, DRAFT).upstreamError(), "智谱风格：错误码与说明在顶层");

        answerBody = "{\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid x-api-key\"}}";
        assertEquals("invalid x-api-key", verifier.verify(1L, DRAFT).upstreamError(), "没有错误码时只留说明");

        answerBody = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"id\":\"resp-1\"}";
        assertTrue(verifier.verify(1L, DRAFT).ok(), "正常的补全响应不受影响");

        answerBody = "{\"code\":0,\"msg\":\"success\",\"data\":{\"id\":\"resp-2\"}}";
        assertTrue(verifier.verify(1L, DRAFT).ok(), "把结果包在 code/msg/data 里且 code 表示成功的网关不受影响");

        answerBody = "<html>login</html>";
        assertTrue(verifier.verify(1L, DRAFT).ok(), "不是 JSON 时沿用只看状态码的结论");
    }

    /** 真实部署里的 ZCode 通道：接入配置没有 API 地址，地址在本机 ZCode 个人配置里；用的是草稿密钥，不是配置里的密钥。 */
    @Test
    void zcodeProvidersAreAskedAtTheAddressFromTheServersPersonalConfig(@TempDir Path dir) throws Exception {
        Path personal = dir.resolve("provider_config.json");
        Files.writeString(personal, """
                {"config":{"providerConfigRules":{"providerRules":[
                  {"providerId":"acme","config":{"access":{"type":"api-key","apiKey":"host-key-must-not-be-used"},
                   "api":{"type":"openai-responses","baseUrl":"http://127.0.0.1:%d/"}}}]}}}
                """.formatted(upstream.getAddress().getPort()));
        var zcode = provider(3L, "CLI", "ZCODE", "OPENAI_COMPATIBLE");
        zcode.setApiBaseUrl(null);
        zcode.setCliPersonalConfigPath(personal.toString());
        zcode.setDefaultModel("acme/glm-x");
        zcode.setDefaultReasoningLevel("high");
        when(providers.findAll()).thenReturn(List.of(zcode));

        var result = new AiKeyVerifier(providers, json).verify(null, DRAFT);
        assertTrue(result.ok());
        assertEquals("glm-x", result.model(), "模型取本机登记的模型名");
        assertEquals("/responses", seenPath);
        assertEquals("Bearer " + DRAFT, seenAuthorization);
        assertEquals(1, json.readTree(seenBody).path("max_output_tokens").asInt());
        assertFalse(seenBody.contains("host-key-must-not-be-used"));
    }

    @Test
    void providersWithoutAReachableAddressCannotVerify() {
        var verifier = new AiKeyVerifier(providers, json);
        var disabled = provider(1L, "API", null, "OPENAI_COMPATIBLE");
        disabled.setEnabled(false);
        when(providers.findById(1L)).thenReturn(disabled);
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(1L, DRAFT), "指定的接入已停用");

        var noAddress = provider(2L, "CLI", "CODEX", null);
        noAddress.setApiBaseUrl(null);
        when(providers.findById(2L)).thenReturn(noAddress);
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(2L, DRAFT), "Codex 通道没有地址");

        var insecure = provider(3L, "API", null, "OPENAI_COMPATIBLE");
        insecure.setApiBaseUrl("http://10.0.0.1:8000");
        when(providers.findAll()).thenReturn(List.of(insecure, noAddress));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(null, DRAFT), "明文 http 的非回环地址不作为验证目标");
        assertNull(seenPath, "没有发出请求");
    }

    private AiProviderConfigEntity provider(Long id, String channelType, String cliType, String protocol) {
        var provider = new AiProviderConfigEntity();
        provider.setId(id);
        provider.setProviderCode("provider-" + id);
        provider.setProviderName("接入" + id);
        provider.setChannelType(channelType);
        provider.setCliType(cliType);
        provider.setCliCommand(cliType == null ? null : cliType.toLowerCase() + ".cjs");
        provider.setApiProtocol(protocol);
        provider.setApiBaseUrl("http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1/");
        provider.setDefaultModel("test-model");
        provider.setEnabled(true);
        return provider;
    }
}
