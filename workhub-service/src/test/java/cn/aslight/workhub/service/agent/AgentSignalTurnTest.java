package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 平台自己起的受范围轮次（REQ-8537152e，T-07）：信号核实以员工的归属人为发起人，范围限定在事件所在的业务线与环境，
 * 按归属关系准入；同一班次的批次续接同一个值班会话，换班后进入新会话。
 */
class AgentSignalTurnTest extends AgentOrgTestBase {
    private static final String REF = "SIGNAL:BL000012:PROD:20806:1";

    private long signalConversations() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation WHERE source = 'SIGNAL'", Long.class);
    }

    @Test
    void aSignalTurnIsAdmittedForTheOwnersEmployeeInsideItsAuthorizedScope() {
        var worker = agent("保费巡检员", "alice", List.of(test, prod));

        var turn = conversations.startPatrolTurn(worker.id(), AgentConversationEntity.SIGNAL, REF, "信号核实 BL000012 PROD #1", "核实任务", "alice", prod);

        assertEquals("QUEUED", turn.run().status());
        assertEquals("alice", turn.run().requestedBy(), "发起人是员工的归属人");
        assertEquals(List.of(prod), json.readValue(turn.run().specificationJson(), AgentRunSpec.class).scopes(), "本轮范围只有事件所在的业务线与环境");
        var conversation = mapper.findConversation(turn.conversationId());
        assertEquals(AgentConversationEntity.SIGNAL, conversation.source());
        assertEquals(REF, conversation.sourceRef());
        assertEquals("alice", conversation.createdBy());
        assertTrue(AgentConversationEntity.isKnownSource(AgentConversationEntity.SIGNAL));
        assertTrue(AgentConversationEntity.isKnownSource(AgentConversationEntity.TICKET_RECHECK));

        // 同一班次的下一批续接同一个值班会话；换班后的新引用进入新会话
        var next = conversations.startPatrolTurn(worker.id(), AgentConversationEntity.SIGNAL, REF, "信号核实 BL000012 PROD #2", "第二批", "alice", prod);
        assertEquals(turn.conversationId(), next.conversationId());
        var shifted = conversations.startPatrolTurn(worker.id(), AgentConversationEntity.SIGNAL, "SIGNAL:BL000012:PROD:20807:1", "信号核实", "新班次", "alice", test);
        assertNotEquals(turn.conversationId(), shifted.conversationId());
        assertEquals(2L, signalConversations());
    }

    @Test
    void aSignalTurnIsRejectedOutsideTheEmployeesScopeOrBySomeoneWithoutAccess() {
        var worker = agent("保费巡检员", "alice", List.of(test, prod));

        assertEquals("所选数字员工没有该业务线或环境的授权", assertThrows(IllegalArgumentException.class,
                () -> conversations.startPatrolTurn(worker.id(), AgentConversationEntity.SIGNAL, REF + ":a", "信号核实", "内容", "alice", other)).getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> conversations.startPatrolTurn(worker.id(), AgentConversationEntity.SIGNAL,
                REF + ":b", "信号核实", "内容", "alice", new AgentScope("BL000012", "UAT"))).getMessage().contains("业务线未配置环境"));
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> conversations.startPatrolTurn(worker.id(),
                AgentConversationEntity.SIGNAL, REF + ":c", "信号核实", "内容", "carol", prod)).getMessage(), "发起人既不是归属人也没有 agent:manage");
        assertEquals("系统发起的会话须带系统来源: WHATEVER", assertThrows(IllegalArgumentException.class,
                () -> conversations.startPatrolTurn(worker.id(), "WHATEVER", REF, "信号核实", "内容", "alice", prod)).getMessage());
        assertEquals("数字员工不存在", assertThrows(IllegalArgumentException.class,
                () -> conversations.startPatrolTurn("missing", AgentConversationEntity.SIGNAL, REF, "信号核实", "内容", "alice", prod)).getMessage());

        // 被拒绝的发起不留会话与消息
        assertEquals(0L, signalConversations());
    }

    @Test
    void theSignalTurnFollowsTheEmployeeSwitchAndTheOwnersPermission() {
        var worker = agent("保费巡检员", "alice", List.of(test, prod));
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        assertEquals("缺少权限: agent:task:operate", assertThrows(AccessDeniedException.class, () -> conversations.startPatrolTurn(worker.id(),
                AgentConversationEntity.SIGNAL, REF, "信号核实", "内容", "alice", prod)).getMessage(), "放宽的只是范围校验，发起人仍须持 agent:task:operate");
        grants.put(2L, USER_GRANTS);
        workbench.setEnabled(worker.id(), workbench.detail(worker.id(), "alice").version(), false, "alice");
        assertEquals("数字员工已停用，不能开始对话轮次", assertThrows(IllegalArgumentException.class, () -> conversations.startPatrolTurn(worker.id(),
                AgentConversationEntity.SIGNAL, REF, "信号核实", "内容", "alice", prod)).getMessage());
        assertEquals(0L, signalConversations());
    }
}
