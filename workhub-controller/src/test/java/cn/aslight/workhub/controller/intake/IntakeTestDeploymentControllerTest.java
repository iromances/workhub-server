package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import cn.aslight.workhub.service.intake.IntakeTestDeploymentService;
import cn.aslight.workhub.service.intake.IntakeZentaoReceiptService;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class IntakeTestDeploymentControllerTest {
    private static final String ROOT = "/api/intake/77/test-deployments";
    private final IntakeTestDeploymentService deployments = mock(IntakeTestDeploymentService.class);
    private final IntakeZentaoReceiptService receipts = mock(IntakeZentaoReceiptService.class);
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private MockMvc mvc;

    @Configuration
    @EnableMethodSecurity
    static class Security {}

    @BeforeEach void start() {
        context.register(Security.class, IntakeTestDeploymentController.class);
        context.registerBean(IntakeTestDeploymentService.class, () -> deployments);
        context.registerBean(IntakeZentaoReceiptService.class, () -> receipts);
        context.refresh();
        mvc = MockMvcBuilders.standaloneSetup(context.getBean(IntakeTestDeploymentController.class))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach void close() {
        SecurityContextHolder.clearContext();
        context.close();
    }

    private UsernamePasswordAuthenticationToken actor(String permission) {
        var authentication = new UsernamePasswordAuthenticationToken("tested-user", null,
                List.of(new SimpleGrantedAuthority(permission)));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        return authentication;
    }

    @Test void detailMayReadButCannotDeployApproveHealthOrResolveReceipts() throws Exception {
        var user = actor("intake:record:detail");
        when(deployments.board(77L)).thenReturn(new Board("cycle","EMPTY",0,List.of()));
        mvc.perform(get(ROOT+"/board").principal(user)).andExpect(status().isOk()).andExpect(jsonPath("$.data.readyCount").value(0));
        for (String endpoint : List.of("", "/catalog", "/bindings", "/zentao-receipt"))
            mvc.perform(get(ROOT+endpoint).principal(user)).andExpect(status().isOk());
        verify(deployments).history(77L,1);
        clearInvocations(deployments,receipts);
        for (String endpoint : List.of("", "/batch", "/job/health", "/zentao-receipt")) {
            String body = endpoint.equals("/zentao-receipt") ? "{\"confirmedAbsent\":true}" : "{}";
            mvc.perform(post(ROOT+endpoint).principal(user).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(deployments,receipts);
    }

    @Test void legacyAndMultiRequestsResolveTheSameServerActor() throws Exception {
        var user = actor("intake:stage:operate");
        mvc.perform(post(ROOT).principal(user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"bindingId\":\"app\",\"intakeIds\":[77]}")).andExpect(status().isOk());
        verify(deployments).submit(77L,new Request("app",List.of(77L),null),"tested-user");
        mvc.perform(post(ROOT+"/batch").principal(user).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"deployments":[{"bindingId":"app","intakeIds":[77]},{"bindingId":"pay","intakeIds":[77,82],
                        "sourceBranch":"fix/payment","mergeBranch":"test/pay","publicBranches":{"CORE":"feature/shared"}}]}
                        """)).andExpect(status().isOk());
        verify(deployments).submitBatch(eq(77L),argThat(rows -> rows.size()==2 && !rows.getFirst().retryOriginal()
                && rows.getLast().mergeBranch().equals("test/pay")),eq("tested-user"));
        mvc.perform(post(ROOT+"/job/health").principal(user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"checked\"}")).andExpect(status().isOk());
        verify(deployments).confirmHealth(77L,"job",new HealthRequest("checked"),"tested-user");
        mvc.perform(post(ROOT+"/zentao-receipt").principal(user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"attemptId\":\"before\",\"taskNo\":\"88\",\"confirmedAbsent\":false,\"note\":\"checked\"}"))
                .andExpect(status().isOk());
        verify(receipts).reconcile(77L,new Reconciliation("before","88",false,"checked"),"tested-user");
    }
}
