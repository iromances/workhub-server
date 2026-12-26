package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.im.ImTurnToolPolicy;
import cn.aslight.workhub.service.mcp.McpAuthorizationService.AuthorizedScope;
import cn.aslight.workhub.service.mcp.McpRolePolicyService.EffectiveRoleGrant;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3：平台任务轮次每次调用工具前按 @ 的人（发起人）的角色授权（{@link McpAuthorizationService#authorizeImTurnToolCall}）。
 * 两个角色都必须获授这个工具；数据范围只按发起人的 grant 判定，归属人的 grant 既不放宽也不收紧；
 * 不看「外部 MCP 开放」总开关。能力目录用真实的，治理配置与数据访问用替身。
 */
class McpAuthorizationServiceImTurnTest {
    private static final String LINE = "BL000005";
    private static final String OTHER_LINE = "BL000012";
    private static final String QUERY = "run_readonly_query";
    private static final String SEARCH = "search_intakes";
    private static final String READ_LOGS = "read_service_logs";
    private static final String ATTACHMENT = "get_intake_attachment";
    private static final String REPOSITORY_READ = "read_repository_text_file";
    /** 两个角色都可以调用这几个只读工具。 */
    private static final Set<String> READ_TOOLS = Set.of(QUERY, SEARCH, READ_LOGS);
    private static final McpCallerContext OUTSIDER = new McpCallerContext(
            McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
            42L, "reader", "Reader", List.of(), List.of(), "client", "Client", null);

    private final McpGovernanceConfigService governance = mock(McpGovernanceConfigService.class);
    private final McpRolePolicyService roles = mock(McpRolePolicyService.class);
    private final AttachmentMapper attachments = mock(AttachmentMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final McpCapabilityCatalog catalog = new McpCapabilityCatalog();
    private final McpAuthorizationService auth = new McpAuthorizationService(governance, roles, catalog, attachments, intakes);
    /** 两条业务线、测试与生产两个环境，各有库目标和服务器目标。 */
    private final McpResourceCatalog resourceCatalog = new McpResourceCatalog(
            List.of(new McpResourceCatalog.BusinessLine(LINE, "保费分期", null, null, null, true),
                    new McpResourceCatalog.BusinessLine(OTHER_LINE, "对账中心", null, null, null, true)),
            List.of(new McpResourceCatalog.Environment("UAT", "测试", false, true),
                    new McpResourceCatalog.Environment("PROD", "生产", true, true)),
            List.of(database("line-uat-db", LINE, "UAT"), database("line-prod-db", LINE, "PROD"),
                    database("other-uat-db", OTHER_LINE, "UAT")),
            List.of(server("line-uat-server", LINE, "UAT"), server("other-uat-server", OTHER_LINE, "UAT")),
            Map.of(), Map.of());

    /** 「外部 MCP 开放」总开关关着：外部调用方照旧被挡；平台任务轮次的入口不读这份配置。 */
    @Test
    void masterSwitchOffDoesNotBlockImTurnCalls() {
        when(governance.getEntity()).thenReturn(config(false, false));
        var grant = grant(READ_TOOLS, Set.of(LINE), false);

        var scope = call(grant, grant, QUERY, args("targetKey", "line-uat-db", "sql", "select 1"));

        assertEquals(new AuthorizedScope("DATABASE_READ", LINE, "UAT"), scope);
        verify(governance, never()).getEntity();
        var outside = assertThrows(AccessDeniedException.class,
                () -> auth.authorizeToolCall(OUTSIDER, QUERY, args(), resourceCatalog));
        assertTrue(outside.getMessage().contains("总开关已关闭"), outside.getMessage());
    }

    /** 发起人未获授这个工具 → 拒绝；归属人未获授 → 拒绝；未授权或缺失的 grant 同样拒绝。文案只带工具名。 */
    @Test
    void bothRolesMustBeGrantedTheTool() {
        var has = grant(Set.of(SEARCH), null, true);
        var lacks = grant(Set.of("get_intake_detail"), null, true);

        var requesterDenied = assertThrows(AccessDeniedException.class,
                () -> call(lacks, has, SEARCH, args("keyword", "对账")));
        assertTrue(requesterDenied.getMessage().contains("@ 的人"), requesterDenied.getMessage());
        var ownerDenied = assertThrows(AccessDeniedException.class,
                () -> call(has, lacks, SEARCH, args("keyword", "对账")));
        assertTrue(ownerDenied.getMessage().contains("归属人"), ownerDenied.getMessage());
        assertDenied(() -> call(EffectiveRoleGrant.empty(), has, SEARCH, args("keyword", "对账")), "未获授");
        assertDenied(() -> call(has, EffectiveRoleGrant.empty(), SEARCH, args("keyword", "对账")), "未获授");
        assertDenied(() -> call(null, has, SEARCH, args("keyword", "对账")), "未获授");
        assertDenied(() -> call(has, null, SEARCH, args("keyword", "对账")), "未获授");
        assertFalse(requesterDenied.getMessage().contains("对账"), "不回显参数");
    }

    /** 两边都获授时通过，范围按本次调用的参数解析。 */
    @Test
    void bothGrantedPassesAndReturnsTheScope() {
        var requester = grant(READ_TOOLS, Set.of(LINE), false);
        var owner = grant(READ_TOOLS, null, true);

        assertEquals(new AuthorizedScope("DATABASE_READ", LINE, "UAT"),
                call(requester, owner, QUERY, args("targetKey", "line-uat-db", "sql", "select 1")));
        assertEquals(new AuthorizedScope("INTAKE_READ", LINE, "UAT"),
                call(requester, owner, SEARCH, args("keyword", "对账", "businessLine", LINE, "environment", "uat")));
        assertEquals(new AuthorizedScope("INTAKE_READ", null, null),
                call(requester, owner, SEARCH, args("keyword", "对账")));
    }

    /** 数据范围只看 @ 的人：归属人的范围再宽（全部业务线、含生产）也不放宽。 */
    @Test
    void dataScopeFollowsTheRequesterEvenWhenTheOwnerIsBroader() {
        var requester = grant(READ_TOOLS, Set.of(LINE), false);
        var broadOwner = grant(READ_TOOLS, null, true);

        assertDenied(() -> call(requester, broadOwner, SEARCH, args("keyword", "对账", "businessLine", OTHER_LINE)), "业务线");
        assertDenied(() -> call(requester, broadOwner, SEARCH,
                args("keyword", "对账", "businessLine", LINE, "environment", "PROD")), "生产环境");
        assertDenied(() -> call(requester, broadOwner, QUERY, args("targetKey", "line-prod-db", "sql", "select 1")), "生产环境");
        assertDenied(() -> call(requester, broadOwner, QUERY, args("targetKey", "other-uat-db", "sql", "select 1")), "数据库目标");
        assertDenied(() -> call(requester, broadOwner, READ_LOGS, args("targetKey", "other-uat-server")), "服务器目标");
        // 自己获授的范围内照常通过
        assertEquals(LINE, call(requester, broadOwner, QUERY, args("targetKey", "line-uat-db", "sql", "select 1")).businessLineCode());
    }

    /** 归属人的范围比 @ 的人窄也不会更严：范围只按发起人判定，归属人的 grant 只是工具获授的门槛。 */
    @Test
    void dataScopeIsNotTightenedByANarrowerOwner() {
        var broadRequester = grant(READ_TOOLS, null, true);
        var narrowOwner = grant(READ_TOOLS, Set.of(LINE), false);

        assertEquals(OTHER_LINE, call(broadRequester, narrowOwner, SEARCH,
                args("keyword", "对账", "businessLine", OTHER_LINE, "environment", "PROD")).businessLineCode());
        assertEquals("PROD", call(broadRequester, narrowOwner, QUERY, args("targetKey", "line-prod-db", "sql", "select 1")).environmentCode());
    }

    /** 需求附件按 @ 的人的业务线校验：归属人全都能看也不放宽，归属人看不到也不收紧。 */
    @Test
    void intakeAttachmentsAreCheckedAgainstTheRequestersBusinessLines() {
        stubAttachmentOf(OTHER_LINE);
        var readerOfOtherLine = grant(Set.of(ATTACHMENT), Set.of(OTHER_LINE), false);
        var readerOfLineOnly = grant(Set.of(ATTACHMENT), Set.of(LINE), false);

        assertDenied(() -> call(readerOfLineOnly, grant(Set.of(ATTACHMENT), null, true), ATTACHMENT, args("attachmentId", "5")),
                "无权读取该需求附件");
        assertEquals(new AuthorizedScope("INTAKE_READ", OTHER_LINE, null),
                call(readerOfOtherLine, readerOfLineOnly, ATTACHMENT, args("attachmentId", "5")));
    }

    /** 代码读取按 @ 的人的业务线和环境校验；归属人的范围不参与。 */
    @Test
    void repositoryReadsAreCheckedAgainstTheRequestersLineAndEnvironment() {
        var noProd = grant(Set.of(REPOSITORY_READ), Set.of(LINE), false);
        var broad = grant(Set.of(REPOSITORY_READ), null, true);

        assertDenied(() -> call(noProd, broad, REPOSITORY_READ, args("businessLineCode", LINE, "environmentCode", "PROD")), "代码");
        assertDenied(() -> call(noProd, broad, REPOSITORY_READ, args("businessLineCode", OTHER_LINE, "environmentCode", "UAT")), "代码");
        assertEquals(new AuthorizedScope("GIT_REPO_READ", LINE, "UAT"),
                call(noProd, broad, REPOSITORY_READ, args("businessLineCode", LINE, "environmentCode", "UAT")));
        assertEquals(new AuthorizedScope("GIT_REPO_READ", OTHER_LINE, "PROD"),
                call(broad, noProd, REPOSITORY_READ, args("businessLineCode", OTHER_LINE, "environmentCode", "PROD")));
    }

    /** 写工具与内部专用工具直接拒绝，即使两边的角色都放开了；不读附件和需求。 */
    @Test
    void writeAndInternalOnlyToolsAreDenied() {
        var liberal = grant(Set.of("create_issue", "update_schedule", "list_issues", ImTurnToolPolicy.NOTIFY_OWNER_TOOL), null, true);

        assertDenied(() -> call(liberal, liberal, "create_issue", args("title", "x")), "只读工具");
        for (String internal : List.of("update_schedule", "list_issues", ImTurnToolPolicy.NOTIFY_OWNER_TOOL)) {
            var denied = assertThrows(AccessDeniedException.class, () -> call(liberal, liberal, internal, args()));
            assertEquals("工具 " + internal + " 仅限 WorkHub 数字员工内部调用", denied.getMessage());
        }
        verifyNoInteractions(attachments, intakes, governance, roles);
    }

    /** 只读查询：两个角色都含数据库只读分组时通过，范围取自目标。 */
    @Test
    void readonlyQueryPassesWhenBothGrantsHoldDatabaseRead() {
        var both = grant(catalog.toolsInGroups(List.of("DATABASE_READ")), Set.of(LINE), false);

        assertEquals(new AuthorizedScope("DATABASE_READ", LINE, "UAT"),
                call(both, both, QUERY, args("targetKey", "line-uat-db", "profileKey", "ro", "sql", "select 1")));
        // 生产库目标：角色不允许生产环境时拒绝
        assertDenied(() -> call(both, both, QUERY, args("targetKey", "line-prod-db", "sql", "select 1")), "生产环境");
    }

    /** 回归：外部调用方与数字员工自己的轮次仍走原来的入口，平台任务轮次的入口也不碰角色策略服务。 */
    @Test
    void otherCallersKeepTheirOwnEntry() {
        when(governance.getEntity()).thenReturn(config(true, false));
        when(roles.evaluateForUser(42L, "reader", McpCallerContext.ClientTier.INTERNAL_CLIENT)).thenReturn(EffectiveRoleGrant.empty());

        // 外部调用方：总开关开着，但角色没有任何客户端授权 → 拒绝并提示去配置角色策略
        assertDenied(() -> auth.authorizeToolCall(OUTSIDER, SEARCH, args("keyword", "对账"), resourceCatalog), "未配置 MCP 客户端授权");
        // 数字员工的普通轮次（内部调用方）不经角色校验，行为不变
        assertEquals(new AuthorizedScope("INTAKE_READ", LINE, "UAT"), auth.authorizeToolCall(
                McpCallerContext.employee("run-1", "agent-1"), SEARCH,
                args("keyword", "对账", "businessLine", LINE, "environment", "UAT"), resourceCatalog));

        var grant = grant(READ_TOOLS, null, true);
        call(grant, grant, QUERY, args("targetKey", "line-uat-db", "sql", "select 1"));
        verify(roles).evaluateForUser(any(), any(), any());
    }

    /** 目录按给定的 grant 过滤（外部调用方与平台任务轮次共用）：只留获授的业务线、允许的环境和其中的目标；未授权的 grant 得到空目录。 */
    @Test
    void catalogIsNarrowedToTheGivenGrant() {
        var narrow = auth.filterCatalogForGrant(grant(READ_TOOLS, Set.of(LINE), false), resourceCatalog);
        assertEquals(List.of(LINE), narrow.businessLines().stream().map(McpResourceCatalog.BusinessLine::code).toList());
        assertEquals(List.of("UAT"), narrow.environments().stream().map(McpResourceCatalog.Environment::code).toList());
        assertEquals(List.of("line-uat-db"), narrow.databaseTargets().stream().map(McpResourceCatalog.DatabaseTarget::key).toList());
        assertEquals(List.of("line-uat-server"), narrow.serverTargets().stream().map(McpResourceCatalog.ServerTarget::key).toList());

        var everything = auth.filterCatalogForGrant(grant(READ_TOOLS, null, true), resourceCatalog);
        assertEquals(2, everything.businessLines().size());
        assertEquals(2, everything.environments().size());
        assertEquals(3, everything.databaseTargets().size());
        assertEquals(2, everything.serverTargets().size());

        var none = auth.filterCatalogForGrant(EffectiveRoleGrant.empty(), resourceCatalog);
        assertTrue(none.businessLines().isEmpty() && none.environments().isEmpty());
        assertTrue(none.databaseTargets().isEmpty() && none.serverTargets().isEmpty());
        assertNull(auth.filterCatalogForGrant(grant(READ_TOOLS, null, true), null));
        // grant 由调用方给出，过滤目录不再去查角色策略和治理配置
        verifyNoInteractions(roles, governance);
    }

    // ---- 夹具 ----

    private AuthorizedScope call(EffectiveRoleGrant requester, EffectiveRoleGrant owner, String tool, ObjectNode arguments) {
        return auth.authorizeImTurnToolCall(requester, owner, tool, arguments, resourceCatalog);
    }

    private static void assertDenied(Executable call, String fragment) {
        var denied = assertThrows(AccessDeniedException.class, call);
        assertTrue(denied.getMessage().contains(fragment), denied.getMessage());
    }

    /** 角色获授视图：获授的工具、可访问的业务线（null 表示全部业务线）、是否允许生产环境。 */
    private static EffectiveRoleGrant grant(Set<String> tools, Set<String> lines, boolean prod) {
        boolean everyLine = lines == null;
        return new EffectiveRoleGrant(true, List.of("ROLE"), List.of(), Set.copyOf(tools), everyLine,
                everyLine ? Set.of() : Set.copyOf(lines), prod);
    }

    private static McpGovernanceConfigEntity config(boolean externalEnabled, boolean writeEnabled) {
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(externalEnabled);
        config.setExternalWriteEnabled(writeEnabled);
        return config;
    }

    private static McpResourceCatalog.DatabaseTarget database(String key, String line, String environment) {
        return new McpResourceCatalog.DatabaseTarget(key, line, List.of(line), environment, "业务库", "系统",
                null, null, 0, null, null, null, null, null);
    }

    private static McpResourceCatalog.ServerTarget server(String key, String line, String environment) {
        return new McpResourceCatalog.ServerTarget(key, line, List.of(line), environment, "应用服务器", "系统",
                null, null, 0, null, null, null, null, null, null, null);
    }

    /** 需求 9（属于 line）的附件 5。 */
    private void stubAttachmentOf(String line) {
        var attachment = new AttachmentEntity();
        attachment.setId(5L);
        attachment.setBizType(AttachmentService.INTAKE_ATTACHMENT);
        attachment.setBizId(9L);
        when(attachments.findById(5L)).thenReturn(attachment);
        var intake = new IntakeRecordEntity();
        intake.setId(9L);
        intake.setBusinessLineCode(line);
        when(intakes.findById(9L)).thenReturn(intake);
    }

    private static ObjectNode args(String... pairs) {
        var node = JsonNodeFactory.instance.objectNode();
        for (int index = 0; index < pairs.length; index += 2) {
            node.put(pairs[index], pairs[index + 1]);
        }
        return node;
    }
}
