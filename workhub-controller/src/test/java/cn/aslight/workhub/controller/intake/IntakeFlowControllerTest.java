package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.intake.IntakeFlowConfigResponse;
import cn.aslight.workhub.model.intake.IntakeFlowSaveRequest;
import cn.aslight.workhub.model.intake.IntakeStageHandlerSaveRequest;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import cn.aslight.workhub.service.intake.IntakeFlowService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REQ-d4ba7da5 T-05：审批流配置的四个写接口与候选只给流程管理权限，读取放开给有「我的需求单」权限的人；
 * 服务的校验提示原样变成 400。
 */
class IntakeFlowControllerTest {
    private static final String API = "/api/intake-flows";
    private static final String MANAGE = "hasAuthority('intake:flow:manage')";

    private final IntakeFlowService service = mock(IntakeFlowService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new IntakeFlowController(service))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    private final UsernamePasswordAuthenticationToken manager = token("admin", "intake:flow:manage");
    private final UsernamePasswordAuthenticationToken requester = token("requester", "intake:request:view");
    private final UsernamePasswordAuthenticationToken nobody = token("nobody");

    @Test
    void readsAreOpenToManagersAndRequestersWritesOnlyToManagers() throws Exception {
        assertNull(IntakeFlowController.class.getAnnotation(PreAuthorize.class), "类级不挂权限，逐个方法写");
        assertEquals("hasAuthority('intake:flow:manage') or hasAuthority('intake:request:view')",
                annotated("listAll"));
        for (String method : List.of("approverOptions", "saveNodes", "disable", "saveStageHandlers")) {
            assertEquals(MANAGE, annotated(method), method);
        }
    }

