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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WecomApprovalControllerTest {
    private static final String API = "/api/intake/wecom-approvals/";
    private final WecomApprovalService service = mock(WecomApprovalService.class);
    private final WecomApprovalSyncService syncService = mock(WecomApprovalSyncService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new WecomApprovalController(service, syncService)).build();
    private final UsernamePasswordAuthenticationToken operator = new UsernamePasswordAuthenticationToken("operator", null);

    @Test
    void usesExistingCreatePermissionAndAuthenticatedAccount() throws Exception {
        assertEquals("hasAuthority('intake:record:create')",
                WecomApprovalController.class.getAnnotation(PreAuthorize.class).value());
        when(service.search(any(), eq("operator"))).thenReturn(new WecomApproval.Page(List.of(), null));
        mvc.perform(post(API + "search").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isArray());
        verify(service).search(new WecomApproval.Search(null, null, null, null), "operator");
        mvc.perform(post(API + "preview").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalCode\":\"000001\"}"))
                .andExpect(status().isOk());
        verify(service).preview("000001", "operator");
        var selection = new WecomApproval.Import("000001", "a".repeat(64), "BL_TEST", "owner", "SDD", null);
        mvc.perform(post(API + "import").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content(new tools.jackson.databind.ObjectMapper().writeValueAsBytes(selection)))
                .andExpect(status().isOk());
        verify(service).importApproval(selection, "operator");
    }

    @Test
    void distinguishesExplicitImportFiltersFromLegacyRequests() throws Exception {
        when(service.search(any(), eq("operator"))).thenReturn(new WecomApproval.Page(List.of(), "more"));
        for (boolean imported : List.of(false, true)) {
            mvc.perform(post(API + "search").principal(operator).contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"templateType":"DEVELOPMENT","startTime":100,"endTime":200,
                                     "cursor":"page","alreadyImported":%s}
                                    """.formatted(imported)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.nextCursor").value("more"));
            verify(service).search(new WecomApproval.Search("DEVELOPMENT", 100L, 200L, "page", imported), "operator");
        }
    }

    @Test
    void readOnlyAccountCannotAccessAnyApprovalOperation() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(MethodSecurity.class, WecomApprovalController.class);
            context.registerBean(WecomApprovalService.class, () -> service);
            context.registerBean(WecomApprovalSyncService.class, () -> syncService);
            context.refresh();
            var controller = context.getBean(WecomApprovalController.class);
            var auth = new TestingAuthenticationToken("operator", "test", "intake:record:view");
            SecurityContextHolder.getContext().setAuthentication(auth);
            assertThrows(AccessDeniedException.class, () -> controller.search(null, auth));
            assertThrows(AccessDeniedException.class, () -> controller.sync(auth));
            assertThrows(AccessDeniedException.class, () -> controller.preview(null, auth));
            assertThrows(AccessDeniedException.class, () -> controller.importApproval(null, auth));
            verifyNoInteractions(service, syncService);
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
        verify(service).search(new WecomApproval.Search(null, null, null, null, null, "Zhang.San@x", true), "operator");
        mvc.perform(post(API + "search").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approverUserid\":\"张三\"}"))
                .andExpect(status().isBadRequest());
        verifyNoMoreInteractions(service);
    }

    @Test
    void syncDelegatesToSyncServiceWithTheAuthenticatedAccount() throws Exception {
        when(syncService.runManual("operator")).thenReturn(new WecomApproval.SyncResult(true,
                "同步正在进行中，请稍后刷新列表", 1_800_000_000L, 0, 0, 0, false, 1_790_000_000L));
        mvc.perform(post(API + "sync").principal(operator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipped").value(true))
                .andExpect(jsonPath("$.data.message").value("同步正在进行中，请稍后刷新列表"))
                .andExpect(jsonPath("$.data.finishedAt").value(1_800_000_000))
                .andExpect(jsonPath("$.data.historyComplete").value(false));
        verify(syncService).runManual("operator");
        verifyNoInteractions(service);
    }

    @Test
    void rejectsMissingAssignmentAndInvalidNumberBeforeCallingService() throws Exception {
        mvc.perform(post(API + "import").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalCode\":\"001\",\"fingerprint\":\"" + "a".repeat(64) + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(API + "preview").principal(operator).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalCode\":\"abc\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
