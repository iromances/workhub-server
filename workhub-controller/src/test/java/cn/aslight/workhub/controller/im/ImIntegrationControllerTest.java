package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.controller.agent.AgentController;
import cn.aslight.workhub.model.im.ImAgentBindingResult;
import cn.aslight.workhub.model.im.ImAgentCreateRequest;
import cn.aslight.workhub.model.im.ImAgentRenameRequest;
import cn.aslight.workhub.model.im.ImAgentRenameResponse;
import cn.aslight.workhub.model.im.ImAgentStatusResponse;
import cn.aslight.workhub.model.im.ImEmployeesResponse;
import cn.aslight.workhub.model.im.ImGroupView;
import cn.aslight.workhub.model.im.ImIdentityBindRequest;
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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REQ-f28567e3 T-03、T-05：面向 IM 平台的入口 /api/im/integration/**。
 *
 * <p>过滤器放行与拒绝、每种失败按 Design 3.2 返回 HTTP 状态和 data.errorCode，用同包里的探针控制器核对（探针只在测试里，不进正式代码）；
 * 正式的 {@link ImIntegrationController} 的六个接口核对路径、请求体绑定、转调服务和错误码换算，规则本身见 ImBindingServiceTest。
 * 这里是 standalone 装配：类上 @PreAuthorize 的运行时效果见 bootstrap 模块的 ImIntegrationSecurityChainTest。
 */
class ImIntegrationControllerTest {
    private static final String SECRET = "im-inbound-secret";
    private static final String AUTHORIZED = "Bearer " + SECRET;
    private static final String AGENT = "agt_shihao_001";
    private static final String AGENT_TOKEN = "agt-secret-7f3a9c";

    private final SysConfigService configs = mock(SysConfigService.class);
    private final ImBindingService bindings = mock(ImBindingService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(configs.requireSecretValue("im.integration", "inboundToken")).thenReturn(SECRET);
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
        assertArrayEquals(new String[]{"/api/im/integration"},
                AnnotatedElementUtils.findMergedAnnotation(ImIntegrationController.class, RequestMapping.class).path());
        // 第二道锁：只认过滤器给出的系统身份
        assertEquals("hasAuthority('" + ImIntegrationTokenFilter.SYSTEM_AUTHORITY + "')",
                ImIntegrationController.class.getAnnotation(PreAuthorize.class).value());
    }

