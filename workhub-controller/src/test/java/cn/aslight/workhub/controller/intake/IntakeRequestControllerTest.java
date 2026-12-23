package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.IntakeRequestDecisionResponse;
import cn.aslight.workhub.model.intake.IntakeRequestDetailResponse;
import cn.aslight.workhub.model.intake.IntakeRequestForm;
import cn.aslight.workhub.model.intake.IntakeRequestNodeResponse;
import cn.aslight.workhub.model.intake.IntakeRequestProgress;
import cn.aslight.workhub.model.intake.IntakeRequestRoundResponse;
import cn.aslight.workhub.model.intake.IntakeRequestSummaryResponse;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.intake.IntakeRequestService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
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
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REQ-d4ba7da5 T-08：需求单接口的参数绑定、multipart 表单、附件下载，以及哪些接口挂权限码、哪些交给服务的访问规则。
 */
class IntakeRequestControllerTest {
    private static final String API = "/api/intake-requests";
    private static final LocalDateTime SUBMITTED = LocalDateTime.of(2026, 12, 24, 1, 2, 3);

    private final IntakeRequestService service = mock(IntakeRequestService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new IntakeRequestController(service))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    /** 只有「新建需求单」权限的提出人。 */
    private final UsernamePasswordAuthenticationToken creator = token("creator", "intake:request:create", "intake:request:view");
    /** 只有「待我审批」权限的审批人。 */
    private final UsernamePasswordAuthenticationToken approver = token("approver", "intake:approval:view");
    /** 登录了但没有任何权限码。 */
    private final UsernamePasswordAuthenticationToken nobody = token("nobody");

    @Test
    void onlyOwnerOptionsCreateAndListCarryAPreAuthorize() {
        assertNull(IntakeRequestController.class.getAnnotation(PreAuthorize.class));
        assertEquals("hasAuthority('intake:request:create')", annotated("ownerOptions"));
        assertEquals("hasAuthority('intake:request:create')", annotated("create"));
        assertEquals("hasAuthority('intake:request:view') or hasAuthority('intake:approval:view')", annotated("page"));
        // 详情、附件下载、撤回、重新提交、审批不挂权限码：登录即可，由服务按访问规则把关。
        for (String method : List.of("detail", "download", "withdraw", "resubmit", "decide")) {
            assertNull(annotated(method), method);
        }
    }

