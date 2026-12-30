package cn.aslight.workhub.controller.ai;

import cn.aslight.workhub.model.ai.AiPersonalKeyDeleteResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyTestResponse;
import cn.aslight.workhub.service.ai.AiPersonalKeyService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** REQ-d3447596：个人 AI 密钥接口只操作本人数据；明文只交给服务，响应与校验失败的提示里都不出现。密钥是合成的。 */
class AiPersonalKeyControllerTest {
    private static final String PLAIN = "sk-controller-synthetic-AbCd";
    /** 没有转发头时取连接的对端地址；独立装配的请求默认是本机回环地址。 */
    private static final String LOCAL = "127.0.0.1";
    private final AiPersonalKeyService service = mock(AiPersonalKeyService.class);
    /** 与运行时一样：本接口的收紧与固定文案优先，其余异常（如服务给出的原因码）交给全局处理器。 */
    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new AiPersonalKeyController(service))
            .setControllerAdvice(new AiPersonalKeyAdvice(new tools.jackson.databind.ObjectMapper()),
                    new cn.aslight.workhub.common.exception.GlobalExceptionHandler())
            .build();

    @Test
    void savePassesTheKeyOnlyToTheServiceAndAnswersWithTheMask() throws Exception {
        AiPersonalKeyResponse saved = new AiPersonalKeyResponse(true, "**********AbCd",
                LocalDateTime.of(2026, 12, 26, 9, 0), null, 1, true, "**********P2w9",
                List.of(new AiPersonalKeyResponse.PrivateKeyEmployee("agent-1", "巡检助手", true, "OWNER")));
        when(service.save("shihao", PLAIN, "10.0.0.1")).thenReturn(saved);
        when(service.context("shihao")).thenReturn(saved);

        String body = mockMvc.perform(put("/api/ai/personal-key")
                        .principal(new UsernamePasswordAuthenticationToken("shihao", ""))
                        .header("X-Forwarded-For", "10.0.0.1, 10.0.0.2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\":\"" + PLAIN + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.mask").value("**********AbCd"))
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.publicKeyConfigured").value(true))
                .andExpect(jsonPath("$.data.publicKeyMask").value("**********P2w9"))
                .andExpect(jsonPath("$.data.privateEmployees[0].id").value("agent-1"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains(PLAIN), "响应不回显明文");

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/ai/personal-key")
                        .principal(new UsernamePasswordAuthenticationToken("shihao", "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.privateEmployees[0].name").value("巡检助手"));
        verify(service).context("shihao");
    }

    @Test
    void testAndDeleteActOnTheCurrentUserOnly() throws Exception {
        when(service.test("shihao", PLAIN, 9L, LOCAL)).thenReturn(
                new AiPersonalKeyTestResponse(false, 401, "接入9", "glm-x", 88L, "密钥无效或无权使用模型 glm-x"));
        mockMvc.perform(post("/api/ai/personal-key/test")
                        .principal(new UsernamePasswordAuthenticationToken("shihao", ""))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\":\"" + PLAIN + "\",\"providerConfigId\":9}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ok").value(false))
                .andExpect(jsonPath("$.data.statusCode").value(401))
                .andExpect(jsonPath("$.data.model").value("glm-x"));

        when(service.delete("shihao", LOCAL)).thenReturn(new AiPersonalKeyDeleteResponse(2));
        mockMvc.perform(delete("/api/ai/personal-key")
                        .principal(new UsernamePasswordAuthenticationToken("shihao", "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.affectedCount").value(2));
    }

    @Test
    void invalidBodiesGetOneFixedMessageWithoutEchoingWhatWasSent() throws Exception {
        for (String content : new String[]{"{\"apiKey\":\"\"}", "{\"apiKey\":\"" + PLAIN + "\",\"unexpected\":1}",
                "{\"apiKey\":\"" + PLAIN + "\",\"apiKey\":\"" + PLAIN + "\"}", "{\"apiKey\":\"" + PLAIN + "\" trailing"}) {
            String body = mockMvc.perform(put("/api/ai/personal-key")
                            .principal(new UsernamePasswordAuthenticationToken("shihao", ""))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(content))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("AIServer Key 格式不正确，须为 1 到 512 个字符且不含空白"))
                    .andReturn().getResponse().getContentAsString();
            assertFalse(body.contains(PLAIN), "校验失败的提示里不回显密钥");
        }
        String tooLong = mockMvc.perform(post("/api/ai/personal-key/test")
                        .principal(new UsernamePasswordAuthenticationToken("shihao", ""))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\":\"" + "x".repeat(513) + "\"}"))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertFalse(tooLong.contains("x".repeat(513)));
        verifyNoInteractions(service);
    }

    /** 验证已保存的公共密钥：不带请求体，由服务直接用库里那把；接口限定给能改系统配置的管理员。 */
    @Test
    void testPublicKeyVerifiesTheStoredKeyForConfigAdministratorsOnly() throws Exception {
        when(service.testPublicKey("shihao", LOCAL)).thenReturn(
                new AiPersonalKeyTestResponse(true, 200, "接入9", "glm-x", 40L, "密钥可用"));
        mockMvc.perform(post("/api/ai/personal-key/public-key/test")
                        .principal(new UsernamePasswordAuthenticationToken("shihao", "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ok").value(true))
                .andExpect(jsonPath("$.data.statusCode").value(200));
        verify(service).testPublicKey("shihao", LOCAL);

        var guard = AiPersonalKeyController.class.getMethod("testPublicKey",
                org.springframework.security.core.Authentication.class, jakarta.servlet.http.HttpServletRequest.class)
                .getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class);
        assertFalse(guard == null || !guard.value().equals(
                "hasAuthority('system:config:update') or hasAuthority('system:config:manage')"),
                "与在「我的」里填写公共密钥是同一批人");
    }

    /** 服务给出的固定原因码（没有可用于验证密钥的接入配置）原样回到提示里，响应仍然不含密钥。 */
    @Test
    void serviceRejectionsKeepTheirFixedReasonCode() throws Exception {
        when(service.test("shihao", PLAIN, null, LOCAL)).thenThrow(
                new IllegalArgumentException("AI_KEY_NOT_CONFIGURED 没有可用于验证密钥的接入配置"));
        String body = mockMvc.perform(post("/api/ai/personal-key/test")
                        .principal(new UsernamePasswordAuthenticationToken("shihao", ""))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\":\"" + PLAIN + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("AI_KEY_NOT_CONFIGURED 没有可用于验证密钥的接入配置"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains(PLAIN), "响应不回显明文");
    }
}