    @Test
    void listAndApproverOptionsReturnWhatTheServiceGives() throws Exception {
        IntakeFlowConfigResponse config = new IntakeFlowConfigResponse("DEVELOPMENT", "研发需求", null, List.of(), List.of(
                new IntakeFlowConfigResponse.ActionOption("START_CLARIFICATION", "开始澄清")));
        when(service.listAll()).thenReturn(List.of(config));
        mvc.perform(get(API).principal(requester)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].requirementTypeCode").value("DEVELOPMENT"))
                .andExpect(jsonPath("$.data[0].flow").isEmpty())
                .andExpect(jsonPath("$.data[0].actions[0].actionName").value("开始澄清"));
        verify(service).listAll();

        when(service.approverOptions()).thenReturn(List.of(new IntakeUserRef("shihao", "石浩")));
        mvc.perform(get(API + "/approver-options").principal(manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].userName").value("shihao"))
                .andExpect(jsonPath("$.data[0].displayName").value("石浩"));
        verify(service).approverOptions();
    }

    @Test
    void savingDisablingAndStageHandlersDelegateWithTheTypeCodeAndOperator() throws Exception {
        IntakeFlowConfigResponse config = new IntakeFlowConfigResponse("DEVELOPMENT", "研发需求", null, List.of(), List.of());
        when(service.saveNodes(eq("DEVELOPMENT"), any(), eq("admin"))).thenReturn(config);
        mvc.perform(put(API + "/DEVELOPMENT/nodes").principal(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"nodes":[{"name":"业务负责人","approveMode":"OR","approverSource":"FIXED","approvers":["shihao"]},
                                          {"name":"开发负责人确认","approveMode":"OR","approverSource":"DEV_OWNER","approvers":[]}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requirementTypeCode").value("DEVELOPMENT"));
        verify(service).saveNodes(eq("DEVELOPMENT"), eq(new IntakeFlowSaveRequest(List.of(
                new IntakeFlowSaveRequest.Node("业务负责人", "OR", "FIXED", List.of("shihao")),
                new IntakeFlowSaveRequest.Node("开发负责人确认", "OR", "DEV_OWNER", List.of())))), eq("admin"));

        when(service.disable("OPERATIONS", "admin")).thenReturn(config);
        mvc.perform(post(API + "/OPERATIONS/disable").principal(manager)).andExpect(status().isOk());
        verify(service).disable("OPERATIONS", "admin");

        when(service.saveStageHandlers(eq("DEVELOPMENT"), any(), eq("admin"))).thenReturn(config);
        mvc.perform(put(API + "/DEVELOPMENT/stage-handlers").principal(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"handlers":[{"actionCode":"PASS_TESTING","handlerRole":"TEST_OWNER"},
                                             {"actionCode":"CONFIRM_ACCEPTANCE","handlerRole":"APPLICANT"}]}
                                """))
                .andExpect(status().isOk());
        verify(service).saveStageHandlers("DEVELOPMENT", new IntakeStageHandlerSaveRequest(List.of(
                new IntakeStageHandlerSaveRequest.Item("PASS_TESTING", "TEST_OWNER"),
                new IntakeStageHandlerSaveRequest.Item("CONFIRM_ACCEPTANCE", "APPLICANT"))), "admin");
        verifyNoMoreInteractions(service);
    }

    @Test
    void validationMessagesFromTheServiceBecome400WithTheSameText() throws Exception {
        when(service.saveNodes(eq("DEVELOPMENT"), any(), eq("admin")))
                .thenThrow(new IllegalArgumentException("节点名「业务负责人」重复"));
        mvc.perform(put(API + "/DEVELOPMENT/nodes").principal(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"nodes":[{"name":"业务负责人","approveMode":"OR","approverSource":"FIXED","approvers":["shihao"]}]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("节点名「业务负责人」重复"));
        when(service.disable("OPERATIONS", "admin")).thenThrow(new IllegalArgumentException("该需求类型尚未配置启用的审批流程"));
        mvc.perform(post(API + "/OPERATIONS/disable").principal(manager))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("该需求类型尚未配置启用的审批流程"));
        when(service.saveStageHandlers(eq("DEVELOPMENT"), any(), eq("admin")))
                .thenThrow(new IllegalArgumentException("阶段处理人缺少动作：START_CLARIFICATION"));
        mvc.perform(put(API + "/DEVELOPMENT/stage-handlers").principal(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"handlers\":[{\"actionCode\":\"PASS_TESTING\",\"handlerRole\":\"TEST_OWNER\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("阶段处理人缺少动作：START_CLARIFICATION"));
    }

    @Test
    void emptyBodiesAreRejectedBeforeReachingTheService() throws Exception {
        mvc.perform(put(API + "/DEVELOPMENT/nodes").principal(manager).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("nodes 至少配置一个审批节点"));
        mvc.perform(put(API + "/DEVELOPMENT/nodes").principal(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nodes\":[{\"name\":\" \",\"approveMode\":\"OR\",\"approverSource\":\"FIXED\",\"approvers\":[\"shihao\"]}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("nodes[0].name 节点名不能为空"));
        mvc.perform(put(API + "/DEVELOPMENT/stage-handlers").principal(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"handlers\":[{\"actionCode\":\"PASS_TESTING\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("handlers[0].handlerRole 请选择处理人"));
        mvc.perform(put(API + "/DEVELOPMENT/stage-handlers").principal(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求体格式不合法"));
        verifyNoInteractions(service);
    }

    @Test
    void methodSecurityLetsManagersDoEverythingAndRequestersOnlyRead() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(MethodSecurity.class, IntakeFlowController.class);
            context.registerBean(IntakeFlowService.class, () -> service);
            context.refresh();
            IntakeFlowController secured = context.getBean(IntakeFlowController.class);

            SecurityContextHolder.getContext().setAuthentication(manager);
            assertDoesNotThrow(secured::listAll);
            assertDoesNotThrow(secured::approverOptions);
            assertDoesNotThrow(() -> secured.saveNodes("DEVELOPMENT", new IntakeFlowSaveRequest(List.of()), manager));
            assertDoesNotThrow(() -> secured.disable("DEVELOPMENT", manager));
            assertDoesNotThrow(() -> secured.saveStageHandlers("DEVELOPMENT",
                    new IntakeStageHandlerSaveRequest(List.of()), manager));

            // 有「我的需求单」权限的人只读。
            SecurityContextHolder.getContext().setAuthentication(requester);
            assertDoesNotThrow(secured::listAll);
            assertThrows(AccessDeniedException.class, secured::approverOptions);
            assertThrows(AccessDeniedException.class,
                    () -> secured.saveNodes("DEVELOPMENT", new IntakeFlowSaveRequest(List.of()), requester));
            assertThrows(AccessDeniedException.class, () -> secured.disable("DEVELOPMENT", requester));
            assertThrows(AccessDeniedException.class,
                    () -> secured.saveStageHandlers("DEVELOPMENT", new IntakeStageHandlerSaveRequest(List.of()), requester));

            // 什么权限都没有的人读写都不行。
            SecurityContextHolder.getContext().setAuthentication(nobody);
            assertThrows(AccessDeniedException.class, secured::listAll);
            assertThrows(AccessDeniedException.class, secured::approverOptions);
            assertThrows(AccessDeniedException.class,
                    () -> secured.saveNodes("DEVELOPMENT", new IntakeFlowSaveRequest(List.of()), nobody));
            assertThrows(AccessDeniedException.class, () -> secured.disable("DEVELOPMENT", nobody));
            assertThrows(AccessDeniedException.class,
                    () -> secured.saveStageHandlers("DEVELOPMENT", new IntakeStageHandlerSaveRequest(List.of()), nobody));
            // 服务只被放行的调用碰到：管理员五个接口各一次，只读的人只碰到读取；没权限的人一次都没进服务。
            verify(service, times(2)).listAll();
            verify(service).approverOptions();
            verify(service).saveNodes(eq("DEVELOPMENT"), any(), eq("admin"));
            verify(service).disable("DEVELOPMENT", "admin");
            verify(service).saveStageHandlers(eq("DEVELOPMENT"), any(), eq("admin"));
            verifyNoMoreInteractions(service);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void deniedCallsComeBackAs403ThroughTheController() throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(MethodSecurity.class, IntakeFlowController.class);
            context.registerBean(IntakeFlowService.class, () -> service);
            context.refresh();
            MockMvc secured = MockMvcBuilders.standaloneSetup(context.getBean(IntakeFlowController.class))
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            when(service.listAll()).thenReturn(List.of());
            as(secured, requester, get(API).principal(requester)).andExpect(status().isOk());
            as(secured, nobody, get(API).principal(nobody)).andExpect(status().isForbidden());
            as(secured, requester, get(API + "/approver-options").principal(requester)).andExpect(status().isForbidden());
            as(secured, requester, put(API + "/DEVELOPMENT/nodes").principal(requester).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"nodes\":[{\"name\":\"业务负责人\",\"approveMode\":\"OR\",\"approverSource\":\"FIXED\",\"approvers\":[\"shihao\"]}]}"))
                    .andExpect(status().isForbidden());
            as(secured, requester, post(API + "/DEVELOPMENT/disable").principal(requester)).andExpect(status().isForbidden());
            as(secured, requester, put(API + "/DEVELOPMENT/stage-handlers").principal(requester).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"handlers\":[{\"actionCode\":\"PASS_TESTING\",\"handlerRole\":\"TEST_OWNER\"}]}"))
                    .andExpect(status().isForbidden());
            verify(service, times(1)).listAll();
            verifyNoMoreInteractions(service);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * 带着某个登录人发请求。方法级安全读的是 SecurityContext（线程变量），不是请求上的 principal；
     * 独立的 MockMvc 没有安全过滤器链把它放进去，只能自己设、用完清。
     */
    private static ResultActions as(MockMvc mvc, Authentication authentication, RequestBuilder request) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(authentication);
        try {
            return mvc.perform(request);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static String annotated(String methodName) {
        return Arrays.stream(IntakeFlowController.class.getDeclaredMethods())
                .filter(method -> method.getName().equals(methodName))
                .map(method -> method.getAnnotation(PreAuthorize.class))
                .filter(java.util.Objects::nonNull)
                .map(PreAuthorize::value)
                .findFirst().orElse(null);
    }

    private static UsernamePasswordAuthenticationToken token(String name, String... authorities) {
        return new UsernamePasswordAuthenticationToken(name, null,
                Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    }

    @Configuration
    @EnableMethodSecurity
    static class MethodSecurity {
    }
}
