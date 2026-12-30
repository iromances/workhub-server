package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.collaboration.A2aTools;
import cn.aslight.workhub.service.collaboration.CollaborationTools;
import cn.aslight.workhub.service.im.ImTurnToolPolicy;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * REQ-d3447596：平台数字员工对其他使用者发起的轮次只开放只读与查询类工具。只看员工类型与发起人是不是归属人或管理员；
 * 归属人、管理员的轮次与私有员工上的任何轮次都不收窄。工具范围按真实的能力目录计算，员工、轮次与账号用替身。
 */
class PlatformAgentToolPolicyTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 26, 9, 0);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final AgentAccessService access = new AgentAccessService(permissions, mock(BusinessLineMapper.class), agents, new ObjectMapper());
    private final McpCapabilityCatalog catalog = new McpCapabilityCatalog();
    private final PlatformAgentToolPolicy policy = new PlatformAgentToolPolicy(agents, access, catalog);

    /** 账号：owner=员工归属人且只是普通账号，admin=持 agent:manage 的管理员，member=其他使用者。 */
    private void accounts(String... names) {
        for (String name : names) {
            when(permissions.requireActiveUser(name)).thenAnswer(call -> {
                var user = new SysUserEntity();
                user.setId(switch (name) { case "owner" -> 1L; case "admin" -> 3L; default -> 2L; });
                user.setUserName(name);
                return user;
            });
        }
        when(permissions.permissionCodes(anyLong())).thenAnswer(call -> call.getArgument(0).equals(3L)
                ? List.of("agent:view", "agent:manage") : List.of("agent:view"));
    }

    private static AgentDefinitionEntity agent(String type) {
        return new AgentDefinitionEntity("agent-1", "平台员工", "{}", true, "owner", 0, AT, AT).withAgentType(type);
    }

    private static AgentRunEntity run(String requester) {
        return new AgentRunEntity("run-1", "agent-1", "chat:1", requester, "{}", "{}", "{}", "RUNNING", 0, 0, false,
                "owner-token", AT.plusMinutes(10), null, null, null, 0, AT, AT, "c-1", "m-1", "turn-1");
    }

    @Test
    void onlyPlatformEmployeesOfOtherUsersAreRestricted() {
        accounts("member", "owner", "admin");
        when(agents.findActiveRunByToolToken("t")).thenReturn(run("member"));
        when(agents.findAgent("agent-1")).thenReturn(agent(AgentDefinitionEntity.PRIVATE));
        assertTrue(policy.restrictedTools("t").isEmpty(), "私有员工：任何人的轮次都不收窄");
        verify(permissions, never()).requireActiveUser(anyString());

        when(agents.findAgent("agent-1")).thenReturn(agent(AgentDefinitionEntity.PLATFORM));
        assertEquals(policy.allowedTools(), policy.restrictedTools("t").orElseThrow(), "平台数字员工上的其他使用者：只读与查询类");

        when(agents.findActiveRunByToolToken("t")).thenReturn(run("owner"));
        assertTrue(policy.restrictedTools("t").isEmpty(), "归属人发起的轮次不收窄，即使他不是管理员");
        when(agents.findActiveRunByToolToken("t")).thenReturn(run("admin"));
        assertTrue(policy.restrictedTools("t").isEmpty(), "管理员发起的轮次不收窄");

        // 发起人解析不出启用的账号：这一轮没有任何工具，不抛到接口层
        when(agents.findActiveRunByToolToken("t")).thenReturn(run("ghost"));
        when(permissions.requireActiveUser("ghost")).thenThrow(new IllegalArgumentException("账号不存在"));
        assertEquals(Set.of(), policy.restrictedTools("t").orElseThrow());

        // 令牌对不上进行中的轮次，或不带令牌：不按本规则限制
        when(agents.findActiveRunByToolToken("t")).thenReturn(null);
        assertTrue(policy.restrictedTools("t").isEmpty());
        assertTrue(policy.restrictedTools(null).isEmpty());
        assertTrue(policy.restrictedTools(" ").isEmpty());
    }

    /** 清单与 Q-12 的结论逐项一致：只读与查询类可用；调整定时、记忆读写、提交报告与交付、派工与汇报、运行监测、对外发送与建单不可用。 */
    @Test
    void allowedToolsExcludeControlledAndOwnerOnlyData() {
        var allowed = policy.allowedTools();
        assertTrue(allowed.containsAll(List.of("list_mcp_targets", "get_business_line_context", "get_knowledge_context",
                "get_troubleshooting_context", "read_workhub_guide", "list_workhub_documents", "read_workhub_document",
                "run_readonly_query", "describe_business_schema", "get_service_status", "read_service_logs", "search_service_logs",
                "list_server_directory", "read_server_file", "search_business_logs", "list_repository_files",
                "read_repository_text_file", "search_repository_text", "get_intake_detail", "get_intake_attachment",
                "download_intake_attachment", "search_intakes", "get_requirement_test_context", "get_business_line_test_context",
                "search_zentao_bugs", "get_zentao_bug", "get_zentao_story", "get_zentao_task", "get_zentao_execution",
                "list_jenkins_jobs", "get_jenkins_job", "get_jenkins_build", "get_jenkins_build_log",
                "list_issues", "repository_blame")), allowed.toString());
        for (String blocked : List.of("update_schedule", "memory_save", "memory_delete", "submit_report", "submit_delivery",
                "report_test_case_results", "run_business_monitor", "assign_subordinate_task", "report_to_superior",
                "get_agent_organization", "list_subordinate_reports", "list_org_tasks",
                "create_issue", "send_wecom_robot_markdown", "sync_gitlab_group_repositories", "submit_deliverable",
                ImTurnToolPolicy.NOTIFY_OWNER_TOOL)) {
            assertFalse(allowed.contains(blocked), blocked);
        }
        CollaborationTools.PERMISSION.keySet().forEach(tool -> assertFalse(allowed.contains(tool), tool));
        // 委派记录按员工归集，普通使用者不能读取其他会话的委派内容。
        A2aTools.ALL.forEach(tool -> assertFalse(allowed.contains(tool), tool));
        // 范围只落在目录登记为非写操作的工具里
        allowed.forEach(tool -> assertFalse(catalog.resolveOrDefault(tool).writeOperation(), tool));
        // 拒绝文案说明原因，不回显参数
        String text = policy.denialText("update_schedule");
        assertTrue(text.contains("无权操作") && text.contains("update_schedule") && text.contains("只读与查询类"), text);
    }
}
