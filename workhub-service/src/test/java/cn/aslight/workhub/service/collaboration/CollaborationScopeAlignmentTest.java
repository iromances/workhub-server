package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.collaboration.Collaboration.Attempt;
import cn.aslight.workhub.model.collaboration.Collaboration.Item;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentReportService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-33693caf T-03：协作平台成员校验与巡检派发入队对员工业务范围的判定与 allowsScope 同口径——
 * 空范围（未限定）的员工按不限范围放行，有明确范围的员工仍须包含目标范围（AC-07）。
 * 存储层与授权协作对象用 mock 代替：入队方法在范围判定之后才起轮次，测试用一个探针异常标示已通过范围判定。
 * 真实 MySQL 上的链路由协作平台既有的集成测试覆盖（需专用合成库）。
 */
class CollaborationScopeAlignmentTest {
    private static final LocalDateTime T = LocalDateTime.of(2026, 12, 22, 1, 0);
    private final AgentScope scope = new AgentScope("BL000001", "TEST");
    private final AgentScope other = new AgentScope("BL000002", "PROD");
    private final ObjectMapper json = new ObjectMapper();
    private final AgentAccessService access = mock(AgentAccessService.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final CollaborationStore store = mock(CollaborationStore.class);
    private final CollaborationCommands cmd = new CollaborationCommands(store,
            new CollaborationSwitches(true, true, true, true, true), json, mock(org.springframework.transaction.PlatformTransactionManager.class),
            java.time.Clock.fixed(Instant.parse("2026-12-22T01:00:00Z"), ZoneOffset.UTC));
    private final CollaborationAccess acl = new CollaborationAccess(access, agents, cmd);

    private AgentDefinitionEntity agent(String id, String owner, List<AgentScope> scopes, boolean enabled) {
        var config = new AgentConfiguration(id, "demo", 1L, "demo", scopes, null);
        return new AgentDefinitionEntity(id, id, cmd.encode(config), enabled, owner, 1, T, T);
    }

    // ---- CollaborationAccess.member ----

    @Test
    void unrestrictedAgentPassesTheMemberCheckAndTheScopeIsStillValidated() {
        var free = agent("free", "owner", List.of(), true);
        when(agents.findAgent("free")).thenReturn(free);
        when(access.actor("owner")).thenReturn(new AgentAccessService.Actor("owner", Set.of("agent:view")));

        assertSame(free, acl.member("free", scope));
        assertSame(free, acl.member("free", other));
        // 放行之后仍校验目标范围本身有效（业务线启用、环境已配置），与有明确范围的员工一致
        verify(access).validateScopes(List.of(scope));
        verify(access).validateScopes(List.of(other));
    }

    @Test
    void restrictedAgentPassesOnlyWithinItsScopes() {
        when(agents.findAgent("inside")).thenReturn(agent("inside", "owner", List.of(scope), true));
        when(agents.findAgent("outside")).thenReturn(agent("outside", "owner", List.of(other), true));
        when(access.actor("owner")).thenReturn(new AgentAccessService.Actor("owner", Set.of("agent:view")));

        acl.member("inside", scope);
        var rejected = assertThrows(CollaborationRules.Rejected.class, () -> acl.member("outside", scope));
        assertEquals(403, rejected.status, "不在授权范围内的员工仍按原口径拒绝");
        assertEquals("未获得此协作动作授权", rejected.getMessage());
        verify(access, times(1)).validateScopes(List.of(scope));
    }

    @Test
    void disabledOrMissingAgentIsStillDenied() {
        when(agents.findAgent("disabled")).thenReturn(agent("disabled", "owner", List.of(), false));
        assertEquals(403, assertThrows(CollaborationRules.Rejected.class, () -> acl.member("disabled", scope)).status);
        assertEquals(403, assertThrows(CollaborationRules.Rejected.class, () -> acl.member("missing", scope)).status);
        verifyNoInteractions(access);
    }

    // ---- PatrolExecution.enqueue ----

    private Item item() {
        return new Item("item-1", "team-1", null, null, "INSPECTION", "BL000001", "TEST", T.minusHours(1), T, "[]", "核对账务",
                "NORMAL", "agent-a", null, "ACTIVE", "PENDING", T.plusHours(1), T.plusHours(1), null, "att-1", null, null,
                0, 1L, "owner", T.minusHours(1), T, null, false);
    }

    private Attempt attempt() {
        return new Attempt("att-1", "item-1", 1, "INSPECTION", "agent-a", "owner", null, "QUEUED", "首次", T.plusHours(1),
                null, null, null, T.minusHours(1), T);
    }

    /** 派发执行：存储层、授权协作对象与对话服务都是 mock；对话服务在范围判定之后才被调用，这里让它抛探针异常。 */
    private PatrolExecution execution(List<AgentScope> agentScopes, AgentConversationService turns) {
        when(agents.lockAgent("agent-a")).thenReturn(agent("agent-a", "owner", agentScopes, true));
        when(store.attempt("att-1", false)).thenReturn(attempt());
        when(store.attempt("att-1", true)).thenReturn(attempt());
        when(store.item("item-1", false)).thenReturn(item());
        when(store.item("item-1", true)).thenReturn(item());
        when(turns.startPatrolTurn(anyString(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenThrow(new IllegalStateException("probe: passed the scope gate"));
        return new PatrolExecution(cmd, mock(CollaborationAccess.class), agents, turns, mock(AgentReportService.class),
                mock(PatrolPlans.class), mock(PatrolEvidence.class));
    }

    @Test
    void unrestrictedAgentAndInScopeAgentPassTheDispatchGate() {
        var free = execution(List.of(), mock(AgentConversationService.class));
        assertEquals("probe: passed the scope gate",
                assertThrows(IllegalStateException.class, () -> free.enqueue(attempt())).getMessage());

        var inside = execution(List.of(scope), mock(AgentConversationService.class));
        assertEquals("probe: passed the scope gate",
                assertThrows(IllegalStateException.class, () -> inside.enqueue(attempt())).getMessage());
    }

    @Test
    void restrictedAgentOutsideItsScopeIsRejectedBeforeAnyTurnStarts() {
        var turns = mock(AgentConversationService.class);
        var outside = execution(List.of(other), turns);

        var rejected = assertThrows(CollaborationRules.Rejected.class, () -> outside.enqueue(attempt()));
        assertEquals(403, rejected.status);
        assertEquals("未获得此协作动作授权", rejected.getMessage());
        verifyNoInteractions(turns);
    }
}
