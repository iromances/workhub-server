package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.controller.system.UserManagementController;
import cn.aslight.workhub.controller.ticket.IterationTicketController;
import cn.aslight.workhub.controller.ticket.TicketDashboardController;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authorization.method.PreAuthorizeAuthorizationManager;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 用 Spring 的方法鉴权器验证巡检菜单组合，不依赖前端是否隐藏入口。 */
class PatrolReaderAccessTest {
    private final PreAuthorizeAuthorizationManager access = new PreAuthorizeAuthorizationManager();
    private final TestingAuthenticationToken reader = new TestingAuthenticationToken("reader", null,
            "dashboard:view", "agent-team:view", "agent:view", "agent:org:view", "ops:view",
            "agent:oncall:view", "agent:notify-policy:view", "agent:signal-incident:view",
            "agent:signal-config:view", "agent:patrol-center:view", "intake:view", "demand:ticket:view");

    @Test
    void patrolReaderCanFollowAnIncidentToATicketWithoutMonitorOrWriteAccess() {
        check(reader, true, OncallRosterController.class, "list", "options");
        check(reader, true, NotifyPolicyController.class, "list");
        check(reader, true, SignalIncidentController.class, "incidents", "incident", "batches", "tasks");
        check(reader, true, SignalConfigController.class, "list", "options");
        check(reader, true, SignalSourceController.class, "list", "stats");
        check(reader, true, TicketDashboardController.class, "overview", "trend");
        check(reader, true, IterationTicketController.class, "list", "detail", "options", "dashboardOptions");

        check(reader, false, OpsMonitorController.class, "list", "xxlJobDashboard", "mqDashboard");
        check(reader, false, AccountingMonitorController.class, "dashboard", "configs");
        check(reader, false, SystemAlertController.class, "dashboard", "listRules");
        check(reader, false, SignalIncidentController.class, "resolve", "dismiss", "feedback");
        check(reader, false, SignalConfigController.class, "create", "update", "delete");
        check(reader, false, IterationTicketController.class, "create", "update", "transition", "acknowledge");
    }

    @Test
    void onlyAccountReadersCanViewLinkedProfilesAndViewingDoesNotGrantSync() {
        check(reader, false, UserManagementController.class, "wecomProfiles", "wecomSync");
        var viewer = new TestingAuthenticationToken("viewer", null, "system:user:view");
        check(viewer, true, UserManagementController.class, "wecomProfiles");
        check(viewer, false, UserManagementController.class, "wecomSync");
        check(new TestingAuthenticationToken("manager", null, "system:user:manage"),
                true, UserManagementController.class, "wecomProfiles");
    }

    private void check(TestingAuthenticationToken user, boolean granted, Class<?> controller, String... names) {
        var target = mock(controller);
        var methods = Arrays.stream(controller.getDeclaredMethods())
                .filter(method -> List.of(names).contains(method.getName())).toList();
        assertEquals(names.length, methods.size(), controller.getName());
        for (var method : methods) {
            var call = mock(MethodInvocation.class);
            when(call.getThis()).thenReturn(target);
            when(call.getMethod()).thenReturn(method);
            when(call.getArguments()).thenReturn(new Object[method.getParameterCount()]);
            var result = access.authorize(() -> user, call);
            assertNotNull(result, method::toString);
            assertEquals(granted, result.isGranted(), method::toString);
        }
    }
}
