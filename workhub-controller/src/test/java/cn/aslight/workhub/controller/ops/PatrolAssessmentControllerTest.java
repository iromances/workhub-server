package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.service.ops.grading.PatrolAction;
import cn.aslight.workhub.service.ops.grading.PatrolException;
import cn.aslight.workhub.service.ops.grading.PatrolHandlingService;
import cn.aslight.workhub.service.ops.grading.PatrolQueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** HTTP 边界契约。角色、行锁与重放由服务层隔离数据库用例覆盖。 */
class PatrolAssessmentControllerTest {
    private static final String ROOT = "/api/ops/patrol-assessments";
    private static final String REQUEST = """
            {"action":"ACK","requestId":"request-1","expectedVersion":4,
             "nextAction":"核实写入速率","nextUpdateAt":"2026-12-19T02:10:00Z"}
            """;
    private final TestingAuthenticationToken user = new TestingAuthenticationToken("primary", null);
    private final PatrolQueryService queries = mock(PatrolQueryService.class);
    private final PatrolHandlingService actions = mock(PatrolHandlingService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new PatrolAssessmentController(queries, actions))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void listBindsSignalIdsAndQueueFiltersWithoutInferringAnEnvironment() throws Exception {
        mvc.perform(get(ROOT).principal(user).param("businessLineCode", "BL000012")
                        .param("mine", "true").param("lane", "DUE_SOON").param("incidentIds", "7,9"))
                .andExpect(status().isOk());
        verify(queries).page(new PatrolQueryService.Query("BL000012", null, null, null, null, true, false,
                false, null, null, 1, 20, "DUE_SOON", List.of(7L, 9L)), "primary");
        verifyNoInteractions(actions);
    }

    @Test
    void ticketLevelsUseTheAuthenticatedViewerAndBatchIds() throws Exception {
        mvc.perform(get(ROOT + "/ticket-severities").principal(user).param("ticketIds", "4,8"))
                .andExpect(status().isOk());
        verify(queries).ticketSeverities(List.of(4L, 8L), "primary");
        verifyNoInteractions(actions);
    }

    @Test
    void acknowledgementUsesPrincipalAndRespondsWithOnlyTheUpdatedReferences() throws Exception {
        var a = new PatrolAssessment();
        a.id = 2L;
        a.ticketId = 9L;
        a.version = 5L;
        a.handlingStatus = PatrolAssessment.Status.PROCESSING;
        a.evidenceRefs = List.of("hidden");
        when(actions.execute(eq(2L), any(), eq("primary"))).thenReturn(a);
        mvc.perform(post(ROOT + "/2/actions").principal(user).contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(2))
                .andExpect(jsonPath("$.data.version").value(5)).andExpect(jsonPath("$.data.ticketId").value(9))
                .andExpect(jsonPath("$.data.handlingStatus").value("PROCESSING"))
                .andExpect(jsonPath("$.data.evidenceRefs").doesNotExist());
        var command = ArgumentCaptor.forClass(PatrolAction.class);
        verify(actions).execute(eq(2L), command.capture(), eq("primary"));
        assertEquals(PatrolAction.Code.ACK, command.getValue().action());
        assertEquals("request-1", command.getValue().requestId());
        assertEquals(4, command.getValue().expectedVersion());
    }

    @Test
    void cannotSubmitActorOrOverrideGradingAsPartOfAck() throws Exception {
        for (String input : List.of("{", REQUEST.replace("\"action\"", "\"actor\":\"other\",\"action\""),
                REQUEST.replace("\"action\"", "\"severity\":\"P3\",\"action\""),
                REQUEST.replace(":4,", ":4.2,"))) {
            mvc.perform(post(ROOT + "/2/actions").principal(user).contentType(MediaType.APPLICATION_JSON).content(input))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(actions);
    }

    @Test
    void hiddenResourcesForbiddenActionsAndStaleVersionsAreDistinct() throws Exception {
        when(queries.detail(12L, 6L, "primary")).thenThrow(PatrolException.missing());
        mvc.perform(get(ROOT + "/12").principal(user).param("beforeVersion", "6")).andExpect(status().isNotFound());
        when(queries.preview(any(), eq("primary"))).thenThrow(new AccessDeniedException("无试算权限"));
        mvc.perform(post(ROOT + "/preview").principal(user).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        when(actions.execute(eq(2L), any(), eq("primary"))).thenThrow(PatrolException.conflict("版本已变化"));
        mvc.perform(post(ROOT + "/2/actions").principal(user).contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("版本已变化"));
    }
}