    @Test
    void rejectsMissingWrongAndUnconfiguredSecretBeforeReachingTheController() throws Exception {
        // 没带、带错、带的是别的认证方式：都是 401，响应是 ApiResponse，data 里是机器可读的错误码
        for (MockHttpServletRequestBuilder rejected : new MockHttpServletRequestBuilder[]{
                get("/api/im/integration/probe"),
                get("/api/im/integration/probe").header(HttpHeaders.AUTHORIZATION, "Bearer wrong"),
                post("/api/im/integration/agents").header(HttpHeaders.AUTHORIZATION, "Basic aW06c2VjcmV0")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"imAgentId\":\"agt-1\"}")}) {
            mvc.perform(rejected)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value(1))
                    .andExpect(jsonPath("$.message").value("IM 服务密钥缺失或不正确"))
                    .andExpect(jsonPath("$.data.errorCode").value("IM_UNAUTHORIZED"));
        }

        // 系统里没有配置密钥：带着正确的密钥也拒绝，响应和上面一样
        when(configs.requireSecretValue("im.integration", "inboundToken"))
                .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：im.integration.inboundToken"));
        mvc.perform(get("/api/im/integration/probe").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("IM 服务密钥缺失或不正确"))
                .andExpect(jsonPath("$.data.errorCode").value("IM_UNAUTHORIZED"));
    }

    @Test
    void reachesTheControllerWithTheRightSecret() throws Exception {
        mvc.perform(get("/api/im/integration/probe").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.principal").value(ImIntegrationTokenFilter.SYSTEM_PRINCIPAL))
                .andExpect(jsonPath("$.data.authorities[0]").value(ImIntegrationTokenFilter.SYSTEM_AUTHORITY));
    }

    @ParameterizedTest
    @CsvSource({"IM_OWNER_NOT_FOUND,404", "IM_OWNER_FORBIDDEN,403", "IM_AGENT_ALREADY_BOUND,409",
            "IM_TOKEN_INVALID,422", "IM_VALIDATION_FAILED,400", "IM_UNREACHABLE,502"})
    void returnsEachErrorCodeWithItsHttpStatus(String code, int expectedStatus) throws Exception {
        mvc.perform(get("/api/im/integration/probe/{code}", code).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("探针：" + code))
                .andExpect(jsonPath("$.data.errorCode").value(code));
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_INVALID,422,IM_TOKEN_INVALID", "UNREACHABLE,502,IM_UNREACHABLE", "TIMEOUT,502,IM_UNREACHABLE",
            "REMOTE_ERROR,502,IM_UNREACHABLE", "BAD_RESPONSE,502,IM_UNREACHABLE", "ALREADY_TAKEN,502,IM_UNREACHABLE"})
    void platformFailuresAreTokenInvalidWhenRejectedAndUnreachableOtherwise(String category, int expectedStatus, String code)
            throws Exception {
        mvc.perform(get("/api/im/integration/probe/client/{category}", category).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("IM 平台调用失败：" + category))
                .andExpect(jsonPath("$.data.errorCode").value(code));
    }

    @Test
    void validationFailuresAre400WithImValidationFailed() throws Exception {
        // 请求体字段不合法
        mvc.perform(post("/api/im/integration/probe/body").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));
        // 请求体不是合法的 JSON
        mvc.perform(post("/api/im/integration/probe/body").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求体格式不合法"))
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));
        // 缺必填的查询参数
        mvc.perform(get("/api/im/integration/probe/param").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("imUserId 不能为空"))
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));
        // 直接标在参数上的约束
        mvc.perform(get("/api/im/integration/probe").param("keyword", "ab").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));
        // 业务代码抛出的参数不合法
        mvc.perform(get("/api/im/integration/probe/illegal").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("数字员工不存在"))
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));

        // 合法的请求照常
        mvc.perform(get("/api/im/integration/probe").param("keyword", "abc").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk());
        mvc.perform(post("/api/im/integration/probe/body").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"zhangsan\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("zhangsan"));
    }

    @Test
    void exceptionsOutsideTheImContractKeepTheGlobalMapping() throws Exception {
        // 方法权限的拒绝仍是 403，没有 errorCode
        mvc.perform(get("/api/im/integration/probe/denied").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data").doesNotExist());
        // 其余异常仍是 500，消息沿用全局处理器的写法
        mvc.perform(get("/api/im/integration/probe/crash").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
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
                new ImAgentBindingResult("agent-1", "石浩分身", "new-provider/glm-5.3-flash", "SERVER", "ACTIVE"));

        mvc.perform(post("/api/im/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"imAgentId":"agt_shihao_001","imAgentName":"石浩分身",
                         "owner":{"imUserId":"shihao","displayName":"石浩","email":null},
                         "access":{"gateway":"http://im.test/agent/v1","token":"%s"}}""".formatted(AGENT_TOKEN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                .andExpect(jsonPath("$.data.name").value("石浩分身"))
                .andExpect(jsonPath("$.data.model").value("new-provider/glm-5.3-flash"))
                .andExpect(jsonPath("$.data.runMode").value("SERVER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));

        ArgumentCaptor<ImAgentCreateRequest> request = ArgumentCaptor.forClass(ImAgentCreateRequest.class);
        verify(bindings).createAndBind(request.capture());
        assertEquals("agt_shihao_001", request.getValue().imAgentId());
        assertEquals("shihao", request.getValue().owner().imUserId());
        assertEquals("石浩", request.getValue().owner().displayName());
        assertEquals("http://im.test/agent/v1", request.getValue().access().gateway());
        assertEquals(AGENT_TOKEN, request.getValue().access().token());
        assertEquals("ImAccess[gateway=http://im.test/agent/v1, token=***]", request.getValue().access().toString(),
                "请求对象的 toString 不带密钥");
    }

    @Test
    void bindRenameStateRemoveAndEmployeesGoToTheirOwnServiceMethod() throws Exception {
        when(bindings.bindExisting(any(), any())).thenReturn(
                new ImAgentBindingResult("agent-1", "周报助手", null, "SERVER", "ACTIVE"));
        mvc.perform(post("/api/im/integration/agents/{imAgentId}/bind", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"workhubAgentId":"agent-1","owner":{"imUserId":"shihao"},
                         "access":{"gateway":"http://im.test/agent/v1","token":"%s"}}""".formatted(AGENT_TOKEN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"));

        when(bindings.rename(any(), any())).thenReturn(new ImAgentRenameResponse(AGENT, "新名字"));
        mvc.perform(put("/api/im/integration/agents/{imAgentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"imAgentName\":\"新名字\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.imAgentId").value(AGENT))
                .andExpect(jsonPath("$.data.imAgentName").value("新名字"));

        when(bindings.state(AGENT)).thenReturn(new ImAgentStatusResponse("agent-1", "SERVER", "ACTIVE", null,
                List.of(new ImGroupView("grp_workhub", "WorkHub分身联调测试"))));
        mvc.perform(get("/api/im/integration/agents/{imAgentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                .andExpect(jsonPath("$.data.runMode").value("SERVER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.lastHeartbeatAt").isEmpty())
                .andExpect(jsonPath("$.data.groups[0].id").value("grp_workhub"))
                .andExpect(jsonPath("$.data.groups[0].name").value("WorkHub分身联调测试"));

        when(bindings.remove(AGENT)).thenReturn(new ImRemovedResponse(true));
        mvc.perform(delete("/api/im/integration/agents/{imAgentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.removed").value(true));

        var shihao = new ImEmployeesResponse(
                new ImEmployeesResponse.ImUserView("shihao", "石浩"), List.of());
        when(bindings.employees("shihao", null)).thenReturn(shihao);
        when(bindings.employees(null, "shihao@example.com")).thenReturn(shihao);
        mvc.perform(get("/api/im/integration/employees").param("imUserId", "shihao").header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.username").value("shihao"))
                .andExpect(jsonPath("$.data.user.displayName").value("石浩"))
                .andExpect(jsonPath("$.data.employees").isArray());
        mvc.perform(get("/api/im/integration/employees").param("email", "shihao@example.com")
                        .header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.username").value("shihao"));

        verify(bindings).bindExisting(eq(AGENT), any());
        verify(bindings).rename(AGENT, new ImAgentRenameRequest("新名字"));
        verify(bindings).remove(AGENT);
        verify(bindings).employees("shihao", null);
        verify(bindings).employees(null, "shihao@example.com");
    }

    @ParameterizedTest
    @CsvSource({"OWNER_NOT_FOUND,404,IM_OWNER_NOT_FOUND", "OWNER_FORBIDDEN,403,IM_OWNER_FORBIDDEN",
            "AGENT_ALREADY_BOUND,409,IM_AGENT_ALREADY_BOUND", "TOKEN_INVALID,422,IM_TOKEN_INVALID",
            "AGENT_NOT_FOUND,404,IM_AGENT_NOT_FOUND"})
    void bindingFailuresCarryTheCodeAndStatusOfTheDesignTable(String code, int expectedStatus, String errorCode) throws Exception {
        when(bindings.createAndBind(any())).thenThrow(BindingException.of(Code.valueOf(code), "绑定失败：" + code));

        mvc.perform(post("/api/im/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"imAgentId":"agt_shihao_001","imAgentName":"石浩分身",
                         "owner":{"imUserId":"shihao"},"access":{"gateway":"http://im.test","token":"agt-secret"}}"""))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("绑定失败：" + code))
                .andExpect(jsonPath("$.data.errorCode").value(errorCode));
    }

    @Test
    void invalidBodiesAndServiceLevelValidationFailuresAre400AndNeverReachTheServiceUnvalidated() throws Exception {
        // 缺必填字段：请求体校验就挡住
        mvc.perform(post("/api/im/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"imAgentId\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));
        mvc.perform(put("/api/im/integration/agents/{imAgentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"imAgentName\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));
        verifyNoInteractions(bindings);

        // 服务里的参数不合法（例如员工停用、默认模型不可用）
        when(bindings.bindExisting(any(), any())).thenThrow(new IllegalArgumentException("数字员工已停用，启用后才能绑定到 IM"));
        mvc.perform(post("/api/im/integration/agents/{imAgentId}/bind", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"workhubAgentId":"agent-1","owner":{"imUserId":"shihao"},
                         "access":{"gateway":"http://im.test","token":"agt-secret"}}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("数字员工已停用，启用后才能绑定到 IM"))
                .andExpect(jsonPath("$.data.errorCode").value("IM_VALIDATION_FAILED"));
    }

    @Test
    void platformFailuresOnTheRealEndpointsAreTokenInvalidOrUnreachable() throws Exception {
        // 替身要先配好再交给 when(...)：在 when(...) 里配会打断 Mockito 正在做的记录
        ImAgentClientException rejected = clientFailure(Category.TOKEN_INVALID);
        when(bindings.createAndBind(any())).thenThrow(rejected);
        mvc.perform(post("/api/im/integration/agents").header(HttpHeaders.AUTHORIZATION, AUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"imAgentId":"agt_shihao_001","imAgentName":"石浩分身",
                         "owner":{"imUserId":"shihao"},"access":{"gateway":"http://im.test","token":"agt-secret"}}"""))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.errorCode").value("IM_TOKEN_INVALID"));

        reset(bindings);
        ImAgentClientException unreachable = clientFailure(Category.UNREACHABLE);
        when(bindings.state(AGENT)).thenThrow(unreachable);
        mvc.perform(get("/api/im/integration/agents/{imAgentId}", AGENT).header(HttpHeaders.AUTHORIZATION, AUTHORIZED))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.data.errorCode").value("IM_UNREACHABLE"));
    }

    @Test
    void requestsWithoutTheSecretNeverReachTheRealEndpoints() throws Exception {
        mvc.perform(post("/api/im/integration/agents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"imAgentId\":\"agt_shihao_001\",\"imAgentName\":\"石浩分身\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/im/integration/employees").param("imUserId", "shihao").header(HttpHeaders.AUTHORIZATION, "Bearer wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.data.errorCode").value("IM_UNAUTHORIZED"));
        verifyNoInteractions(bindings);
    }

    /** 只在测试里的探针：把每种失败原样抛出。 */
    @RestController
    @RequestMapping("/api/im/integration")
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
                case "IM_OWNER_NOT_FOUND" -> ImIntegrationException.ownerNotFound("探针：" + code);
                case "IM_OWNER_FORBIDDEN" -> ImIntegrationException.ownerForbidden("探针：" + code);
                case "IM_AGENT_ALREADY_BOUND" -> ImIntegrationException.agentAlreadyBound("探针：" + code);
                case "IM_TOKEN_INVALID" -> ImIntegrationException.tokenInvalid("探针：" + code);
                case "IM_VALIDATION_FAILED" -> ImIntegrationException.invalid("探针：" + code);
                case "IM_UNREACHABLE" -> ImIntegrationException.unreachable("探针：" + code);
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
        ApiResponse<String> param(@RequestParam String imUserId) {
            return ApiResponse.success(imUserId);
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
        when(failure.getMessage()).thenReturn("IM 平台调用失败：" + category);
        return failure;
    }
}
