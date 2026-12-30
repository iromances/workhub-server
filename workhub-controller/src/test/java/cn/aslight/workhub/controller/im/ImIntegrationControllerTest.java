package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.controller.agent.AgentController;
import cn.aslight.workhub.model.im.ImAccessUpdateRequest;
import cn.aslight.workhub.model.im.ImAgentBindingResult;
import cn.aslight.workhub.model.im.ImAgentCreateRequest;
import cn.aslight.workhub.model.im.ImAgentCreateResult;
import cn.aslight.workhub.model.im.ImAgentLinkResult;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImAgentRenameRequest;
import cn.aslight.workhub.model.im.ImAgentRenameResponse;
import cn.aslight.workhub.model.im.ImAgentStatusResponse;
import cn.aslight.workhub.model.im.ImEmployeesResponse;
import cn.aslight.workhub.model.im.ImGroupView;
import cn.aslight.workhub.model.im.ImIdentityBindRequest;
import cn.aslight.workhub.model.im.ImLinkRemovedResponse;
import cn.aslight.workhub.model.im.ImLinkRequest;
import cn.aslight.workhub.model.im.ImLinkUpdateRequest;
import cn.aslight.workhub.model.im.ImOwner;
import cn.aslight.workhub.model.im.ImRemovedResponse;
import cn.aslight.workhub.security.ImIntegrationTokenFilter;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentOptionsService;
import cn.aslight.workhub.service.agent.AgentOrganizationService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.im.ImAgentClientException;
import cn.aslight.workhub.service.im.ImAgentClientException.Category;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImBindingService.BindingException;
import cn.aslight.workhub.service.im.ImBindingService.BindingException.Code;
import cn.aslight.workhub.service.system.SysConfigService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REQ-f28567e3 T-03、T-05：面向接入平台的入口 /api/agent/integration/**。
 *
 * <p>过滤器放行与拒绝、每种失败按 Design 3.2 返回 HTTP 状态和 data.errorCode，用同包里的探针控制器核对（探针只在测试里，不进正式代码）；
 * 正式的 {@link ImIntegrationController} 的十一个接口核对路径、请求体绑定、转调服务和错误码换算，规则本身见 ImBindingServiceTest；
 * T-21 的「更新接入密钥」、T-23a 的「创建的两种模式与关联」也一样。
 * 这里是 standalone 装配：类上 @PreAuthorize 的运行时效果见 bootstrap 模块的 ImIntegrationSecurityChainTest。
 */
class ImIntegrationControllerTest {
    private static final String SECRET = "integration-inbound-secret";
    private static final String AUTHORIZED = "Bearer " + SECRET;
    private static final String AGENT = "agt_shihao_001";
    private static final String AGENT_TOKEN = "agt-secret-7f3a9c";
    /** 对方 Agent 给 WorkHub 的凭据（link.token），和分身接入密钥不是一把。 */
    private static final String PEER_TOKEN = "peer-secret-9c1d2e";
    private static final String LINK_BODY = """
            {"agentId":"peer-local-1","name":"本地助手","type":"LOCAL",
             "endpoint":"http://10.10.8.21:18080/agent/peer","token":"%s"}""".formatted(PEER_TOKEN);

