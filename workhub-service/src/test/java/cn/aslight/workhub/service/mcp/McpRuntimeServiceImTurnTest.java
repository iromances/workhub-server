package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.mcp.McpRiskRuleMapper;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeSummaryResponse;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.model.mcp.McpRiskRuleEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.agent.AgentChatBridgeService;
import cn.aslight.workhub.service.agent.AgentMemoryService;
import cn.aslight.workhub.service.agent.AgentOrganizationService;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentOrgTasks;
import cn.aslight.workhub.service.agent.PlatformAgentToolPolicy;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.collaboration.CollaborationTools;
import cn.aslight.workhub.service.im.ImOwnerNotifier;
import cn.aslight.workhub.service.im.ImTurnToolPolicy;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.IntakeService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.mcp.McpRolePolicyService.EffectiveRoleGrant;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-07 补：MCP 运行时对平台任务轮次的工具限制——清单与调用共用同一个有效工具集合
 * （白名单 ∩ @ 的人与归属人的角色获授，外加 notify_agent_owner），每次调用再按 @ 的人的角色过授权与风控；
 * 以及对原有规则（普通轮次、受控协作轮次、外部调用方）的回归。
 * 工具集合、授权、风控都用真实的实现（按能力目录算）；轮次、任务记录、账号、角色策略、风控规则用替身。
 * REQ-d3447596：平台数字员工上其他使用者的普通轮次按同一套机制收窄为只读与查询类工具，见
 * {@link #platformEmployeeTurnsOfOtherUsersAreReadOnly()}。
 */
class McpRuntimeServiceImTurnTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 24, 9, 0);
    private static final String INBOX = "list_collaboration_inbox";
    private static final String NOTIFY = ImTurnToolPolicy.NOTIFY_OWNER_TOOL;
    private static final String APPROVAL_RESULT = McpCapabilityCatalog.APPROVAL_RESULT_TOOL;
    private static final long REQUESTER_ID = 11L;
    private static final long OWNER_ID = 12L;
    private static final McpCallerContext.ClientTier TIER = McpCallerContext.ClientTier.INTERNAL_CLIENT;
    private static final String NOTIFY_ARGS = "{\"question\":\"这个版本几号上线？\",\"reason\":\"上线时间要主人确认\"}";
    private static final String MODERN_META = "\"_meta\":{"
            + "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
            + "\"io.modelcontextprotocol/clientInfo\":{\"name\":\"probe\",\"version\":\"0\"},"
            + "\"io.modelcontextprotocol/clientCapabilities\":{}}";
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CollaborationTools collaboration = mock(CollaborationTools.class);
    private final AgentChatBridgeService bridge = mock(AgentChatBridgeService.class);
    private final AgentOrganizationService organization = mock(AgentOrganizationService.class);
    private final AgentOrgTasks orgTasks = mock(AgentOrgTasks.class);
    private final AgentMemoryService memory = mock(AgentMemoryService.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final AgentImTaskMapper tasks = mock(AgentImTaskMapper.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final McpRolePolicyService roles = mock(McpRolePolicyService.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final McpGovernanceConfigService governance = mock(McpGovernanceConfigService.class);
    private final McpRiskRuleMapper riskRules = mock(McpRiskRuleMapper.class);
    private final McpAiRiskReviewer aiReviewer = mock(McpAiRiskReviewer.class);
    private final McpApprovalService approvals = mock(McpApprovalService.class);
    private final McpCapabilityCatalog capabilityCatalog = new McpCapabilityCatalog();
    private final RecordingGitlabService gitlab = new RecordingGitlabService();
    private final EmptyIntakeService intake = new EmptyIntakeService();
    /** 启用的风控规则。 */
    private final List<McpRiskRuleEntity> rules = new ArrayList<>();
    private McpRuntimeService runtime;

    @BeforeEach
    void setUp() {
        when(collaboration.enabled()).thenReturn(true);
        // 一轮平台任务轮次（令牌 im-turn）、一轮人工对话的轮次（令牌 user-turn）；其余令牌对不上进行中的轮次
        when(agents.findActiveRunByToolToken("im-turn")).thenReturn(run("r-im", "c-im", "member"));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AgentConversationEntity.AGENT_TASK, "im_001"));
        when(agents.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "石浩分身", "{}", true, "owner", 0, AT, AT));
        var task = new AgentImTaskEntity();
        task.setId(7L);
        task.setImTaskId("im_001");
        task.setImGroupName("联调测试群");
        task.setSenderDisplayName("张三");
        task.setRequesterUsername("member");
        task.setConversationId("c-im");
        task.setStatus(AgentImTaskEntity.STATUS_QUEUED);
        when(tasks.findByImTaskId("im_001")).thenReturn(task);
        when(agents.findActiveRunByToolToken("user-turn")).thenReturn(run("r-user", "c-user", "owner"));
        when(agents.findConversation("c-user")).thenReturn(conversation("c-user", AgentConversationEntity.USER, null));

        // 发起人 member（账号 11）与归属人 owner（账号 12）都是启用的账号，默认两个角色都获授全部只读工具、全部业务线（含生产）；
        // 「外部 MCP 开放」总开关关着、没有风控规则、AI 风险审查关着：平台任务轮次的授权与风控不看总开关。
        when(permissions.requireActiveUser("member")).thenReturn(user(REQUESTER_ID, "member"));
        when(permissions.requireActiveUser("owner")).thenReturn(user(OWNER_ID, "owner"));
        grantBoth(fullGrant());
        when(governance.getEntity()).thenReturn(governance(false));
        when(riskRules.findEnabled()).thenAnswer(call -> List.copyOf(rules));

        runtime = wire(new McpRuntimeService(new EmptyResourceService(), intake, gitlab));
    }

    /** 同一套装配（真实的工具策略、授权与风控），供需要换资源目录的用例复用。 */
    private McpRuntimeService wire(McpRuntimeService target) {
        target.setCollaborationTools(new StaticListableBeanFactory(Map.of("collaboration", collaboration))
                .getBeanProvider(CollaborationTools.class));
        target.setAgentChatBridgeService(bridge);
        target.setAgentOrganizationService(organization);
        target.setAgentOrgTasks(orgTasks);
        target.setAgentMemoryService(memory);
        target.setImTurnToolPolicy(new ImTurnToolPolicy(agents, capabilityCatalog, roles, permissions));
        target.setPlatformAgentToolPolicy(new PlatformAgentToolPolicy(agents,
                new AgentAccessService(permissions, mock(BusinessLineMapper.class), agents, new tools.jackson.databind.ObjectMapper()),
                capabilityCatalog));
        target.setImOwnerNotifier(new ImOwnerNotifier(agents, tasks, notifications));
        target.setMcpAuthorizationService(new McpAuthorizationService(governance, roles, capabilityCatalog,
                mock(AttachmentMapper.class), mock(IntakeMapper.class)));
        target.setMcpRiskGovernanceService(new McpRiskGovernanceService(riskRules, governance, aiReviewer, null));
        target.setMcpApprovalService(approvals);
        target.setGatewayAuditLogger(mock(McpAuditLogger.class));
        return target;
    }

    @AfterEach
    void reset() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    /**
     * AGENT_TASK 轮次的工具清单里没有写工具和内部专用工具（notify_agent_owner 除外）；两个角色都获授的只读工具照常可用；
     * 直接调用写工具被拒且没有执行；审批回查在平台任务轮次不可用。
     */
    @Test
    void imTurnsListAndAllowOnlyReadOnlyToolsPlusTheOwnerNotification() throws Exception {
        var ordinary = listed(runtime);
        try (var ignored = turn("im-turn")) {
            var listed = listed(runtime);
            var catalog = new McpCapabilityCatalog();
            for (String name : ordinary) {
                var group = catalog.find(name).orElseThrow().capabilityGroup();
                boolean readOnly = group != McpCapabilityGroup.WRITE_AND_EXTERNAL && group != McpCapabilityGroup.INTERNAL_AGENT_ONLY;
                // 只读工具（审批回查除外）在两个角色都获授时可用；写工具与内部专用工具不可用
                assertEquals(readOnly && !APPROVAL_RESULT.equals(name), listed.contains(name), name);
            }
            assertTrue(listed.contains(NOTIFY));
            assertTrue(listed.containsAll(List.of("list_mcp_targets", "run_readonly_query", "get_intake_detail", "search_intakes",
                    "get_knowledge_context", "read_workhub_guide")), "数据库只读、需求只读、知识库、指引等只读工具照常可用");
            for (String blocked : List.of("sync_gitlab_group_repositories", "create_issue", "update_schedule", "list_issues",
                    "memory_save", "memory_delete", "get_agent_organization", "assign_subordinate_task", "list_org_tasks", INBOX)) {
                assertFalse(listed.contains(blocked), blocked + " 不应出现在平台任务轮次的清单里");
            }
            // 新版协议的清单是同一份
            var modern = objectMapper.readTree(runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{"
                    + MODERN_META + "}}", "2026-07-28", "tools/list", null).body()).at("/result");
            assertEquals("private", modern.path("cacheScope").asText());
            assertEquals(listed, names(modern.path("tools")));

            // 只读工具照常执行（需求检索进到了需求服务）
            assertFalse(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}").at("/result/isError").asBoolean());
            assertEquals("对账", intake.searchKeyword);
            assertFalse(call(runtime, "list_mcp_targets", "{}").at("/result/isError").asBoolean());
            // 写工具、内部专用工具：不在有效集合里，直接调用被拒，且没有执行
            String readOnlyOnly = "平台任务轮次仅允许使用只读工具";
            assertTrue(errorTextOf(call(runtime, "sync_gitlab_group_repositories", "{\"businessLine\":\"BL000012\"}")).contains(readOnlyOnly));
            for (String blocked : List.of("create_issue", "update_schedule", "list_issues", "memory_save", "memory_delete",
                    "get_agent_organization", "assign_subordinate_task", "report_to_superior", "list_org_tasks")) {
                var response = call(runtime, blocked, "{}");
                String text = response.at("/result/content/0/text").asText();
                assertTrue(response.at("/result/isError").asBoolean(), blocked + " 应被拒绝，实际返回：" + text);
                assertTrue(text.contains(readOnlyOnly), blocked + "：" + text);
            }
            assertTrue(errorTextOf(call(runtime, "memory_save", "{\"name\":\"a\",\"content\":\"b\"}")).contains(readOnlyOnly));
            assertNull(gitlab.syncedBusinessLine, "写工具没有被执行");
            verifyNoInteractions(bridge, organization, memory);
            // 组织任务服务只被清单问过「当前是不是汇报会话」，派发、汇报、任务列表都没有执行
            verify(orgTasks, atLeastOnce()).reportConversation();
            verify(orgTasks, never()).assignForChatTurn(any(), any(), any(), any(), any(), any(), any());
            verify(orgTasks, never()).reportForChatTurn(any(), any(), any());
            verify(orgTasks, never()).listForChatTurn(any(), any());
            // 协作工具照旧被拒
            assertTrue(errorTextOf(call(runtime, INBOX, "{}")).contains("仅限已授权的内部协作轮次"));
            verify(collaboration, never()).call(any(), any(), any());
            // 审批回查：平台任务轮次里没有审批单可查，不可见也不可调；审批服务除了登记冻结执行器之外没有被调用
            assertTrue(errorTextOf(call(runtime, APPROVAL_RESULT, "{\"approvalNo\":\"A1\"}")).contains("没有审批单可查"));
            verify(approvals).registerFrozenToolExecutor(any());
            verifyNoMoreInteractions(approvals);

            // 转达归属人：平台任务轮次里可用
            var notified = objectMapper.readTree(resultOf(call(runtime, NOTIFY, NOTIFY_ARGS)));
            assertTrue(notified.path("notified").asBoolean());
            verify(notifications).createSystemNotification(eq("owner"), eq("AGENT_INTEGRATION_AGENT"), anyString(),
                    contains("张三 在会话「联调测试群」"), isNull(), isNull(), eq("agent-integration-owner-im_001"));
            // 缺参数照旧是参数错误，不发站内信
            assertTrue(errorTextOf(call(runtime, NOTIFY, "{\"question\":\"只有问题\"}")).contains("reason"));
            verify(notifications, times(1)).createSystemNotification(any(), any(), any(), any(), any(), any(), any());
        }
    }

    /** tools/list 只列两个角色都获授的工具：一边没获授的只读工具不可见、直接调用被拒且没有执行。 */
    @Test
    void imTurnListsAndCallsOnlyToolsGrantedToBothRoles() throws Exception {
        var withoutDetail = grant(minus(allReadOnlyTools(), "get_intake_detail"), null, true);
        var full = fullGrant();
        // @ 的人的角色没有获授需求详情
        grantRequester(withoutDetail);
        grantOwner(full);
        try (var ignored = turn("im-turn")) {
            assertDetailHiddenWhileOtherToolsWork();
        }
        // 归属人的角色没有获授：同样
        grantRequester(full);
        grantOwner(withoutDetail);
        try (var ignored = turn("im-turn")) {
            assertDetailHiddenWhileOtherToolsWork();
        }
    }

    private void assertDetailHiddenWhileOtherToolsWork() throws Exception {
        var listed = listed(runtime);
        assertFalse(listed.contains("get_intake_detail"), listed.toString());
        assertFalse(listed.contains(APPROVAL_RESULT), "审批回查在平台任务轮次不可用");
        assertTrue(listed.containsAll(List.of("search_intakes", "list_mcp_targets", NOTIFY)), listed.toString());
        // 新版协议的清单是同一份
        var modern = objectMapper.readTree(runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{"
                + MODERN_META + "}}", "2026-07-28", "tools/list", null).body()).at("/result");
        assertEquals(listed, names(modern.path("tools")));
        // 直接调用：拒绝，文案说明是角色没获授，工具没有执行
        String text = errorTextOf(call(runtime, "get_intake_detail", "{\"intakeId\":9}"));
        assertTrue(text.contains("get_intake_detail") && text.contains("没有获授"), text);
        assertEquals(0, intake.detailCalls, "没有获授的工具没有被执行");
        // 获授的工具照常可用
        assertFalse(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}").at("/result/isError").asBoolean());
        assertEquals("对账", intake.searchKeyword);
    }

    /** 风控规则照看平台任务轮次：命中红线的拒绝；需要审批的按拒绝、不生成审批单；被拒的调用都没有执行。 */
    @Test
    void imTurnCallsAreCheckedAgainstRiskRules() throws Exception {
        rules.add(rule("R-001", "search_intakes", "DENY", "生产数据不得带出 WorkHub"));
        rules.add(rule("R-002", "list_mcp_targets", "REQUIRE_APPROVAL", "目标目录需要审批"));
        try (var ignored = turn("im-turn")) {
            String denied = errorTextOf(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}"));
            assertTrue(denied.contains("风控规则") && denied.contains("R-001") && denied.contains("生产数据不得带出 WorkHub"), denied);
            assertFalse(denied.contains("对账"), "不回显参数：" + denied);
            assertNull(intake.searchKeyword, "被拒的调用没有执行");

            String approval = errorTextOf(call(runtime, "list_mcp_targets", "{}"));
            assertTrue(approval.contains("人工二次授权") && approval.contains("R-002") && approval.contains("WorkHub"), approval);
        }
        // 没有生成审批单：审批服务除了登记冻结执行器之外没有被调用
        verify(approvals).registerFrozenToolExecutor(any());
        verifyNoMoreInteractions(approvals);
        // 撤掉规则后同一调用照常执行
        rules.clear();
        try (var ignored = turn("im-turn")) {
            assertFalse(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}").at("/result/isError").asBoolean());
            assertEquals("对账", intake.searchKeyword);
        }
    }

    /** 全局启用了 AI 风险审查时，平台任务轮次同样审查；审查看到的是数字员工自己的调用方身份。 */
    @Test
    void imTurnCallsGoThroughTheAiReviewWhenEnabledGlobally() throws Exception {
        when(governance.getEntity()).thenReturn(governance(true));
        when(aiReviewer.review(eq(McpCallerContext.employee("im-turn", "agent-1")), eq("search_intakes"), eq("INTAKE_READ"),
                isNull(), isNull(), any()))
                .thenReturn(new McpAiRiskReviewer.ReviewOutcome("DENY", "HIGH", "疑似导出客户手机号"));
        try (var ignored = turn("im-turn"); var ignored2 = employee()) {
            String denied = errorTextOf(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}"));
            assertTrue(denied.contains("风控规则") && denied.contains("疑似导出客户手机号"), denied);
            assertNull(intake.searchKeyword);
        }
    }

    /** 转达归属人也要过风控规则：规则拦它时被拒，不发站内信；风控放行时照常转达。 */
    @Test
    void ownerNotificationIsSubjectToRiskRules() throws Exception {
        rules.add(rule("R-003", NOTIFY, "DENY", "转达问题要先联系归属人"));
        try (var ignored = turn("im-turn")) {
            String text = errorTextOf(call(runtime, NOTIFY, NOTIFY_ARGS));
            assertTrue(text.contains("R-003") && text.contains("转达问题要先联系归属人"), text);
            verifyNoInteractions(notifications);
        }
        rules.clear();
        try (var ignored = turn("im-turn")) {
            assertTrue(objectMapper.readTree(resultOf(call(runtime, NOTIFY, NOTIFY_ARGS))).path("notified").asBoolean());
        }
    }

    /** @ 的人或归属人的账号停用、找不到：清单为空，调用一律被拒（连 notify_agent_owner 也是），工具没有执行。 */
    @Test
    void imTurnStopsWhenAnAccountIsNotActive() throws Exception {
        doThrow(new IllegalArgumentException("账号已停用")).when(permissions).requireActiveUser("member");
        assertTurnHasNoTools();

        doThrow(new IllegalArgumentException("用户不存在")).when(permissions).requireActiveUser("member");
        assertTurnHasNoTools();

        doReturn(user(REQUESTER_ID, "member")).when(permissions).requireActiveUser("member");
        doThrow(new IllegalArgumentException("账号已停用")).when(permissions).requireActiveUser("owner");
        assertTurnHasNoTools();

        // 账号恢复后这一轮的工具照常回来
        doReturn(user(OWNER_ID, "owner")).when(permissions).requireActiveUser("owner");
        try (var ignored = turn("im-turn")) {
            assertTrue(listed(runtime).contains("search_intakes"));
            assertFalse(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}").at("/result/isError").asBoolean());
        }
    }

    private void assertTurnHasNoTools() throws Exception {
        try (var ignored = turn("im-turn")) {
            assertEquals(List.of(), listed(runtime));
            for (String tool : List.of("search_intakes", "list_mcp_targets", "create_issue", NOTIFY)) {
                String text = errorTextOf(call(runtime, tool, "{}"));
                assertTrue(text.contains("账号"), tool + "：" + text);
            }
            assertNull(intake.searchKeyword, "被拒的调用没有执行");
            verifyNoInteractions(notifications);
        }
    }

    /** 每次调用的数据范围只按 @ 的人的角色判定：归属人的范围既不放宽也不收紧；每次调用都重新判定。 */
    @Test
    void imTurnDataScopeFollowsTheRequester() throws Exception {
        var narrow = grant(allReadOnlyTools(), Set.of("BL000005"), false);
        var full = fullGrant();
        // @ 的人只能看 BL000005 的测试环境；归属人全部业务线、含生产
        grantRequester(narrow);
        grantOwner(full);
        try (var ignored = turn("im-turn")) {
            String otherLine = errorTextOf(call(runtime, "search_intakes", "{\"keyword\":\"对账\",\"businessLine\":\"BL000012\"}"));
            assertTrue(otherLine.contains("BL000012") && otherLine.contains("@ 的人"), otherLine);
            assertNull(intake.searchKeyword, "被拒的调用没有执行");
            String prod = errorTextOf(call(runtime, "search_intakes",
                    "{\"keyword\":\"对账\",\"businessLine\":\"BL000005\",\"environment\":\"PROD\"}"));
            assertTrue(prod.contains("生产环境"), prod);
            assertNull(intake.searchKeyword, "被拒的调用没有执行");
            // 自己获授的范围内照常执行
            assertFalse(call(runtime, "search_intakes",
                    "{\"keyword\":\"对账\",\"businessLine\":\"BL000005\",\"environment\":\"UAT\"}").at("/result/isError").asBoolean());
            assertEquals("对账", intake.searchKeyword);
        }
        // 反过来：归属人的范围更窄，也不会更严
        grantRequester(full);
        grantOwner(narrow);
        try (var ignored = turn("im-turn")) {
            assertFalse(call(runtime, "search_intakes",
                    "{\"keyword\":\"对账\",\"businessLine\":\"BL000012\",\"environment\":\"PROD\"}").at("/result/isError").asBoolean());
            assertEquals("对账", intake.searchKeyword);
            // 轮次进行中收回授权：下一次调用随即被拒
            grantRequester(narrow);
            assertTrue(errorTextOf(call(runtime, "search_intakes", "{\"keyword\":\"对账\",\"businessLine\":\"BL000012\"}"))
                    .contains("BL000012"));
        }
    }

    /** 数据库工具同样先过 @ 的人的授权，授权拒绝的文案不会被员工数据库调用的固定提示盖掉。 */
    @Test
    void databaseToolsAreAuthorizedByTheRequesterFirst() throws Exception {
        var sql = "{\"targetKey\":\"db\",\"profileKey\":\"ro\",\"sql\":\"select 1\"}";
        grantRequester(grant(minus(allReadOnlyTools(), "run_readonly_query"), null, true));
        try (var ignored = turn("im-turn")) {
            String text = errorTextOf(call(runtime, "run_readonly_query", sql));
            assertTrue(text.contains("run_readonly_query") && text.contains("没有获授"), text);
            assertFalse(text.contains("AGENT_ACCESS_DENIED"), text);
        }
        // 获授之后，员工自己的数据库授权照旧叠加生效（本夹具没有装配数据库网关，所以这一步照旧拒绝）
        grantRequester(fullGrant());
        try (var ignored = turn("im-turn")) {
            assertTrue(errorTextOf(call(runtime, "run_readonly_query", sql)).contains("AGENT_ACCESS_DENIED"));
        }
    }

    /**
     * 数字员工轮次里的调用方是数字员工自己的身份，不伪装成外部调用方：授权照常按 @ 的人的角色判定，
     * 不会按调用方（数字员工，没有账号 id）去取角色获授。
     */
    @Test
    void digitalEmployeeCallerIsAuthorizedByTheRequester() throws Exception {
        grantRequester(grant(minus(allReadOnlyTools(), "search_intakes"), null, true));
        try (var ignored = turn("im-turn"); var ignored2 = employee()) {
            assertFalse(listed(runtime).contains("search_intakes"));
            assertTrue(errorTextOf(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}")).contains("没有获授"));
            assertNull(intake.searchKeyword);
        }
        verify(roles, never()).evaluateForUser(isNull(), any(), any());
        grantRequester(fullGrant());
        try (var ignored = turn("im-turn"); var ignored2 = employee()) {
            assertFalse(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}").at("/result/isError").asBoolean());
            assertEquals("对账", intake.searchKeyword);
        }
    }

    /** 两边的角色都没获授任何只读工具时，只剩转达归属人可用；只读工具不可见也不可调。 */
    @Test
    void ownerNotificationStaysUsableWhenNoReadOnlyToolIsGranted() throws Exception {
        grantRequester(EffectiveRoleGrant.empty());
        try (var ignored = turn("im-turn")) {
            assertEquals(List.of(NOTIFY), listed(runtime));
            assertTrue(errorTextOf(call(runtime, "search_intakes", "{\"keyword\":\"对账\"}")).contains("没有获授"));
            assertNull(intake.searchKeyword);
            assertTrue(objectMapper.readTree(resultOf(call(runtime, NOTIFY, NOTIFY_ARGS))).path("notified").asBoolean());
            verify(notifications).createSystemNotification(eq("owner"), eq("AGENT_INTEGRATION_AGENT"), anyString(), anyString(),
                    isNull(), isNull(), eq("agent-integration-owner-im_001"));
        }
    }

    /** 回归：非平台任务来源的轮次工具清单不变；notify_agent_owner 不出现、调用被拒；不会去查账号和角色获授。 */
    @Test
    void ordinaryTurnsKeepTheirToolList() throws Exception {
        var noTurn = listed(runtime);
        assertEquals(noTurn, runtime.toolNames(), "不带令牌的清单与放开给运行时的清单一致");
        assertFalse(noTurn.contains(NOTIFY), "只对平台任务轮次开放");
        assertTrue(noTurn.containsAll(List.of("sync_gitlab_group_repositories", "create_issue", "update_schedule", "list_issues",
                "memory_save", "get_agent_organization", "assign_subordinate_task", "list_org_tasks")));
        assertTrue(noTurn.stream().noneMatch(CollaborationTools.PERMISSION::containsKey));

        // 带令牌但不是平台任务轮次：清单与不带令牌时相同
        assertEquals(noTurn, listedIn("none"));
        assertEquals(noTurn, listedIn("user-turn"));
        try (var ignored = turn("user-turn")) {
            when(bridge.updateScheduleForChatTurn(null, null, null)).thenReturn(Map.of("enabled", true));
            assertEquals(true, objectMapper.readTree(resultOf(call(runtime, "update_schedule", "{}"))).path("enabled").asBoolean(),
                    "写工具照常执行");
            // notify_agent_owner 在非 AGENT_TASK 轮次里被拒绝
            assertTrue(errorTextOf(call(runtime, NOTIFY, "{\"question\":\"几号上线？\",\"reason\":\"要主人确认\"}"))
                    .contains("只能在平台任务的轮次中调用"));
        }
        try (var ignored = turn("none")) {
            assertTrue(errorTextOf(call(runtime, NOTIFY, "{\"question\":\"几号上线？\",\"reason\":\"要主人确认\"}"))
                    .contains("只能在平台任务的轮次中调用"));
        }
        verifyNoInteractions(notifications);
        verify(permissions, never()).requireActiveUser(any());
        verify(roles, never()).evaluateForUser(any(), any(), any());
    }

    /**
     * REQ-d3447596：平台数字员工上非归属人发起的普通轮次，工具清单只有只读与查询类工具（不含组织关系三个只读工具与受控协作工具）；
     * 直接调用未开放的工具在执行之前被拒，文案固定且不回显参数；归属人与管理员发起的轮次清单不变。
     */
    @Test
    void platformEmployeeTurnsOfOtherUsersAreReadOnly() throws Exception {
        when(agents.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "石浩分身", "{}", true, "owner", 0, AT, AT)
                .withAgentType(AgentDefinitionEntity.PLATFORM));
        when(agents.findActiveRunByToolToken("member-turn")).thenReturn(run("r-member", "c-member", "member"));
        when(agents.findConversation("c-member")).thenReturn(conversation("c-member", AgentConversationEntity.USER, null));
        when(agents.findActiveRunByToolToken("manager-turn")).thenReturn(run("r-manager", "c-manager", "admin"));
        when(agents.findConversation("c-manager")).thenReturn(conversation("c-manager", AgentConversationEntity.USER, null));
        when(permissions.requireActiveUser("admin")).thenReturn(user(13L, "admin"));
        when(permissions.permissionCodes(13L)).thenReturn(List.of("agent:view", "agent:manage"));

        var ordinary = listedIn("user-turn");
        assertEquals(ordinary, listedIn("manager-turn"), "管理员发起的轮次清单不变");

        var readOnly = listedIn("member-turn");
        var catalog = new McpCapabilityCatalog();
        var ownerOnlyReads = Set.of("get_agent_organization", "list_subordinate_reports", "list_org_tasks");
        for (String name : ordinary) {
            boolean expected = catalog.find(name).map(tool -> !tool.writeOperation()).orElse(false) && !ownerOnlyReads.contains(name);
            assertEquals(expected, readOnly.contains(name), name);
        }
        assertTrue(readOnly.containsAll(List.of("list_mcp_targets", "run_readonly_query", "get_intake_detail", "search_intakes",
                "get_knowledge_context", "read_workhub_guide", "list_issues")), "只读与查询类工具照常可用");
        for (String blocked : List.of("update_schedule", "memory_save", "memory_delete", "create_issue",
                "get_agent_organization", "assign_subordinate_task", "list_org_tasks", INBOX)) {
            assertFalse(readOnly.contains(blocked), blocked + " 不应出现在平台数字员工其他使用者的清单里");
        }

        try (var ignored = turn("member-turn")) {
            String text = errorTextOf(call(runtime, "update_schedule", "{\"cron\":\"0 0 9 * * *\",\"instruction\":\"巡检\"}"));
            assertTrue(text.contains("无权操作") && text.contains("update_schedule") && text.contains("只读与查询类"), text);
            assertFalse(text.contains("巡检"), "拒绝文案不回显参数");
            assertTrue(errorTextOf(call(runtime, "create_issue", "{\"title\":\"建单\"}")).contains("无权操作"));
            assertTrue(errorTextOf(call(runtime, "memory_save", "{}")).contains("无权操作"));
            verifyNoInteractions(bridge, memory);
            // 只读工具照常执行（需求检索进到了需求服务）
            var searched = call(runtime, "search_intakes", "{\"keyword\":\"对账\"}");
            assertFalse(searched.at("/result/isError").asBoolean(), searched.at("/result/content/0/text").asText());
            assertEquals("对账", intake.searchKeyword);
        }
        // 新版协议的清单是同一份
        try (var ignored = turn("member-turn")) {
            var modern = objectMapper.readTree(runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{"
                    + MODERN_META + "}}", "2026-07-28", "tools/list", null).body()).at("/result");
            assertEquals(readOnly, names(modern.path("tools")));
        }
    }

    /** 回归：受控协作轮次照旧只能用专用工具；协作的判断在前，不会落到接入平台分支。 */
    @Test
    void controlledCollaborationTurnsAreUnchanged() throws Exception {
        try (var ignored = turn("controlled")) {
            when(collaboration.restrictedTools("controlled")).thenReturn(Optional.of(Set.of(INBOX)));
            when(collaboration.call(eq("controlled"), eq(INBOX), any())).thenReturn(Map.of("visible", 1));
            assertEquals(List.of(INBOX), listed(runtime));
            assertEquals(1, objectMapper.readTree(resultOf(call(runtime, INBOX, "{}"))).path("visible").asInt());
            assertTrue(errorTextOf(call(runtime, "list_mcp_targets", "{}")).contains("受控轮次禁止调用此工具"));
            assertTrue(errorTextOf(call(runtime, "assign_collaboration_item", "{}")).contains("仅限已授权的内部协作轮次"));
            assertTrue(errorTextOf(call(runtime, NOTIFY, "{\"question\":\"q\",\"reason\":\"r\"}")).contains("受控轮次禁止调用此工具"));

            // 失权后：清单为空，一律拒绝
            when(collaboration.restrictedTools("controlled")).thenReturn(Optional.of(Set.of()));
            assertEquals(List.of(), listed(runtime));
            assertTrue(errorTextOf(call(runtime, INBOX, "{}")).contains("仅限已授权的内部协作轮次"));
            assertTrue(errorTextOf(call(runtime, "list_mcp_targets", "{}")).contains("受控轮次"));
        }
        verify(agents, never()).findActiveRunByToolToken("controlled");
        verifyNoInteractions(notifications, roles, permissions);
    }

    /** 回归：外部调用方照旧走角色策略与外部风控入口；带 turn 也不会碰到平台任务轮次的授权；notify_agent_owner 到不了外部调用方。 */
    @Test
    void externalCallersAreUnchanged() throws Exception {
        var authz = mock(McpAuthorizationService.class);
        when(authz.isToolVisible(any(), any())).thenAnswer(call -> !NOTIFY.equals(call.<String>getArgument(1)));
        when(authz.filterCatalogForCaller(any(), any())).thenAnswer(call -> call.getArgument(1));
        // 即使角色策略放行了，处理器自己也拒绝外部身份
        when(authz.authorizeToolCall(any(), anyString(), any(), any()))
                .thenReturn(new McpAuthorizationService.AuthorizedScope("DISCOVERY", null, null));
        runtime.setMcpAuthorizationService(authz);
        var risk = mock(McpRiskGovernanceService.class);
        when(risk.evaluate(any(), anyString(), any(), any(), any(), any())).thenReturn(McpRiskGovernanceService.RiskEvaluation.allow());
        runtime.setMcpRiskGovernanceService(risk);
        try (var ignored = external(); var ignored2 = turn("im-turn")) {
            var listed = listed(runtime);
            assertTrue(listed.contains("list_mcp_targets"));
            assertFalse(listed.contains(NOTIFY));
            assertTrue(listed.stream().noneMatch(CollaborationTools.PERMISSION::containsKey));
            assertFalse(call(runtime, "list_mcp_targets", "{}").at("/result/isError").asBoolean());
            assertTrue(errorTextOf(call(runtime, NOTIFY, "{\"question\":\"q\",\"reason\":\"r\"}")).contains("仅限数字员工的平台任务轮次"));
            verify(authz).authorizeToolCall(any(), eq(NOTIFY), any(), any());
        }
        verify(authz, never()).authorizeImTurnToolCall(any(), any(), any(), any(), any());
        verify(risk).evaluate(any(), eq("list_mcp_targets"), any(), any(), any(), any());
        verify(risk, never()).evaluateForImTurn(any(), any(), any(), any(), any(), any());
        verify(agents, never()).findActiveRunByToolToken(any());
        verify(permissions, never()).requireActiveUser(any());
        verifyNoInteractions(notifications);
    }

    // ---- 请求与断言 ----

    /**
     * 平台任务轮次里的目录类工具只列 @ 的人所属角色看得到的业务线（与外部调用方同一口径）；归属人的范围更宽也不放宽；
     * 人工对话的轮次目录不变。
     */
    @Test
    void imTurnListsOnlyBusinessLinesTheRequestersRoleMaySee() throws Exception {
        var withLines = wire(new McpRuntimeService(twoLineResources(), intake, gitlab));
        grantRequester(grant(allReadOnlyTools(), Set.of("BL000001"), true));
        try (var ignored = turn("im-turn")) {
            var lines = objectMapper.readTree(resultOf(call(withLines, "list_mcp_targets", "{}"))).path("businessLines");
            assertEquals(1, lines.size(), lines.toString());
            assertEquals("BL000001", lines.get(0).path("code").asText());
        }
        try (var ignored = turn("user-turn")) {
            var lines = objectMapper.readTree(resultOf(call(withLines, "list_mcp_targets", "{}"))).path("businessLines");
            assertEquals(2, lines.size(), lines.toString());
        }
    }

    /** 资源目录里有两条业务线的资源服务。 */
    private static McpResourceService twoLineResources() {
        return new McpResourceService(null, null, null, null, null, null) {
            @Override
            public McpCatalogResponse catalog() {
                return new McpCatalogResponse(List.of(Map.of("code", "BL000001", "name", "保费分期"),
                        Map.of("code", "BL000012", "name", "对账中心")), List.of(), List.of(), List.of(), Map.of(), Map.of());
            }
        };
    }

    private static String listRequest() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
    }

    /** 当前请求上下文下的工具名清单。 */
    private List<String> listed(McpRuntimeService runtime) throws Exception {
        return names(runtime.handle(objectMapper.readTree(listRequest())).at("/result/tools"));
    }

    /** 带上指定令牌后的清单，请求上下文随即还原。 */
    private List<String> listedIn(String token) throws Exception {
        try (var ignored = turn(token)) {
            return listed(runtime);
        }
    }

    private static List<String> names(JsonNode tools) {
        var result = new ArrayList<String>();
        tools.forEach(tool -> result.add(tool.path("name").asText()));
        return result;
    }

    private JsonNode call(McpRuntimeService runtime, String tool, String arguments) throws Exception {
        return runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}"));
    }

    private String resultOf(JsonNode response) throws Exception {
        assertFalse(response.at("/result/isError").asBoolean(), response.at("/result/content/0/text").asText());
        return response.at("/result/content/0/text").asText();
    }

    private String errorTextOf(JsonNode response) {
        assertTrue(response.at("/result/isError").asBoolean(), response.at("/result/content/0/text").asText());
        return response.at("/result/content/0/text").asText();
    }

    /** 让之后的请求都带上这一轮的令牌（地址参数 turn）；关闭时还原。 */
    private static AutoCloseable turn(String token) {
        var previous = RequestContextHolder.getRequestAttributes();
        var request = new MockHttpServletRequest();
        request.setParameter("turn", token);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return () -> RequestContextHolder.setRequestAttributes(previous);
    }

    private static AutoCloseable external() {
        var previous = SecurityContextHolder.getContext();
        var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
        auth.setDetails(new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                42L, "reader", "Reader", List.of(), List.of(), "client", "Client", null));
        SecurityContextHolder.getContext().setAuthentication(auth);
        return () -> SecurityContextHolder.setContext(previous);
    }

    /** 数字员工轮次里真实的调用方身份（CLI 带着本轮令牌调用平台 MCP）。 */
    private static AutoCloseable employee() {
        var previous = SecurityContextHolder.getContext();
        var auth = UsernamePasswordAuthenticationToken.authenticated("workhub-agent", null, List.of());
        auth.setDetails(McpCallerContext.employee("im-turn", "agent-1"));
        SecurityContextHolder.getContext().setAuthentication(auth);
        return () -> SecurityContextHolder.setContext(previous);
    }

    // ---- 授权与风控的夹具 ----

    /** 角色策略对获授了全部只读分组的角色给出的视图：全部只读工具，外加自动带上的审批回查；全部业务线，含生产环境。 */
    private static Set<String> allReadOnlyTools() {
        var tools = new HashSet<>(new McpCapabilityCatalog().externalReadOnlyToolNames());
        tools.add(APPROVAL_RESULT);
        return tools;
    }

    private static Set<String> minus(Set<String> tools, String... removed) {
        var rest = new HashSet<>(tools);
        rest.removeAll(List.of(removed));
        return rest;
    }

    private static EffectiveRoleGrant fullGrant() {
        return grant(allReadOnlyTools(), null, true);
    }

    /** 角色获授视图：获授的工具、可访问的业务线（null 表示全部业务线）、是否允许生产环境。 */
    private static EffectiveRoleGrant grant(Set<String> tools, Set<String> lines, boolean prod) {
        boolean everyLine = lines == null;
        return new EffectiveRoleGrant(true, List.of("ROLE"), List.of(), Set.copyOf(tools), everyLine,
                everyLine ? Set.of() : Set.copyOf(lines), prod);
    }

    /** @ 的人（member，账号 11）的角色获授。 */
    private void grantRequester(EffectiveRoleGrant grant) {
        when(roles.evaluateForUser(REQUESTER_ID, "member", TIER)).thenReturn(grant);
    }

    /** 归属人（owner，账号 12）的角色获授。 */
    private void grantOwner(EffectiveRoleGrant grant) {
        when(roles.evaluateForUser(OWNER_ID, "owner", TIER)).thenReturn(grant);
    }

    private void grantBoth(EffectiveRoleGrant grant) {
        grantRequester(grant);
        grantOwner(grant);
    }

    /** 全局治理配置：外部 MCP 开放与外部写操作都关着（平台任务轮次不看它们），AI 风险审查按参数。 */
    private static McpGovernanceConfigEntity governance(boolean aiRiskReviewEnabled) {
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(false);
        config.setExternalWriteEnabled(false);
        config.setAiRiskReviewEnabled(aiRiskReviewEnabled);
        return config;
    }

    private static McpRiskRuleEntity rule(String code, String tool, String action, String reason) {
        var rule = new McpRiskRuleEntity();
        rule.setRuleCode(code);
        rule.setRuleName("规则" + code);
        rule.setEnabled(true);
        rule.setPriority(10);
        rule.setToolPattern(tool);
        rule.setEnvironmentPattern("*");
        rule.setClientTier("*");
        rule.setAction(action);
        rule.setApprovalMode("SELF_CONFIRM");
        rule.setReasonTemplate(reason);
        return rule;
    }

    private static SysUserEntity user(Long id, String name) {
        var user = new SysUserEntity();
        user.setId(id);
        user.setUserName(name);
        user.setStatus("ACTIVE");
        return user;
    }

    // ---- 轮次夹具 ----

    private static AgentConversationEntity conversation(String id, String source, String sourceRef) {
        return new AgentConversationEntity(id, "agent-1", "标题", null, null, 0, "member", 0, AT, AT, source, sourceRef);
    }

    private static AgentRunEntity run(String id, String conversationId, String requestedBy) {
        return new AgentRunEntity(id, "agent-1", "system:" + id, requestedBy, "{}", "{}", "{}", "RUNNING", 0, 0, false,
                "owner", AT.plusMinutes(10), null, null, null, 0, AT, AT, conversationId, "m-" + id, "turn-" + id);
    }

    private static final class EmptyResourceService extends McpResourceService {
        EmptyResourceService() {
            super(null, null, null, null, null, null);
        }

        @Override
        public McpCatalogResponse catalog() {
            return new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
        }
    }

    /** 需求服务替身：记下检索词和详情读取次数，证明工具有没有真的执行到。 */
    private static final class EmptyIntakeService extends IntakeService {
        String searchKeyword;
        int detailCalls;

        EmptyIntakeService() {
            super(null, null, null, null, null, null, null, null, null, null);
        }

        @Override
        public IntakeDetailResponse detail(Long id, String operatorUserName, boolean recordView) {
            detailCalls++;
            return null;
        }

        @Override
        public List<IntakeSummaryResponse> search(String approvalCode, String requirementName, String keyword, int limit) {
            this.searchKeyword = keyword;
            return List.of();
        }
    }

    /** 记下同步请求有没有被执行到。 */
    private static final class RecordingGitlabService extends GitlabRepositoryService {
        String syncedBusinessLine;

        RecordingGitlabService() {
            super(null, null, null);
        }

        @Override
        public GitlabRepositoryBundle resolveAndFetchGroup(String businessLine) {
            this.syncedBusinessLine = businessLine;
            return null;
        }
    }
}
