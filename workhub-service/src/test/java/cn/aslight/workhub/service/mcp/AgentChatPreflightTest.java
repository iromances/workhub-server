package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentToolContext;
import cn.aslight.workhub.service.agent.PlatformAgentToolPolicy;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentChatPreflightTest {
    @Test void explicitDatabaseRefusalStopsBeforeAnyOtherBusinessAction() {
        var policy = mock(PlatformAgentToolPolicy.class);
        var databases = mock(AgentDatabaseGateway.class);
        var resources = mock(McpResourceService.class);
        var access = mock(AgentAccessService.class);
        var context = new AgentToolContext("run", "agent", "owner", null, null);
        var checks = new AgentChatPreflight(policy, databases, resources, access, new ObjectMapper(), mock(McpRuntimeService.class));
        when(resources.catalog()).thenReturn(new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()));
        when(policy.restrictedFor("agent", "owner")).thenReturn(Optional.of(Set.of(
                "search_business_logs", "run_readonly_query", "update_schedule", "send_wecom_robot_markdown")));
        String reason = checks.check(context, "> targetKey=example\n查日志，必须查库 targetKey=real，建立持续监控，发送企微通知");
        assertTrue(reason.contains("业务数据查询未通过访问校验"));
        assertFalse(reason.contains("real"));
        verify(databases).availableCount(eq(context), any(), eq("real"));
        verifyNoMoreInteractions(databases);
        verify(access).requireRunAuthorization(context);
        verifyNoMoreInteractions(access);
    }

    @Test void missingScheduleToolStopsBeforeModelEvenWithManagementRights() {
        var runtime = mock(McpRuntimeService.class);
        var registry = mock(cn.aslight.workhub.mcp.tool.McpToolRegistry.class);
        when(runtime.registry()).thenReturn(registry);
        var context = new AgentToolContext("run", "agent", "owner", null, null);
        var access = mock(AgentAccessService.class);
        var checks = new AgentChatPreflight(mock(PlatformAgentToolPolicy.class), null, null, access, new ObjectMapper(), runtime);
        String text = "请帮我建立持续监控，监控合成样本 A 的状态，有问题通知我。";
        assertTrue(checks.check(context, text).contains("工具暂不可用"));
        verify(access).requireScheduleAccess(context);
        when(registry.contains("update_schedule")).thenReturn(true);
        assertNull(checks.check(context, text));
        verify(registry, times(2)).contains("update_schedule");
        verifyNoMoreInteractions(registry);
    }

    @Test void optionalRequiresIndependentExplicitRead() {
        assertEquals(Set.of("search_business_logs"),
                AgentChatPreflight.remainingReads("请查日志，可选：查库", "run_readonly_query"));
        assertTrue(AgentChatPreflight.remainingReads("查库，可选：查库", "run_readonly_query").isEmpty());
        assertTrue(AgentChatPreflight.remainingReads("建立持续监控，可选：查库", "run_readonly_query").isEmpty());
        assertEquals(Set.of("run_business_monitor"), AgentChatPreflight.required("运行监测"));
        assertEquals(Set.of("run_business_monitor"), AgentChatPreflight.required("请帮我运行一次业务监测"));
        assertEquals(Set.of("update_schedule"), AgentChatPreflight.required("请建立持续监控"));
    }

    @Test void requestsAreDistinctFromQuotesAndProhibitions() {
        assertEquals(Set.of("run_readonly_query","search_business_logs","update_schedule"),
                AgentChatPreflight.required("请先查询数据库，再查日志。帮我建立个持续的监控"));
        assertTrue(AgentChatPreflight.required("不要查库\n> 查询业务数据\n你能查数据库吗？\n示例 SQL: SELECT 1").isEmpty());
    }
}