    private final SysConfigService configs = mock(SysConfigService.class);
    private final ImBindingService bindings = mock(ImBindingService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(configs.requireSecretValue("agent.integration", "serviceToken")).thenReturn(SECRET);
        mvc = MockMvcBuilders.standaloneSetup(new ImIntegrationController(bindings), new ProbeController())
                .setControllerAdvice(new GlobalExceptionHandler(), new ImExceptionHandler())
                .addFilters(new ImIntegrationTokenFilter(configs, new ObjectMapper()))
                .build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shellIsAnRestControllerUnderTheIntegrationPrefixAndRequiresTheSystemIdentity() {
        assertNotNull(ImIntegrationController.class.getAnnotation(RestController.class));
        assertArrayEquals(new String[]{"/api/agent/integration"},
                AnnotatedElementUtils.findMergedAnnotation(ImIntegrationController.class, RequestMapping.class).path());
        // 第二道锁：只认过滤器给出的系统身份
        assertEquals("hasAuthority('" + ImIntegrationTokenFilter.SYSTEM_AUTHORITY + "')",
                ImIntegrationController.class.getAnnotation(PreAuthorize.class).value());
    }

    @Test
    void rejectsMissingWrongAndUnconfiguredSecretBeforeReachingTheController() throws Exception {
        // 没带、带错、带的是别的认证方式：都是 401，响应是 ApiResponse，data 里是机器可读的错误码
        for (MockHttpServletRequestBuilder rejected : new MockHttpServletRequestBuilder[]{
                get("/api/agent/integration/probe"),
                get("/api/agent/integration/probe").header(HttpHeaders.AUTHORIZATION, "Bearer wrong"),
                post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, "Basic aW06c2VjcmV0")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"agt-1\"}")}) {
            mvc.perform(rejected)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value(1))
                    .andExpect(jsonPath("$.message").value("接入服务密钥缺失或不正确"))
                    .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
        }

        // 系统里没有配置密钥：带着正确的密钥也拒绝，响应和上面一样
        when(configs.requireSecretValue("agent.integration", "serviceToken"))
                .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：agent.integration.serviceToken"));
        mvc.perform(get("/api/agent/integration/probe").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("接入服务密钥缺失或不正确"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
    }

    @Test
    void reachesTheControllerWithTheRightSecret() throws Exception {
        mvc.perform(get("/api/agent/integration/probe").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.principal").value(ImIntegrationTokenFilter.SYSTEM_PRINCIPAL))
                .andExpect(jsonPath("$.data.authorities[0]").value(ImIntegrationTokenFilter.SYSTEM_AUTHORITY));
    }

    @ParameterizedTest
    @CsvSource({"AGENT_OWNER_NOT_FOUND,404", "AGENT_OWNER_FORBIDDEN,403", "AGENT_ALREADY_BOUND,409",
            "AGENT_TOKEN_INVALID,422", "AGENT_VALIDATION_FAILED,400", "AGENT_UNREACHABLE,502"})
    void returnsEachErrorCodeWithItsHttpStatus(String code, int expectedStatus) throws Exception {
        mvc.perform(get("/api/agent/integration/probe/{code}", code).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("探针：" + code))
                .andExpect(jsonPath("$.data.errorCode").value(code));
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_INVALID,422,AGENT_TOKEN_INVALID", "UNREACHABLE,502,AGENT_UNREACHABLE", "TIMEOUT,502,AGENT_UNREACHABLE",
            "REMOTE_ERROR,502,AGENT_UNREACHABLE", "BAD_RESPONSE,502,AGENT_UNREACHABLE", "ALREADY_TAKEN,502,AGENT_UNREACHABLE"})
    void platformFailuresAreTokenInvalidWhenRejectedAndUnreachableOtherwise(String category, int expectedStatus, String code)
            throws Exception {
        mvc.perform(get("/api/agent/integration/probe/client/{category}", category).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("接入平台调用失败：" + category))
                .andExpect(jsonPath("$.data.errorCode").value(code));
    }

    @Test
    void validationFailuresAre400WithImValidationFailed() throws Exception {
        // 请求体字段不合法
        mvc.perform(post("/api/agent/integration/probe/body").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        // 请求体不是合法的 JSON
        mvc.perform(post("/api/agent/integration/probe/body").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求体格式不合法"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        // 缺必填的查询参数
        mvc.perform(get("/api/agent/integration/probe/param").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("userId 不能为空"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        // 直接标在参数上的约束
        mvc.perform(get("/api/agent/integration/probe").param("keyword", "ab").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        // 业务代码抛出的参数不合法
        mvc.perform(get("/api/agent/integration/probe/illegal").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("数字员工不存在"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));

        // 合法的请求照常
        mvc.perform(get("/api/agent/integration/probe").param("keyword", "abc").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk());
        mvc.perform(post("/api/agent/integration/probe/body").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"zhangsan\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("zhangsan"));
    }

    @Test
    void exceptionsOutsideTheImContractKeepTheGlobalMapping() throws Exception {
        // 方法权限的拒绝仍是 403，没有 errorCode
        mvc.perform(get("/api/agent/integration/probe/denied").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data").doesNotExist());
        // 其余异常仍是 500，消息沿用全局处理器的写法
        mvc.perform(get("/api/agent/integration/probe/crash").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("数据库连不上"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /** 异常处理只作用于本包：别的包里的控制器抛出同样的异常，仍由全局处理器返回，没有 errorCode。 */
    @Test
    void controllersOutsideThePackageKeepTheGlobalResponses() throws Exception {
        var organization = mock(AgentOrganizationService.class);
        when(organization.organization("agent-1", "admin")).thenThrow(new IllegalArgumentException("别处的接口"));
        var outside = MockMvcBuilders.standaloneSetup(new AgentController(mock(AgentWorkbenchService.class),
                        mock(AgentOptionsService.class), organization, mock(AgentConfigurationModelService.class)))
                .setControllerAdvice(new GlobalExceptionHandler(), new ImExceptionHandler())
                .build();

        outside.perform(get("/api/agents/{id}/organization", "agent-1").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("别处的接口"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    // ================= T-05：正式的六个接口 =================

    @Test
    void createBindsTheRequestAndReturnsTheServiceResult() throws Exception {
        when(bindings.createAndBind(any())).thenReturn(
                new ImAgentCreateResult("agent-1", "石浩分身", "new-provider/glm-5.3-flash", "SERVER", "ACTIVE", null));

        mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"agentId":"agt_shihao_001","agentName":"石浩分身",
                         "owner":{"userId":"shihao","displayName":"石浩","email":null},
                         "access":{"gateway":"http://platform.test/agent/v1","token":"%s"}}""".formatted(AGENT_TOKEN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                .andExpect(jsonPath("$.data.name").value("石浩分身"))
                .andExpect(jsonPath("$.data.model").value("new-provider/glm-5.3-flash"))
                .andExpect(jsonPath("$.data.runMode").value("SERVER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.link").isEmpty());

        ArgumentCaptor<ImAgentCreateRequest> request = ArgumentCaptor.forClass(ImAgentCreateRequest.class);
        verify(bindings).createAndBind(request.capture());
        assertEquals("agt_shihao_001", request.getValue().agentId());
        assertEquals("shihao", request.getValue().owner().userId());
        assertEquals("石浩", request.getValue().owner().displayName());
        assertEquals("http://platform.test/agent/v1", request.getValue().access().gateway());
        assertEquals(AGENT_TOKEN, request.getValue().access().token());
        assertEquals("ImAccess[gateway=http://platform.test/agent/v1, token=***]", request.getValue().access().toString(),
                "请求对象的 toString 不带密钥");
    }

    @Test
    void bindRenameStateRemoveAndEmployeesGoToTheirOwnServiceMethod() throws Exception {
        when(bindings.bindExisting(any(), any())).thenReturn(
                new ImAgentBindingResult("agent-1", "周报助手", null, "SERVER", "ACTIVE"));
        mvc.perform(post("/api/agent/integration/agents/{agentId}/bind", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"workhubAgentId":"agent-1","owner":{"userId":"shihao"},
                         "access":{"gateway":"http://platform.test/agent/v1","token":"%s"}}""".formatted(AGENT_TOKEN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"));

        when(bindings.rename(any(), any())).thenReturn(new ImAgentRenameResponse(AGENT, "新名字"));
        mvc.perform(put("/api/agent/integration/agents/{agentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"agentName\":\"新名字\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.agentId").value(AGENT))
                .andExpect(jsonPath("$.data.agentName").value("新名字"));

        when(bindings.state(AGENT)).thenReturn(new ImAgentStatusResponse("agent-1", "SERVER", "ACTIVE", null,
                List.of(new ImGroupView("grp_workhub", "WorkHub分身联调测试"))));
        mvc.perform(get("/api/agent/integration/agents/{agentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                .andExpect(jsonPath("$.data.runMode").value("SERVER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.lastHeartbeatAt").isEmpty())
                .andExpect(jsonPath("$.data.groups[0].id").value("grp_workhub"))
                .andExpect(jsonPath("$.data.groups[0].name").value("WorkHub分身联调测试"));

        when(bindings.remove(AGENT)).thenReturn(new ImRemovedResponse(true));
        mvc.perform(delete("/api/agent/integration/agents/{agentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.removed").value(true));

        var shihao = new ImEmployeesResponse(
                new ImEmployeesResponse.ImUserView("shihao", "石浩"), List.of());
        when(bindings.employees("shihao", null)).thenReturn(shihao);
        when(bindings.employees(null, "shihao@example.com")).thenReturn(shihao);
        mvc.perform(get("/api/agent/integration/employees").param("userId", "shihao").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.username").value("shihao"))
                .andExpect(jsonPath("$.data.user.displayName").value("石浩"))
                .andExpect(jsonPath("$.data.employees").isArray());
        mvc.perform(get("/api/agent/integration/employees").param("email", "shihao@example.com")
                        .header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.username").value("shihao"));

        verify(bindings).bindExisting(eq(AGENT), any());
        verify(bindings).rename(AGENT, new ImAgentRenameRequest("新名字"));
        verify(bindings).remove(AGENT);
        verify(bindings).employees("shihao", null);
        verify(bindings).employees(null, "shihao@example.com");
    }

    // ================= T-21：更新接入密钥 =================

    @Test
    void updateAccessReturnsTheBindingResultIncludingARevivedOneAndBindsTheRequest() throws Exception {
        when(bindings.updateAccess(eq(AGENT), any())).thenReturn(
                new ImAgentBindingResult("agent-1", "石浩分身", "new-provider/glm-5.3-flash", "SERVER", "ACTIVE"));

        mvc.perform(put("/api/agent/integration/agents/{agentId}/access", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"gateway\":\"http://platform.test/agent/v1\",\"token\":\"%s\"}".formatted(AGENT_TOKEN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                .andExpect(jsonPath("$.data.name").value("石浩分身"))
                .andExpect(jsonPath("$.data.model").value("new-provider/glm-5.3-flash"))
                .andExpect(jsonPath("$.data.runMode").value("SERVER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.token").doesNotExist());

        ArgumentCaptor<ImAccessUpdateRequest> request = ArgumentCaptor.forClass(ImAccessUpdateRequest.class);
        verify(bindings).updateAccess(eq(AGENT), request.capture());
        assertEquals("http://platform.test/agent/v1", request.getValue().gateway());
        assertEquals(AGENT_TOKEN, request.getValue().token());
        assertEquals("ImAccessUpdateRequest[gateway=http://platform.test/agent/v1, token=***]", request.getValue().toString(),
                "请求对象的 toString 不带密钥");

        // 不传网关时 gateway 是 null，由服务保持原值；返回的字段与新建相同
        reset(bindings);
        when(bindings.updateAccess(eq(AGENT), any())).thenReturn(
                new ImAgentBindingResult("agent-1", "石浩分身", "new-provider/glm-5.3-flash", "SERVER", "ACTIVE"));
        mvc.perform(put("/api/agent/integration/agents/{agentId}/access", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"%s\"}".formatted(AGENT_TOKEN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(content().string(not(containsString(AGENT_TOKEN))));
        verify(bindings).updateAccess(eq(AGENT), request.capture());
        assertNull(request.getValue().gateway());
        assertEquals(AGENT_TOKEN, request.getValue().token());
    }

    @Test
    void updateAccessMapsThePlatformVerdictTo422And502AndAMissingOrRemovedBindingTo404() throws Exception {
        // /me 返回的编号对不上、密钥被拒：422 AGENT_TOKEN_INVALID
        String mismatch = "平台 /me 返回的分身编号是 agt_other，与请求的 agt_shihao_001 不一致，请核对密钥";
        when(bindings.updateAccess(eq(AGENT), any())).thenThrow(BindingException.tokenInvalid(mismatch));
        mvc.perform(put("/api/agent/integration/agents/{agentId}/access", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"agt-secret\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value(mismatch))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_TOKEN_INVALID"));

        // 调不通平台：502 AGENT_UNREACHABLE（替身先建好，不能写在 thenThrow 的参数里）
        reset(bindings);
        ImAgentClientException unreachable = clientFailure(Category.UNREACHABLE);
        when(bindings.updateAccess(eq(AGENT), any())).thenThrow(unreachable);
        mvc.perform(put("/api/agent/integration/agents/{agentId}/access", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"agt-secret\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNREACHABLE"));

        // 绑定从来没有，或者已经随删除同步作废：404 AGENT_NOT_FOUND
        reset(bindings);
        when(bindings.updateAccess(eq(AGENT), any())).thenThrow(BindingException.agentNotFound("平台 Agent agt_shihao_001 没有启用中的绑定"));
        mvc.perform(put("/api/agent/integration/agents/{agentId}/access", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"agt-secret\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("平台 Agent agt_shihao_001 没有启用中的绑定"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_NOT_FOUND"));
    }

    @Test
    void updateAccessRejectsInvalidBodiesAs400AndNeverReachesTheService() throws Exception {
        String url = "/api/agent/integration/agents/{agentId}/access";
        // 缺 token；token 是空白；token 超过 512；gateway 超过 255
        for (String body : List.of("{\"gateway\":\"http://platform.test\"}", "{\"token\":\" \"}",
                "{\"token\":\"" + "x".repeat(513) + "\"}", "{\"gateway\":\"http://platform.test/" + "x".repeat(300) + "\",\"token\":\"t\"}")) {
            mvc.perform(put(url, AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(1))
                    .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        }
        // 请求体不是合法的 JSON
        mvc.perform(put(url, AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"token\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求体格式不合法"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        verifyNoInteractions(bindings);
    }

    @Test
    void updateAccessWithoutTheSecretIs401AndNeverReachesTheService() throws Exception {
        String body = "{\"gateway\":\"http://platform.test/agent/v1\",\"token\":\"agt-secret\"}";
        mvc.perform(put("/api/agent/integration/agents/{agentId}/access", AGENT).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
        mvc.perform(put("/api/agent/integration/agents/{agentId}/access", AGENT).header(HttpHeaders.AUTHORIZATION, "Bearer wrong")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
        verifyNoInteractions(bindings);
    }

    @ParameterizedTest
    @CsvSource({"OWNER_NOT_FOUND,404,AGENT_OWNER_NOT_FOUND", "OWNER_FORBIDDEN,403,AGENT_OWNER_FORBIDDEN",
            "AGENT_ALREADY_BOUND,409,AGENT_ALREADY_BOUND", "TOKEN_INVALID,422,AGENT_TOKEN_INVALID",
            "AGENT_NOT_FOUND,404,AGENT_NOT_FOUND"})
    void bindingFailuresCarryTheCodeAndStatusOfTheDesignTable(String code, int expectedStatus, String errorCode) throws Exception {
        when(bindings.createAndBind(any())).thenThrow(BindingException.of(Code.valueOf(code), "绑定失败：" + code));

        mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"agentId":"agt_shihao_001","agentName":"石浩分身",
                         "owner":{"userId":"shihao"},"access":{"gateway":"http://platform.test","token":"agt-secret"}}"""))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("绑定失败：" + code))
                .andExpect(jsonPath("$.data.errorCode").value(errorCode));
    }

    @Test
    void invalidBodiesAndServiceLevelValidationFailuresAre400AndNeverReachTheServiceUnvalidated() throws Exception {
        // 缺必填字段：请求体校验就挡住
        mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        mvc.perform(put("/api/agent/integration/agents/{agentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"agentName\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        verifyNoInteractions(bindings);

        // 服务里的参数不合法（例如员工停用、默认模型不可用）
        when(bindings.bindExisting(any(), any())).thenThrow(new IllegalArgumentException("数字员工已停用，启用后才能绑定到接入平台"));
        mvc.perform(post("/api/agent/integration/agents/{agentId}/bind", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"workhubAgentId":"agent-1","owner":{"userId":"shihao"},
                         "access":{"gateway":"http://platform.test","token":"agt-secret"}}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("数字员工已停用，启用后才能绑定到接入平台"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
    }

    @Test
    void platformFailuresOnTheRealEndpointsAreTokenInvalidOrUnreachable() throws Exception {
        // 替身要先配好再交给 when(...)：在 when(...) 里配会打断 Mockito 正在做的记录
        ImAgentClientException rejected = clientFailure(Category.TOKEN_INVALID);
        when(bindings.createAndBind(any())).thenThrow(rejected);
        mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"agentId":"agt_shihao_001","agentName":"石浩分身",
                         "owner":{"userId":"shihao"},"access":{"gateway":"http://platform.test","token":"agt-secret"}}"""))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_TOKEN_INVALID"));

        reset(bindings);
        ImAgentClientException unreachable = clientFailure(Category.UNREACHABLE);
        when(bindings.state(AGENT)).thenThrow(unreachable);
        mvc.perform(get("/api/agent/integration/agents/{agentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNREACHABLE"));
    }

    @Test
    void requestsWithoutTheSecretNeverReachTheRealEndpoints() throws Exception {
        mvc.perform(post("/api/agent/integration/agents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"agt_shihao_001\",\"agentName\":\"石浩分身\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/agent/integration/employees").param("userId", "shihao").header(HttpHeaders.AUTHORIZATION, "Bearer wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
        verifyNoInteractions(bindings);
    }

    // ================= T-23a：创建的两种模式、关联（Design 3.12） =================

    @Test
    void createBindsTheModeAndTheLinkAndReturnsTheLinkWithItsCredential() throws Exception {
        String credential = "whp_" + "A".repeat(43);
        when(bindings.createAndBind(any())).thenReturn(new ImAgentCreateResult("agent-1", "石浩分身",
                "new-provider/glm-5.3-flash", "SERVER", "ACTIVE", new ImAgentLinkResult(7L, credential)));

        mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"agentId":"agt_shihao_001","agentName":"石浩分身","mode":"create_and_link",
                         "owner":{"userId":"shihao"},"access":{"gateway":"http://platform.test","token":"%s"},
                         "link":{"agentId":"peer-local-1","name":"本地助手","type":"local",
                                 "endpoint":"http://10.10.8.21:18080/agent/peer","token":"%s",
                                 "owner":{"userId":"wangwu","displayName":"王五"}}}""".formatted(AGENT_TOKEN, PEER_TOKEN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.link.linkId").value(7))
                .andExpect(jsonPath("$.data.link.credential").value(credential));

        // JSON 字段名按 Design 3.12（agentId、name、type）；mode 原样交给服务去认，不分大小写
        ArgumentCaptor<ImAgentCreateRequest> request = ArgumentCaptor.forClass(ImAgentCreateRequest.class);
        verify(bindings).createAndBind(request.capture());
        assertEquals("create_and_link", request.getValue().mode());
        assertEquals(new ImLinkRequest("peer-local-1", "本地助手", "local", "http://10.10.8.21:18080/agent/peer", PEER_TOKEN,
                new ImOwner("wangwu", "王五", null)), request.getValue().link());
        assertEquals("ImLinkRequest[agentId=peer-local-1, name=本地助手, type=local, endpoint=http://10.10.8.21:18080/agent/peer, "
                + "token=***, owner=ImOwner[userId=wangwu, displayName=王五, email=null]]", request.getValue().link().toString(),
                "link 的 toString 不带对方给的凭据");
    }

    @Test
    void linkEndpointsBindTheRequestsAndGoToTheirOwnServiceMethods() throws Exception {
        String credential = "whp_" + "B".repeat(43);
        String links = "/api/agent/integration/agents/{agentId}/links";
        String one = "/api/agent/integration/agents/{agentId}/links/{linkId}";

        // 建立关联：请求体就是 link 对象；返回 {linkId, credential}
        when(bindings.link(eq(AGENT), any())).thenReturn(new ImAgentLinkResult(7L, credential));
        mvc.perform(post(links, AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content(LINK_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.linkId").value(7))
                .andExpect(jsonPath("$.data.credential").value(credential))
                .andExpect(content().string(not(containsString(PEER_TOKEN))));

        // 关联清单：数组，含已解除的（带 status），没有任何凭据
        LocalDateTime at = LocalDateTime.of(2026, 12, 25, 11, 30);
        String endpoint = "http://10.10.8.21:18080/agent/peer";
        when(bindings.links(AGENT)).thenReturn(List.of(
                new ImAgentLinkView(7L, "agent-1", "LOCAL", "peer-local-1", "本地助手", endpoint, "shihao", "ACTIVE",
                        ImIntegrationTokenFilter.SYSTEM_PRINCIPAL, at, at),
                new ImAgentLinkView(6L, "agent-1", "PLATFORM", "peer-platform-1", "平台内助手", "http://platform.test/agent", "wangwu",
                        "REVOKED", ImIntegrationTokenFilter.SYSTEM_PRINCIPAL, at, at)));
        mvc.perform(get(links, AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].linkId").value(7))
                .andExpect(jsonPath("$.data[0].agentId").value("agent-1"))
                .andExpect(jsonPath("$.data[0].peerType").value("LOCAL"))
                .andExpect(jsonPath("$.data[0].peerAgentId").value("peer-local-1"))
                .andExpect(jsonPath("$.data[0].peerAgentName").value("本地助手"))
                .andExpect(jsonPath("$.data[0].peerEndpoint").value(endpoint))
                .andExpect(jsonPath("$.data[0].peerUsername").value("shihao"))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.data[0].createdBy").value(ImIntegrationTokenFilter.SYSTEM_PRINCIPAL))
                .andExpect(jsonPath("$.data[0].createdAt").isNotEmpty())
                .andExpect(jsonPath("$.data[0].updatedAt").isNotEmpty())
                .andExpect(jsonPath("$.data[1].status").value("REVOKED"))
                .andExpect(jsonPath("$.data[0].credential").doesNotExist())
                .andExpect(jsonPath("$.data[0].credentialHash").doesNotExist())
                .andExpect(jsonPath("$.data[0].peerTokenEncrypted").doesNotExist());
        // 没有关联时是空数组
        when(bindings.links("agt_none")).thenReturn(List.of());
        mvc.perform(get(links, "agt_none").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());

        // 更新：{endpoint, token, rotateCredential} 原样交给服务；只改地址和对方凭据时 credential 为 null
        when(bindings.updateLink(eq(AGENT), eq(7L), any())).thenReturn(new ImAgentLinkResult(7L, null));
        mvc.perform(put(one, AGENT, 7).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"endpoint\":\"%s/v2\",\"token\":\"%s\",\"rotateCredential\":true}".formatted(endpoint, "t".repeat(9))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.linkId").value(7))
                .andExpect(jsonPath("$.data.credential").isEmpty());
        // 只传 rotateCredential 也行
        mvc.perform(put(one, AGENT, 7).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rotateCredential\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.linkId").value(7));
        ArgumentCaptor<ImLinkUpdateRequest> update = ArgumentCaptor.forClass(ImLinkUpdateRequest.class);
        verify(bindings, times(2)).updateLink(eq(AGENT), eq(7L), update.capture());
        assertEquals(endpoint + "/v2", update.getAllValues().get(0).endpoint());
        assertEquals("t".repeat(9), update.getAllValues().get(0).token());
        assertEquals(Boolean.TRUE, update.getAllValues().get(0).rotateCredential());
        assertEquals("ImLinkUpdateRequest[endpoint=" + endpoint + "/v2, token=***, rotateCredential=true]",
                update.getAllValues().get(0).toString(), "toString 不带对方给的凭据");
        assertNull(update.getAllValues().get(1).endpoint());
        assertNull(update.getAllValues().get(1).token());
        assertEquals(Boolean.TRUE, update.getAllValues().get(1).rotateCredential());

        // 解除：{linkId, removed}
        when(bindings.revokeLink(AGENT, 7L)).thenReturn(new ImLinkRemovedResponse(7L, true));
        mvc.perform(delete(one, AGENT, 7).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.linkId").value(7))
                .andExpect(jsonPath("$.data.removed").value(true));
        when(bindings.revokeLink(AGENT, 7L)).thenReturn(new ImLinkRemovedResponse(7L, false));
        mvc.perform(delete(one, AGENT, 7).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(jsonPath("$.data.removed").value(false));

        ArgumentCaptor<ImLinkRequest> link = ArgumentCaptor.forClass(ImLinkRequest.class);
        verify(bindings).link(eq(AGENT), link.capture());
        assertEquals(new ImLinkRequest("peer-local-1", "本地助手", "LOCAL", endpoint, PEER_TOKEN, null), link.getValue());
        verify(bindings).links(AGENT);
        verify(bindings).links("agt_none");
        verify(bindings, times(2)).revokeLink(AGENT, 7L);
    }

    @Test
    void linkEndpointsMapServiceFailuresToTheErrorCodesAndRejectInvalidBodiesBeforeTheService() throws Exception {
        String links = "/api/agent/integration/agents/{agentId}/links";
        String one = "/api/agent/integration/agents/{agentId}/links/{linkId}";

        // 平台 Agent 不存在、已随删除同步作废：404 AGENT_NOT_FOUND
        when(bindings.link(eq("agt_none"), any())).thenThrow(BindingException.agentNotFound("平台 Agent agt_none 没有启用中的绑定"));
        mvc.perform(post(links, "agt_none").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content(LINK_BODY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("平台 Agent agt_none 没有启用中的绑定"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_NOT_FOUND"));
        // 对方 Agent 背后的人对不上账号：404 AGENT_OWNER_NOT_FOUND（在 link 后面补一个 owner，最外层的右括号要留着）
        when(bindings.link(eq(AGENT), any())).thenThrow(BindingException.ownerNotFound(
                "对方 Agent 背后的人没有 WorkHub 账号，或账号已停用：平台用户 stranger"));
        mvc.perform(post(links, AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(LINK_BODY.replace("}", ",\"owner\":{\"userId\":\"stranger\"}}")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_OWNER_NOT_FOUND"));
        // linkId 不是这个分身的关联、或已解除：404 AGENT_NOT_FOUND；三样都不传：服务里的参数不合法，400
        when(bindings.updateLink(eq(AGENT), eq(99L), any())).thenThrow(BindingException.agentNotFound("关联不存在：99"));
        mvc.perform(put(one, AGENT, 99).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rotateCredential\":true}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("关联不存在：99"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_NOT_FOUND"));
        when(bindings.updateLink(eq(AGENT), eq(7L), any()))
                .thenThrow(new IllegalArgumentException("endpoint 与 token 至少要提供一个"));
        mvc.perform(put(one, AGENT, 7).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("endpoint 与 token 至少要提供一个"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));

        // link 的字段不合规：请求体校验就挡住，400，不进服务。依次是：全缺、编号空白、名称超长、类型超长、地址超长、凭据超长、
        // 带了 owner 却没有 userId
        reset(bindings);
        String prefix = "{\"agentId\":\"peer-local-1\",\"name\":\"本地助手\",\"type\":\"LOCAL\"";
        String tail = ",\"endpoint\":\"http://10.10.8.21:18080/agent/peer\",\"token\":\"" + PEER_TOKEN + "\"}";
        for (String body : List.of("{}",
                "{\"agentId\":\" \",\"name\":\"本地助手\",\"type\":\"LOCAL\"" + tail,
                "{\"agentId\":\"peer-local-1\",\"name\":\"" + "名".repeat(129) + "\",\"type\":\"LOCAL\"" + tail,
                "{\"agentId\":\"peer-local-1\",\"name\":\"本地助手\",\"type\":\"" + "X".repeat(17) + "\"" + tail,
                prefix + ",\"endpoint\":\"" + "http://x/".repeat(40) + "\",\"token\":\"t\"}",
                prefix + ",\"endpoint\":\"http://10.10.8.21\",\"token\":\"" + "x".repeat(513) + "\"}",
                prefix + tail.replace("}", ",\"owner\":{\"displayName\":\"王五\"}}"))) {
            mvc.perform(post(links, AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(1))
                    .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        }
        // 创建并关联时 link 不合规同样挡在接口层；带了 link 而 mode 没对上由服务报 400
        String create = "{\"agentId\":\"agt_shihao_001\",\"agentName\":\"石浩分身\",\"mode\":\"CREATE_AND_LINK\","
                + "\"owner\":{\"userId\":\"shihao\"},\"access\":{\"gateway\":\"http://platform.test\",\"token\":\"agt-secret\"},"
                + "\"link\":{\"agentId\":\" \"}}";
        mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content(create))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        // 更新请求里的地址、凭据超长
        for (String body : List.of("{\"endpoint\":\"" + "http://x/".repeat(40) + "\"}", "{\"token\":\"" + "x".repeat(513) + "\"}")) {
            mvc.perform(put(one, AGENT, 7).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        }
        // linkId 不是数字：400
        mvc.perform(put(one, AGENT, "x").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rotateCredential\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("linkId 格式不正确"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
        // 请求体不是合法的 JSON
        mvc.perform(post(links, AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求体格式不合法"));
        verifyNoInteractions(bindings);

        // 服务里的参数不合法（mode 与 link 对不上、link 的格式）照常是 400
        when(bindings.createAndBind(any())).thenThrow(new IllegalArgumentException("带了 link 时 mode 必须是 CREATE_AND_LINK"));
        mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"agentId":"agt_shihao_001","agentName":"石浩分身",
                         "owner":{"userId":"shihao"},"access":{"gateway":"http://platform.test","token":"agt-secret"},
                         "link":{"agentId":"peer-1","name":"本地助手","type":"LOCAL","endpoint":"ftp://10.10.8.21","token":"t"}}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("带了 link 时 mode 必须是 CREATE_AND_LINK"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
    }

    @Test
    void linkEndpointsNeedTheSecretAndNeverReachTheServiceWithoutIt() throws Exception {
        mvc.perform(post("/api/agent/integration/agents/{agentId}/links", AGENT)
                        .contentType(MediaType.APPLICATION_JSON).content(LINK_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
        mvc.perform(get("/api/agent/integration/agents/{agentId}/links", AGENT).header(HttpHeaders.AUTHORIZATION, "Bearer wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
        mvc.perform(put("/api/agent/integration/agents/{agentId}/links/{linkId}", AGENT, 7)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rotateCredential\":true}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/agent/integration/agents/{agentId}/links/{linkId}", AGENT, 7))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(bindings);
    }

    /** 只在测试里的探针：把每种失败原样抛出。 */
    @RestController
    @RequestMapping("/api/agent/integration")
    static class ProbeController {

        @GetMapping("/probe")
        ApiResponse<Map<String, Object>> probe(@RequestParam(required = false) @Size(min = 3) String keyword) {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            return ApiResponse.success(Map.of("principal", authentication.getName(),
                    "authorities", authentication.getAuthorities().stream().map(authority -> authority.getAuthority()).toList()));
        }

        @GetMapping("/probe/{code}")
        ApiResponse<Void> fail(@PathVariable String code) {
            throw switch (code) {
                case "AGENT_OWNER_NOT_FOUND" -> ImIntegrationException.ownerNotFound("探针：" + code);
                case "AGENT_OWNER_FORBIDDEN" -> ImIntegrationException.ownerForbidden("探针：" + code);
                case "AGENT_ALREADY_BOUND" -> ImIntegrationException.agentAlreadyBound("探针：" + code);
                case "AGENT_TOKEN_INVALID" -> ImIntegrationException.tokenInvalid("探针：" + code);
                case "AGENT_VALIDATION_FAILED" -> ImIntegrationException.invalid("探针：" + code);
                case "AGENT_UNREACHABLE" -> ImIntegrationException.unreachable("探针：" + code);
                default -> new IllegalArgumentException("认不出的错误码 " + code);
            };
        }

        @GetMapping("/probe/client/{category}")
        ApiResponse<Void> client(@PathVariable String category) {
            throw clientFailure(Category.valueOf(category));
        }

        @PostMapping("/probe/body")
        ApiResponse<String> body(@Valid @RequestBody ImIdentityBindRequest request) {
            return ApiResponse.success(request.username());
        }

        @GetMapping("/probe/param")
        ApiResponse<String> param(@RequestParam String userId) {
            return ApiResponse.success(userId);
        }

        @GetMapping("/probe/illegal")
        ApiResponse<Void> illegal() {
            throw new IllegalArgumentException("数字员工不存在");
        }

        @GetMapping("/probe/denied")
        ApiResponse<Void> denied() {
            throw new AccessDeniedException("没有 agent:view");
        }

        @GetMapping("/probe/crash")
        ApiResponse<Void> crash() {
            throw new IllegalStateException("数据库连不上");
        }
    }

    /** ImAgentClientException 的构造函数不对外公开，测试里用替身。 */
    private static ImAgentClientException clientFailure(Category category) {
        ImAgentClientException failure = mock(ImAgentClientException.class);
        when(failure.category()).thenReturn(category);
        when(failure.getMessage()).thenReturn("接入平台调用失败：" + category);
        return failure;
    }
}
