package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.service.ops.NotifyPolicyService;
import cn.aslight.workhub.service.ops.PatrolSeverityStandardService;
import cn.aslight.workhub.service.ops.grading.PatrolException;
import cn.aslight.workhub.service.ops.grading.PatrolGradingSettings;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PatrolSeverityStandardControllerTest {
    private static final String PATH = "/api/ops/notify-policy/severity-standard";
    private final PatrolSeverityStandard standard = new PatrolSeverityStandard(1,
            new PatrolSeverityStandard.Content("判定原则", "非任务风险", List.of()));

    @Test
    void literalRouteIsDistinctFromPolicyIdAndConflictsReturn409() throws Exception {
        var service = mock(PatrolSeverityStandardService.class);
        var policies = mock(NotifyPolicyService.class);
        var settings = new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, "DEMO/PROD");
        var mvc = MockMvcBuilders.standaloneSetup(new PatrolSeverityStandardController(service, settings),
                new NotifyPolicyController(policies)).setControllerAdvice(new GlobalExceptionHandler()).build();
        when(service.current()).thenReturn(standard);
        when(service.save(standard, "operator")).thenReturn(new PatrolSeverityStandard(2, standard.content()))
                .thenThrow(PatrolException.conflict("版本冲突"));
        mvc.perform(get(PATH)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.guidance").value("判定原则"))
                .andExpect(jsonPath("$.data.mode").value("LIVE"));
        var body = new tools.jackson.databind.ObjectMapper().writeValueAsString(standard);
        var auth = new TestingAuthenticationToken("operator", "");
        mvc.perform(put(PATH).principal(auth).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(2));
        mvc.perform(put(PATH).principal(auth).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("版本冲突"));
        verifyNoInteractions(policies);
    }

    @Test
    void onlyExistingPolicyEditorsCanPublish() {
        try (var context = new AnnotationConfigApplicationContext(SecurityConfig.class)) {
            var controller = context.getBean(PatrolSeverityStandardController.class);
            var service = context.getBean(PatrolSeverityStandardService.class);
            when(service.current()).thenReturn(standard);
            when(service.save(standard, "operator")).thenReturn(standard);
            for (String code : List.of("agent:notify-policy:view", "agent:signal-incident:view", "demand:ticket:view",
                    "ops:system-alert:view", "ops:system-alert:update", "ops:system-alert:manage")) {
                var auth = new TestingAuthenticationToken("operator", "", code);
                SecurityContextHolder.getContext().setAuthentication(auth);
                assertEquals("OFF", controller.current().data().mode());
                if (code.endsWith(":view")) {
                    assertThrows(AccessDeniedException.class, () -> controller.update(standard, auth));
                } else {
                    assertDoesNotThrow(() -> controller.update(standard, auth));
                }
            }
            var other = new TestingAuthenticationToken("operator", "", "other:view");
            SecurityContextHolder.getContext().setAuthentication(other);
            assertThrows(AccessDeniedException.class, controller::current);
            assertThrows(AccessDeniedException.class, () -> controller.update(standard, other));
            verify(context.getBean(PatrolSeverityStandardService.class), times(2)).save(standard, "operator");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Configuration
    @EnableMethodSecurity
    static class SecurityConfig {
        @Bean PatrolSeverityStandardService standards() { return mock(PatrolSeverityStandardService.class); }
        @Bean PatrolSeverityStandardController controller(PatrolSeverityStandardService standards) {
            return new PatrolSeverityStandardController(standards,
                    new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, ""));
        }
    }
}
