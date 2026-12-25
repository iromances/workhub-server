package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpToolMetadata;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import cn.aslight.workhub.service.mcp.McpRolePolicyService;
import cn.aslight.workhub.service.mcp.McpRolePolicyService.EffectiveRoleGrant;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-07 补：平台任务轮次的有效工具集合 = 只读白名单 ∩ @ 的人所属角色获授 ∩ 归属人所属角色获授，外加 notify_agent_owner。
 * 能力目录用真实的；轮次、会话、账号与角色策略用替身。
 */
class ImTurnToolPolicyTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 24, 9, 0);
    private static final long REQUESTER_ID = 11L;
    private static final long OWNER_ID = 12L;
    private static final McpCallerContext.ClientTier TIER = McpCallerContext.ClientTier.INTERNAL_CLIENT;
    private final AgentMapper agents = mock(AgentMapper.class);
    private final McpRolePolicyService roles = mock(McpRolePolicyService.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final McpCapabilityCatalog catalog = new McpCapabilityCatalog();
    private final ImTurnToolPolicy policy = new ImTurnToolPolicy(agents, catalog, roles, permissions);

    /** 白名单 = 目录里不属于「写操作与外部动作」「数字员工内部专用」两个分组的全部工具，外加 notify_agent_owner。 */
    @Test
    void whitelistHoldsEveryReadOnlyToolAndTheOwnerNotificationOnly() {
        var expected = catalog.allTools().stream()
                .filter(tool -> tool.capabilityGroup() != McpCapabilityGroup.WRITE_AND_EXTERNAL
                        && tool.capabilityGroup() != McpCapabilityGroup.INTERNAL_AGENT_ONLY)
                .map(McpToolMetadata::toolName)
                .collect(Collectors.toSet());
        var allowed = policy.allowedTools();
        assertEquals(expected.size() + 1, allowed.size());
        assertTrue(allowed.containsAll(expected), "目录里的只读工具全部可用");
        assertTrue(allowed.contains(ImTurnToolPolicy.NOTIFY_OWNER_TOOL));

        // 数据库只读、需求只读、知识库、文档等只读工具照常可用
        for (String readable : List.of("run_readonly_query", "describe_business_schema", "get_intake_detail", "search_intakes",
                "get_knowledge_context", "list_workhub_documents", "read_workhub_document", "read_workhub_guide",
                "list_repository_files", "read_repository_text_file", "search_repository_text", "search_business_logs",
                "get_troubleshooting_context", "search_zentao_bugs", "list_jenkins_jobs")) {
            assertTrue(allowed.contains(readable), readable);
        }
        // 写工具、外部动作和数字员工内部专用的工具（含记忆写入与组织派发）都不在
        for (String blocked : List.of("sync_gitlab_group_repositories", "send_wecom_robot_markdown", "create_issue",
                "submit_deliverable", "update_schedule", "list_issues", "repository_blame", "submit_report",
                "run_business_monitor", "submit_delivery", "memory_save", "memory_delete", "get_agent_organization",
                "list_subordinate_reports", "list_org_tasks", "assign_subordinate_task", "report_to_superior",
                "list_collaboration_inbox", "mark_collaboration_notice_read", "assign_collaboration_item")) {
            assertFalse(allowed.contains(blocked), blocked);
        }
    }

    /** notify_agent_owner 归入数字员工内部专用：是写操作，永不对外部 AI 暴露，也不在只读清单里。 */
    @Test
    void notifyAgentOwnerIsAnInternalOnlyWriteToolInTheCatalog() {
        var meta = catalog.find(ImTurnToolPolicy.NOTIFY_OWNER_TOOL).orElseThrow();
        assertEquals(McpCapabilityGroup.INTERNAL_AGENT_ONLY, meta.capabilityGroup());
        assertTrue(meta.writeOperation());
        assertTrue(meta.internalAgentOnly());
        assertTrue(catalog.isInternalOnly(ImTurnToolPolicy.NOTIFY_OWNER_TOOL));
        assertTrue(catalog.isWriteTool(ImTurnToolPolicy.NOTIFY_OWNER_TOOL));
        assertFalse(catalog.externalReadOnlyToolNames().contains(ImTurnToolPolicy.NOTIFY_OWNER_TOOL));
        assertTrue(catalog.toolsInGroups(List.of("INTERNAL_AGENT_ONLY")).contains(ImTurnToolPolicy.NOTIFY_OWNER_TOOL));
    }

    /** 只有限于 AGENT_TASK 会话的进行中轮次才有范围；其余情况返回空，交给原规则，也不会去查账号和角色获授。 */
    @Test
    void restrictionAppliesOnlyToRunningTurnsOfImTaskConversations() {
        assertTrue(policy.restrictedTools(null).isEmpty());
        assertTrue(policy.restrictedTools("  ").isEmpty());
        when(agents.findActiveRunByToolToken("dead")).thenReturn(null);
        assertTrue(policy.restrictedTools("dead").isEmpty(), "令牌对不上进行中的轮次");

        when(agents.findActiveRunByToolToken("t-user")).thenReturn(run("r-user", "c-user"));
        when(agents.findConversation("c-user")).thenReturn(conversation("c-user", AgentConversationEntity.USER));
        assertTrue(policy.restrictedTools("t-user").isEmpty(), "人工对话的轮次不限制");

        when(agents.findActiveRunByToolToken("t-bare")).thenReturn(run("r-bare", null));
        assertTrue(policy.restrictedTools("t-bare").isEmpty(), "轮次没有会话");
        verifyNoInteractions(roles, permissions);

        // 平台任务轮次：@ 的人与归属人的角色都获授全部只读工具时，有效集合就是白名单（审批回查除外）
        stubImTurn();
        stubGrants(everyReadOnlyTool(), everyReadOnlyTool());
        var scope = policy.restrictedTools("t-im").orElseThrow();
        var expected = new HashSet<>(policy.allowedTools());
        expected.remove(McpCapabilityCatalog.APPROVAL_RESULT_TOOL);
        assertEquals(expected, scope.tools());
        assertTrue(scope.accountsResolved());
        assertEquals("member", scope.requesterName());
        assertEquals("owner", scope.ownerName());
    }

    /**
     * 有效集合 = 白名单 ∩ @ 的人的角色获授 ∩ 归属人的角色获授：只有一边获授的工具不可用。
     * notify_agent_owner 始终在；审批回查即使两边都获授也不在；写工具即使角色放开了也不在。
     * 角色获授按账号的数字 id 和内部客户端等级取，与外部 MCP 调用方同一套角色策略。
     */
    @Test
    void effectiveToolsAreThoseGrantedToBothTheRequesterAndTheOwner() {
        stubImTurn();
        stubGrants(grant(Set.of("search_intakes", "run_readonly_query", "get_knowledge_context",
                        McpCapabilityCatalog.APPROVAL_RESULT_TOOL, "create_issue")),
                   grant(Set.of("search_intakes", "run_readonly_query", "get_intake_detail",
                        McpCapabilityCatalog.APPROVAL_RESULT_TOOL, "create_issue")));

        var scope = policy.restrictedTools("t-im").orElseThrow();

        assertEquals(Set.of("search_intakes", "run_readonly_query", ImTurnToolPolicy.NOTIFY_OWNER_TOOL), scope.tools());
        assertFalse(scope.contains("get_knowledge_context"), "只有 @ 的人获授的不够");
        assertFalse(scope.contains("get_intake_detail"), "只有归属人获授的不够");
        assertFalse(scope.contains(McpCapabilityCatalog.APPROVAL_RESULT_TOOL), "平台任务轮次里没有审批单可查");
        assertFalse(scope.contains("create_issue"), "白名单之外的写工具不因角色放开而可用");
        assertTrue(scope.accountsResolved());
        verify(permissions).requireActiveUser("member");
        verify(permissions).requireActiveUser("owner");
        verify(roles).evaluateForUser(REQUESTER_ID, "member", TIER);
        verify(roles).evaluateForUser(OWNER_ID, "owner", TIER);
    }

    /** @ 的人的账号停用或找不到：这一轮没有任何工具（连 notify_agent_owner 也没有），不去取角色获授。 */
    @Test
    void turnHasNoToolsWhenTheRequesterAccountIsNotActive() {
        stubImTurn();
        doThrow(new IllegalArgumentException("账号已停用")).when(permissions).requireActiveUser("member");
        assertNoTools(policy.restrictedTools("t-im").orElseThrow());

        doThrow(new IllegalArgumentException("用户不存在")).when(permissions).requireActiveUser("member");
        assertNoTools(policy.restrictedTools("t-im").orElseThrow());
        verifyNoInteractions(roles);
    }

    /** 归属人的账号停用或找不到：同样没有任何工具。 */
    @Test
    void turnHasNoToolsWhenTheOwnerAccountIsNotActive() {
        stubImTurn();
        doThrow(new IllegalArgumentException("账号已停用")).when(permissions).requireActiveUser("owner");
        assertNoTools(policy.restrictedTools("t-im").orElseThrow());

        doThrow(new IllegalArgumentException("用户不存在")).when(permissions).requireActiveUser("owner");
        assertNoTools(policy.restrictedTools("t-im").orElseThrow());
        verifyNoInteractions(roles);
    }

    /** 角色策略评估出错同样按没有任何工具处理，不抛到接口层。 */
    @Test
    void turnHasNoToolsWhenTheRolePolicyFails() {
        stubImTurn();
        when(roles.evaluateForUser(REQUESTER_ID, "member", TIER)).thenThrow(new IllegalStateException("策略读取失败"));
        assertNoTools(policy.restrictedTools("t-im").orElseThrow());
    }

    /** 有一边的角色没有获授任何工具：除了 notify_agent_owner 都不可用；账号本身是解析出来的。 */
    @Test
    void turnKeepsOnlyTheOwnerNotificationWhenAGrantIsUnauthorized() {
        stubImTurn();
        stubGrants(EffectiveRoleGrant.empty(), everyReadOnlyTool());
        assertEquals(Set.of(ImTurnToolPolicy.NOTIFY_OWNER_TOOL), policy.restrictedTools("t-im").orElseThrow().tools());

        stubGrants(everyReadOnlyTool(), EffectiveRoleGrant.empty());
        assertEquals(Set.of(ImTurnToolPolicy.NOTIFY_OWNER_TOOL), policy.restrictedTools("t-im").orElseThrow().tools());

        // 角色策略给不出结果时同样处理
        stubGrants(null, everyReadOnlyTool());
        var scope = policy.restrictedTools("t-im").orElseThrow();
        assertEquals(Set.of(ImTurnToolPolicy.NOTIFY_OWNER_TOOL), scope.tools());
        assertTrue(scope.accountsResolved());
    }

    /** 拒绝文案分三种原因：写工具、只读但未获授、账号解析不出来；写明工具名，方便数字员工转述。 */
    @Test
    void denialTextExplainsWhyTheToolIsUnavailable() {
        stubImTurn();
        stubGrants(everyReadOnlyTool(), everyReadOnlyTool());
        var granted = policy.restrictedTools("t-im").orElseThrow();
        String write = policy.denialText(granted, "create_issue");
        assertTrue(write.contains("平台任务轮次仅允许使用只读工具") && write.contains("create_issue"), write);
        assertFalse(write.contains("获授"), write);

        stubGrants(EffectiveRoleGrant.empty(), everyReadOnlyTool());
        var ungranted = policy.restrictedTools("t-im").orElseThrow();
        String notGranted = policy.denialText(ungranted, "search_intakes");
        assertTrue(notGranted.contains("search_intakes") && notGranted.contains("没有获授"), notGranted);
        assertFalse(notGranted.contains("平台任务轮次仅允许使用只读工具"), notGranted);

        doThrow(new IllegalArgumentException("账号已停用")).when(permissions).requireActiveUser("owner");
        var unresolved = policy.restrictedTools("t-im").orElseThrow();
        String noAccount = policy.denialText(unresolved, "search_intakes");
        assertTrue(noAccount.contains("search_intakes") && noAccount.contains("账号"), noAccount);
        assertFalse(noAccount.contains("获授"), noAccount);
    }

    // ---- 夹具 ----

    /** 一轮平台任务轮次：令牌 t-im，发起人 member，员工的归属人是 owner。 */
    private void stubImTurn() {
        when(agents.findActiveRunByToolToken("t-im")).thenReturn(run("r-im", "c-im"));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AgentConversationEntity.AGENT_TASK));
        when(agents.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "分身", "{}", true, "owner", 0, AT, AT));
        when(permissions.requireActiveUser("member")).thenReturn(user(REQUESTER_ID, "member"));
        when(permissions.requireActiveUser("owner")).thenReturn(user(OWNER_ID, "owner"));
    }

    private void stubGrants(EffectiveRoleGrant requester, EffectiveRoleGrant owner) {
        when(roles.evaluateForUser(REQUESTER_ID, "member", TIER)).thenReturn(requester);
        when(roles.evaluateForUser(OWNER_ID, "owner", TIER)).thenReturn(owner);
    }

    private static void assertNoTools(ImTurnToolPolicy.ImTurnTools scope) {
        assertTrue(scope.tools().isEmpty(), "没有任何工具: " + scope.tools());
        assertFalse(scope.contains(ImTurnToolPolicy.NOTIFY_OWNER_TOOL));
        assertFalse(scope.accountsResolved());
        assertFalse(scope.requesterGrant().authorized());
        assertFalse(scope.ownerGrant().authorized());
    }

    /** 角色策略对「获授了全部只读分组」的角色给出的视图：全部只读工具，外加自动带上的审批回查。 */
    private EffectiveRoleGrant everyReadOnlyTool() {
        var tools = new HashSet<>(catalog.externalReadOnlyToolNames());
        tools.add(McpCapabilityCatalog.APPROVAL_RESULT_TOOL);
        return grant(tools);
    }

    private static EffectiveRoleGrant grant(Set<String> tools) {
        return new EffectiveRoleGrant(true, List.of("ROLE"), List.of(), Set.copyOf(tools), true, Set.of(), true);
    }

    private static SysUserEntity user(Long id, String name) {
        var user = new SysUserEntity();
        user.setId(id);
        user.setUserName(name);
        user.setStatus("ACTIVE");
        return user;
    }

    private static AgentConversationEntity conversation(String id, String source) {
        return new AgentConversationEntity(id, "agent-1", "标题", null, null, 0, "member", 0, AT, AT, source, "im_001");
    }

    private static AgentRunEntity run(String id, String conversationId) {
        return new AgentRunEntity(id, "agent-1", "system:" + id, "member", "{}", "{}", "{}", "RUNNING", 0, 0, false,
                "owner", AT.plusMinutes(10), null, null, null, 0, AT, AT, conversationId, "m-" + id, "turn-" + id);
    }
}
