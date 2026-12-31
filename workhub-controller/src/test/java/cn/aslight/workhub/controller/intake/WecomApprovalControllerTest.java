package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.service.intake.WecomApprovalService;
import cn.aslight.workhub.service.intake.WecomApprovalSyncService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** REQ-d4ba7da5：查询与预览登录即可，按调用人有没有需求录入权限传给服务；立即同步与收录仍要求录入权限。 */
class WecomApprovalControllerTest {
    private static final String API = "/api/intake/wecom-approvals/";
    private final WecomApprovalService service = mock(WecomApprovalService.class);
    private final WecomApprovalSyncService syncService = mock(WecomApprovalSyncService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new WecomApprovalController(service, syncService)).build();
    /** 没有任何权限码的登录人：只能看自己是审批人的单。 */
    private final UsernamePasswordAuthenticationToken operator = new UsernamePasswordAuthenticationToken("operator", null);
    /** 有需求录入权限的登录人。 */
    private final UsernamePasswordAuthenticationToken creator = new UsernamePasswordAuthenticationToken("creator", null,
            List.of(new SimpleGrantedAuthority("intake:record:create")));

    @Test
    void attachmentIsAuthenticatedBinaryWithSafeDispositionAndNoCaching() throws Exception {
        byte[] bytes = {1, 2, 3};
        var request = new WecomApproval.AttachmentLookup("001", "f".repeat(64), 1);
        when(service.attachment(request, "operator", false)).thenReturn(
                new cn.aslight.workhub.service.intake.WecomApprovalClient.Download("设计说明.pdf", "application/pdf", bytes));
        String body = """
                {"approvalCode":"001","fingerprint":"%s","position":%d}
                """;
        var response = mvc.perform(post(API + "attachment").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content(body.formatted(request.fingerprint(), 1)))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals("application/pdf", response.getContentType());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        var disposition = org.springframework.http.ContentDisposition.parse(response.getHeader("Content-Disposition"));
        assertEquals("attachment", disposition.getType());
        assertEquals("设计说明.pdf", disposition.getFilename());
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, response.getContentAsByteArray());
        mvc.perform(post(API + "attachment").principal(creator).contentType(MediaType.APPLICATION_JSON)
                        .content(body.formatted(request.fingerprint(), 0))).andExpect(status().isBadRequest());
        mvc.perform(post(API + "attachment").principal(creator).contentType(MediaType.APPLICATION_JSON)
                        .content(body.formatted("invalid", 1))).andExpect(status().isBadRequest());
        verify(service, times(1)).attachment(any(), any(), anyBoolean());
    }

    @Test
    void pdfFirstPageUsesTheSameAuthenticatedRouteAndNoCacheHeaders() throws Exception {
        var request = new WecomApproval.AttachmentLookup("001", "f".repeat(64), 1, true);
        byte[] bytes = {1, 2, 3};
        when(service.attachment(request, "operator", false)).thenReturn(
                new cn.aslight.workhub.service.intake.WecomApprovalClient.Download("首页.png", "image/png", bytes));
        var response = mvc.perform(post(API + "attachment").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content(new tools.jackson.databind.ObjectMapper().writeValueAsBytes(request)))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals("image/png", response.getContentType());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, response.getContentAsByteArray());
        verify(service).attachment(request, "operator", false);
    }

    @Test
    void searchAndPreviewPassWhetherTheCallerCanCreate() throws Exception {
        // 类级不再要求录入权限；录入权限只挂在立即同步与收录上。
        assertNull(WecomApprovalController.class.getAnnotation(PreAuthorize.class));
        assertEquals("hasAuthority('intake:record:create')",
                WecomApprovalController.class.getMethod("sync", org.springframework.security.core.Authentication.class)
                        .getAnnotation(PreAuthorize.class).value());
        assertEquals("hasAuthority('intake:record:create')",
                WecomApprovalController.class.getMethod("importApproval", WecomApproval.Import.class,
                        org.springframework.security.core.Authentication.class).getAnnotation(PreAuthorize.class).value());

        when(service.search(any(), eq("creator"), eq(true))).thenReturn(new WecomApproval.Page(List.of(), null));
        mvc.perform(post(API + "search").principal(creator).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.restricted").value(false));
        verify(service).search(new WecomApproval.Search(null, null, null, null), "creator", true);
        mvc.perform(post(API + "preview").principal(creator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalCode\":\"000001\"}"))
                .andExpect(status().isOk());
        verify(service).preview("000001", "creator", true);

        mvc.perform(post(API + "search").principal(operator).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());
        verify(service).search(new WecomApproval.Search(null, null, null, null), "operator", false);
        mvc.perform(post(API + "preview").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalCode\":\"000002\"}"))
                .andExpect(status().isOk());
        verify(service).preview("000002", "operator", false);

        var selection = new WecomApproval.Import("000001", "a".repeat(64), "BL_TEST", "owner", "SDD", null);
        mvc.perform(post(API + "import").principal(creator).contentType(MediaType.APPLICATION_JSON)
                        .content(new tools.jackson.databind.ObjectMapper().writeValueAsBytes(selection)))
                .andExpect(status().isOk());
        verify(service).importApproval(selection, "creator");
    }

    @Test
    void restrictedPageIsReturnedAsIs() throws Exception {
        when(service.search(any(), eq("operator"), eq(false))).thenReturn(
                new WecomApproval.Page(List.of(), null, List.of(), null, null, true));
        mvc.perform(post(API + "search").principal(operator).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.restricted").value(true))
                .andExpect(jsonPath("$.data.approvers").isArray());
    }

    @Test
    void distinguishesExplicitImportFiltersFromLegacyRequests() throws Exception {
        when(service.search(any(), eq("creator"), eq(true))).thenReturn(new WecomApproval.Page(List.of(), "more"));
        for (boolean imported : List.of(false, true)) {
            mvc.perform(post(API + "search").principal(creator).contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"templateType":"DEVELOPMENT","startTime":100,"endTime":200,
                                     "cursor":"page","alreadyImported":%s}
                                    """.formatted(imported)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.nextCursor").value("more"));
            verify(service).search(new WecomApproval.Search("DEVELOPMENT", 100L, 200L, "page", imported), "creator", true);
        }
    }

    @Test
    void accountWithoutCreatePermissionCanSearchAndPreviewButNotSyncOrImport() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(MethodSecurity.class, WecomApprovalController.class);
            context.registerBean(WecomApprovalService.class, () -> service);
            context.registerBean(WecomApprovalSyncService.class, () -> syncService);
            context.refresh();
            var controller = context.getBean(WecomApprovalController.class);
            var auth = new TestingAuthenticationToken("operator", "test", "intake:record:view");
            SecurityContextHolder.getContext().setAuthentication(auth);
            // 查询与预览放行，由服务按「只能看自己的单」限制。
            var lookup = new WecomApproval.Lookup("000001");
            controller.search(null, auth);
            controller.preview(lookup, auth);
            verify(service).search(null, "operator", false);
            verify(service).preview("000001", "operator", false);
            assertThrows(AccessDeniedException.class, () -> controller.sync(auth));
            assertThrows(AccessDeniedException.class, () -> controller.importApproval(null, auth));
            verifyNoMoreInteractions(service);
            verifyNoInteractions(syncService);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Configuration
    @EnableMethodSecurity
    static class MethodSecurity {
    }

    @Test
    void mapsApproverFiltersAndRejectsInvalidAccountBeforeCallingService() throws Exception {
        mvc.perform(post(API + "search").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mineOnly\":true,\"approverUserid\":\"Zhang.San@x\"}"))
                .andExpect(status().isOk());
        verify(service).search(new WecomApproval.Search(null, null, null, null, null, "Zhang.San@x", true), "operator", false);
        mvc.perform(post(API + "search").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approverUserid\":\"张三\"}"))
                .andExpect(status().isBadRequest());
        verifyNoMoreInteractions(service);
    }

    @Test
    void syncDelegatesToSyncServiceWithTheAuthenticatedAccount() throws Exception {
        when(syncService.runManual("creator")).thenReturn(new WecomApproval.SyncResult(true,
                "同步正在进行中，请稍后刷新列表", 1_800_000_000L, 0, 0, 0, false, 1_790_000_000L));
        mvc.perform(post(API + "sync").principal(creator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipped").value(true))
                .andExpect(jsonPath("$.data.message").value("同步正在进行中，请稍后刷新列表"))
                .andExpect(jsonPath("$.data.finishedAt").value(1_800_000_000))
                .andExpect(jsonPath("$.data.historyComplete").value(false));
        verify(syncService).runManual("creator");
        verifyNoInteractions(service);
    }

    @Test
    void rejectsMissingAssignmentAndInvalidNumberBeforeCallingService() throws Exception {
        mvc.perform(post(API + "import").principal(creator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalCode\":\"001\",\"fingerprint\":\"" + "a".repeat(64) + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(API + "preview").principal(creator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalCode\":\"abc\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