    @Test
    void createBindsTheMultipartFormParsesTheDateAndBooleanAndPassesFiles() throws Exception {
        when(service.create(any(), any(), eq("creator"))).thenReturn(detail());
        mvc.perform(multipart(API)
                        .file(new MockMultipartFile("files", "接口文档.pdf", "application/pdf", new byte[]{1, 2}))
                        .file(new MockMultipartFile("files", "说明.txt", "text/plain", "附件内容".getBytes(StandardCharsets.UTF_8)))
                        .param("requirementType", "研发需求")
                        .param("title", "先行通设备宝付对接")
                        .param("summary", "接口文档见附件")
                        .param("subsidiary", "测试子公司")
                        .param("businessLineCode", "BL_TEST")
                        .param("devOwnerUserName", "shihao")
                        .param("qualityOwnerUserName", "zhanghongjun")
                        .param("expectedDate", "2026-12-25")
                        .param("estimatedEffort", "3 人天")
                        .param("etcBusiness", "true")
                        .param("remark", "备注")
                        .principal(creator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(7))
                .andExpect(jsonPath("$.data.requestNo").value("XQ2026120007"))
                .andExpect(jsonPath("$.data.status").value("APPROVING"))
                .andExpect(jsonPath("$.data.summary").value("接口文档见附件"))
                .andExpect(jsonPath("$.data.etcBusiness").value(true))
                .andExpect(jsonPath("$.data.allowedActions[0]").value("WITHDRAW"))
                .andExpect(jsonPath("$.data.attachments[0].downloadUrl").value("/api/intake-requests/7/attachments/9001"))
                .andExpect(jsonPath("$.data.progress.demandStatus").value("待评估"));

        ArgumentCaptor<IntakeRequestForm> form = ArgumentCaptor.forClass(IntakeRequestForm.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MultipartFile>> files = ArgumentCaptor.forClass(List.class);
        verify(service).create(form.capture(), files.capture(), eq("creator"));
        IntakeRequestForm bound = form.getValue();
        assertEquals("研发需求", bound.requirementType());
        assertEquals("先行通设备宝付对接", bound.title());
        assertEquals("接口文档见附件", bound.summary());
        assertEquals("测试子公司", bound.subsidiary());
        assertEquals("BL_TEST", bound.businessLineCode());
        assertEquals("shihao", bound.devOwnerUserName());
        assertEquals("zhanghongjun", bound.qualityOwnerUserName());
        assertEquals(LocalDate.of(2026, 12, 25), bound.expectedDate());
        assertEquals("3 人天", bound.estimatedEffort());
        assertEquals(Boolean.TRUE, bound.etcBusiness());
        assertEquals("备注", bound.remark());
        assertEquals(List.of("接口文档.pdf", "说明.txt"), files.getValue().stream().map(MultipartFile::getOriginalFilename).toList());
    }

    @Test
    void createWithoutOptionalFieldsLeavesThemNull() throws Exception {
        when(service.create(any(), any(), eq("creator"))).thenReturn(detail());
        mvc.perform(multipart(API)
                        .param("requirementType", "数据提取/运维")
                        .param("title", "每天提取对账文件")
                        .param("summary", "每天早上提取")
                        .param("subsidiary", "测试子公司")
                        .param("businessLineCode", "BL_TEST")
                        .param("devOwnerUserName", "shihao")
                        .param("etcBusiness", "FALSE")
                        .principal(creator))
                .andExpect(status().isOk());
        ArgumentCaptor<IntakeRequestForm> form = ArgumentCaptor.forClass(IntakeRequestForm.class);
        verify(service).create(form.capture(), any(), eq("creator"));
        assertNull(form.getValue().expectedDate());
        assertNull(form.getValue().qualityOwnerUserName());
        assertNull(form.getValue().estimatedEffort());
        assertNull(form.getValue().remark());
        assertEquals(Boolean.FALSE, form.getValue().etcBusiness(), "etcBusiness 接 true/false，不分大小写");
    }

    @Test
    void badDateOrEtcValuesGetPlainMessagesWithoutReachingTheService() throws Exception {
        for (String bad : List.of("2026/12/25", "2026-12-25 00:00:00", "2026-13-01", "昨天")) {
            mvc.perform(multipart(API).param("expectedDate", bad).principal(creator))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("预估时间的格式应为 yyyy-MM-dd"));
        }
        mvc.perform(multipart(API).param("etcBusiness", "yes").principal(creator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("是否属 ETC 业务只能填 true 或 false"));
        mvc.perform(multipart(API).param("etcBusiness", "1").principal(creator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("是否属 ETC 业务只能填 true 或 false"));
        verifyNoInteractions(service);
    }

    @Test
    void listBindsScopeStatusTimeRangeAndPaging() throws Exception {
        LocalDateTime from = LocalDateTime.of(2026, 12, 1, 0, 0);
        LocalDateTime to = LocalDateTime.of(2026, 12, 31, 23, 59, 59);
        when(service.page("mine", "APPROVING", from, to, 2, 20, "creator"))
                .thenReturn(new IntakeRequestService.Page(21, List.of(summary())));
        mvc.perform(get(API).principal(creator)
                        .param("scope", "mine").param("status", "APPROVING")
                        .param("from", "2026-12-01T00:00:00").param("to", "2026-12-31T23:59:59")
                        .param("page", "2").param("pageSize", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(21))
                .andExpect(jsonPath("$.data.items[0].id").value(7))
                .andExpect(jsonPath("$.data.items[0].currentNodeName").value("业务负责人"))
                .andExpect(jsonPath("$.data.items[0].devOwnerName").value("石浩"));
        // 待我审批只需要 scope；page、pageSize 默认 1 和 10。
        when(service.page("pending", null, null, null, 1, 10, "approver")).thenReturn(new IntakeRequestService.Page(0, List.of()));
        mvc.perform(get(API).principal(approver).param("scope", "pending"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.items").isArray());
        // 时间格式不对时是 400，不是 500。
        mvc.perform(get(API).principal(creator).param("from", "2026-12-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("from 格式不正确"));
        verify(service, times(2)).page(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), any());
    }

    @Test
    void downloadStreamsTheFileWithAnRfc5987Filename() throws Exception {
        byte[] bytes = "附件内容".getBytes(StandardCharsets.UTF_8);
        AttachmentEntity entity = new AttachmentEntity();
        entity.setId(9001L);
        entity.setFileName("接口文档.pdf");
        entity.setContentType("application/pdf");
        when(service.loadAttachment(7L, 9001L, "creator")).thenReturn(new AttachmentService.AttachmentResource(entity, new ByteArrayResource(bytes)));

        mvc.perform(get(API + "/7/attachments/9001").principal(creator))
                .andExpect(status().isOk())
                .andExpect(content().bytes(bytes))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/pdf"))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, startsWith("attachment")))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("filename*=UTF-8''%E6%8E%A5%E5%8F%A3%E6%96%87%E6%A1%A3.pdf")));

        // 拿不到别的需求单的附件：服务的「不存在」是 400，不是 500。
        when(service.loadAttachment(7L, 9002L, "creator")).thenThrow(new IllegalArgumentException("需求单附件不存在"));
        mvc.perform(get(API + "/7/attachments/9002").principal(creator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("需求单附件不存在"));
    }

    @Test
    void detailWithdrawDecideAndResubmitAreOpenToAnySignedInUserAndDelegateByUserName() throws Exception {
        when(service.detail(7L, "nobody")).thenReturn(detail());
        mvc.perform(get(API + "/7").principal(nobody)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.requestNo").value("XQ2026120007"))
                .andExpect(jsonPath("$.data.rounds[0].roundNo").value(1))
                .andExpect(jsonPath("$.data.rounds[0].decisions[0].action").value("SUBMIT"));
        verify(service).detail(7L, "nobody");

        when(service.withdraw(7L, "nobody")).thenReturn(detail());
        mvc.perform(post(API + "/7/withdraw").principal(nobody)).andExpect(status().isOk());
        verify(service).withdraw(7L, "nobody");

        when(service.decide(7L, "REJECT", "缺字段说明", "nobody")).thenReturn(detail());
        mvc.perform(post(API + "/7/decisions").principal(nobody).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"REJECT\",\"opinion\":\"缺字段说明\"}"))
                .andExpect(status().isOk());
        verify(service).decide(7L, "REJECT", "缺字段说明", "nobody");

        when(service.resubmit(eq(7L), any(), eq(List.of(11L, 12L)), any(), eq("nobody"))).thenReturn(detail());
        mvc.perform(multipart(HttpMethod.PUT, API + "/7/resubmit")
                        .file(new MockMultipartFile("files", "新增.txt", "text/plain", "新附件".getBytes(StandardCharsets.UTF_8)))
                        .param("keepAttachmentIds", "11", "12")
                        .param("requirementType", "研发需求")
                        .param("title", "改后的标题")
                        .param("summary", "改后的简介")
                        .param("subsidiary", "测试子公司")
                        .param("businessLineCode", "BL_TEST")
                        .param("devOwnerUserName", "wangwenlong")
                        .param("expectedDate", "2026-12-26")
                        .principal(nobody))
                .andExpect(status().isOk());
        ArgumentCaptor<IntakeRequestForm> form = ArgumentCaptor.forClass(IntakeRequestForm.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MultipartFile>> files = ArgumentCaptor.forClass(List.class);
        verify(service).resubmit(eq(7L), form.capture(), eq(List.of(11L, 12L)), files.capture(), eq("nobody"));
        assertEquals("改后的标题", form.getValue().title());
        assertEquals("wangwenlong", form.getValue().devOwnerUserName());
        assertEquals(LocalDate.of(2026, 12, 26), form.getValue().expectedDate());
        assertEquals(List.of("新增.txt"), files.getValue().stream().map(MultipartFile::getOriginalFilename).toList());
        verifyNoMoreInteractions(service);
    }

    @Test
    void invalidDecisionBodiesAreRejectedBeforeTheService() throws Exception {
        mvc.perform(post(API + "/7/decisions").principal(approver).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("action 请选择处理动作"));
        mvc.perform(post(API + "/7/decisions").principal(approver).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"MAYBE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("action 处理动作只支持同意或驳回"));
        mvc.perform(post(API + "/7/decisions").principal(approver).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"REJECT\",\"opinion\":\"" + "字".repeat(1001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("opinion 意见最长 1000 个字符"));
        verifyNoInteractions(service);
    }

    @Test
    void serviceRejectionsKeepTheirStatusAndMessage() throws Exception {
        when(service.detail(8L, "nobody")).thenThrow(new AccessDeniedException("无权查看该需求单"));
        mvc.perform(get(API + "/8").principal(nobody)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权查看该需求单"));
        when(service.page("pending", null, null, null, 1, 10, "creator"))
                .thenThrow(new AccessDeniedException("无权查看待我审批"));
        mvc.perform(get(API).principal(creator).param("scope", "pending")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权查看待我审批"));
        when(service.withdraw(8L, "nobody")).thenThrow(new IllegalArgumentException("只有提出人能撤回需求单"));
        mvc.perform(post(API + "/8/withdraw").principal(nobody)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("只有提出人能撤回需求单"));
        when(service.decide(8L, "REJECT", null, "approver")).thenThrow(new IllegalArgumentException("请填写驳回意见"));
        mvc.perform(post(API + "/8/decisions").principal(approver).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"REJECT\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请填写驳回意见"));
        when(service.detail(999999L, "nobody")).thenThrow(new IllegalArgumentException("需求单不存在"));
        mvc.perform(get(API + "/999999").principal(nobody)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("需求单不存在"));
    }

    @Test
    void methodSecurityGatesOwnerOptionsAndCreateByCreatePermissionAndListByEither() throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(MethodSecurity.class, IntakeRequestController.class);
            context.registerBean(IntakeRequestService.class, () -> service);
            context.refresh();
            MockMvc secured = MockMvcBuilders.standaloneSetup(context.getBean(IntakeRequestController.class))
                    .setControllerAdvice(new GlobalExceptionHandler()).build();

            // 提出人：候选、新建、列表都可以。
            when(service.ownerOptions()).thenReturn(List.of(new IntakeUserRef("shihao", "石浩")));
            when(service.create(any(), any(), eq("creator"))).thenReturn(detail());
            when(service.page(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                    org.mockito.ArgumentMatchers.anyInt(), any())).thenReturn(new IntakeRequestService.Page(0, List.of()));
            as(secured, creator, get(API + "/owner-options").principal(creator)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].displayName").value("石浩"));
            as(secured, creator, multipart(API).param("title", "标题").principal(creator)).andExpect(status().isOk());
            as(secured, creator, get(API).principal(creator).param("scope", "mine")).andExpect(status().isOk());

            // 审批人：列表可以，候选与新建 403。
            as(secured, approver, get(API).principal(approver).param("scope", "pending")).andExpect(status().isOk());
            as(secured, approver, get(API + "/owner-options").principal(approver)).andExpect(status().isForbidden());
            as(secured, approver, multipart(API).param("title", "标题").principal(approver)).andExpect(status().isForbidden());

            // 没有权限码的人：三个都 403；其余接口登录即可，交给服务的访问规则。
            as(secured, nobody, get(API).principal(nobody)).andExpect(status().isForbidden());
            as(secured, nobody, get(API + "/owner-options").principal(nobody)).andExpect(status().isForbidden());
            as(secured, nobody, multipart(API).param("title", "标题").principal(nobody)).andExpect(status().isForbidden());
            when(service.detail(7L, "nobody")).thenReturn(detail());
            as(secured, nobody, get(API + "/7").principal(nobody)).andExpect(status().isOk());

            // 被挡住的调用都没有进服务。
            verify(service, times(1)).ownerOptions();
            verify(service, times(1)).create(any(), any(), eq("creator"));
            verify(service, times(2)).page(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                    org.mockito.ArgumentMatchers.anyInt(), any());
            verify(service, times(1)).detail(7L, "nobody");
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
        return Arrays.stream(IntakeRequestController.class.getDeclaredMethods())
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

    private static IntakeRequestDetailResponse detail() {
        return new IntakeRequestDetailResponse(
                7L, "XQ2026120007", "研发需求", "先行通设备宝付对接", "接口文档见附件", "测试子公司", "BL_TEST", "测试业务线",
                "shihao", "石浩", "zhanghongjun", "张红军", LocalDate.of(2026, 12, 25), "3 人天", Boolean.TRUE, "备注",
                "cairui", "蔡锐", "APPROVING", 1, 1, "业务负责人", null, SUBMITTED, SUBMITTED,
                List.of(new AttachmentResponse(9001L, "附件", "接口文档.pdf", "application/pdf",
                        "/api/intake-requests/7/attachments/9001", true, SUBMITTED)),
                List.of(new IntakeRequestRoundResponse(1, 3L, "APPROVING", 1, SUBMITTED, null,
                        List.of(new IntakeRequestNodeResponse(1, "业务负责人", "OR", "FIXED", "APPROVING", SUBMITTED, null,
                                List.of(new IntakeUserRef("zhangsan", "张三")))),
                        List.of(new IntakeRequestDecisionResponse(1L, null, null, "cairui", "蔡锐", "SUBMIT", null, SUBMITTED)))),
                new IntakeRequestProgress("待评估", "研发需求", "先行通设备宝付对接", "shihao", "石浩", "zhanghongjun",
                        "张红军", "16h", "12h", "2026-12-20", "2026-12-23", null),
                List.of("WITHDRAW"));
    }

    private static IntakeRequestSummaryResponse summary() {
        return new IntakeRequestSummaryResponse(
                7L, "XQ2026120007", "研发需求", "先行通设备宝付对接", "测试子公司", "BL_TEST", "测试业务线",
                "shihao", "石浩", "zhanghongjun", "张红军", LocalDate.of(2026, 12, 25), "3 人天", Boolean.TRUE,
                "cairui", "蔡锐", "APPROVING", 1, 1, "业务负责人", null, SUBMITTED, SUBMITTED);
    }

    @Configuration
    @EnableMethodSecurity
    static class MethodSecurity {
    }
}
