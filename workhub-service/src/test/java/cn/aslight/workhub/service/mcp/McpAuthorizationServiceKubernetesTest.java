package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.service.mcp.McpAuthorizationService.AuthorizedScope;
import cn.aslight.workhub.service.mcp.McpRolePolicyService.EffectiveRoleGrant;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-78c9b901：K8s 只读工具与数据库、服务器目标同一口径——角色获授工具，并且看得到目标的业务线与环境；
 * 目标不是公共资源，看不到的业务线不出现在目录里。外部调用方与平台任务轮次共用这段校验。
 */
class McpAuthorizationServiceKubernetesTest {
    private static final String LINE = "BL000005";
    private static final String OTHER_LINE = "BL000006";
    private static final String STATUS = McpCapabilityCatalog.K8S_WORKLOAD_STATUS_TOOL;
    private static final String EVENTS = McpCapabilityCatalog.K8S_EVENTS_TOOL;
    private static final String LOGS = McpCapabilityCatalog.K8S_POD_LOGS_TOOL;
    private static final Set<String> K8S_TOOLS = Set.of(STATUS, EVENTS, LOGS);
    private static final McpCallerContext READER = new McpCallerContext(
            McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
            42L, "reader", "Reader", List.of(), List.of(), "client", "Client", null);

    private final McpGovernanceConfigService governance = mock(McpGovernanceConfigService.class);
    private final McpRolePolicyService roles = mock(McpRolePolicyService.class);
    private final McpCapabilityCatalog capabilities = new McpCapabilityCatalog();
    private final McpAuthorizationService auth = new McpAuthorizationService(governance, roles, capabilities,
            mock(AttachmentMapper.class), mock(IntakeMapper.class));
    /** 智能柜在测试和生产各有一个 K8s 目标，物流平台有一个测试目标。 */
    private final McpResourceCatalog resourceCatalog = new McpResourceCatalog(
            List.of(new McpResourceCatalog.BusinessLine(LINE, "智能柜", null, null, null, true),
                    new McpResourceCatalog.BusinessLine(OTHER_LINE, "物流平台", null, null, null, true)),
            List.of(new McpResourceCatalog.Environment("TEST", "测试", false, true),
                    new McpResourceCatalog.Environment("PROD", "生产", true, true)),
            List.of(), List.of(), Map.of(), Map.of(),
            List.of(kubernetes("bl000005-test-k8s-test-ol", LINE, "TEST"),
                    kubernetes("bl000005-prod-k8s-prod-ol", LINE, "PROD"),
                    kubernetes("bl000006-test-k8s-test-ol", OTHER_LINE, "TEST")));

    @Test
    void kubernetesToolsFormTheirOwnReadOnlyCapabilityGroup() {
        for (String tool : K8S_TOOLS) {
            var metadata = capabilities.resolveOrDefault(tool);
            assertEquals(McpCapabilityGroup.K8S_READ, metadata.capabilityGroup(), tool);
            assertFalse(metadata.writeOperation(), tool);
            assertFalse(metadata.internalAgentOnly(), tool);
            assertTrue(capabilities.externalReadOnlyToolNames().contains(tool), tool);
        }
        assertEquals(K8S_TOOLS, capabilities.toolsInGroups(List.of("K8S_READ")));
    }

    @Test
    void catalogHidesKubernetesTargetsOutsideTheGrant() {
        when(governance.getEntity()).thenReturn(config(true, false));
        when(roles.evaluateForUser(42L, "reader", McpCallerContext.ClientTier.INTERNAL_CLIENT))
                .thenReturn(grant(K8S_TOOLS, Set.of(LINE), false));

        var visible = auth.filterCatalogForCaller(READER, resourceCatalog);

        assertEquals(List.of("bl000005-test-k8s-test-ol"),
                visible.kubernetesTargets().stream().map(McpResourceCatalog.KubernetesTarget::key).toList());
        // 没获授时整个目录为空，K8s 目标也一样
        when(roles.evaluateForUser(42L, "reader", McpCallerContext.ClientTier.INTERNAL_CLIENT))
                .thenReturn(EffectiveRoleGrant.empty());
        assertTrue(auth.filterCatalogForCaller(READER, resourceCatalog).kubernetesTargets().isEmpty());
        // 内部调用方不过滤
        assertEquals(3, auth.filterCatalogForCaller(null, resourceCatalog).kubernetesTargets().size());
    }

    @Test
    void k8sCallsAreScopedToTheTargetsBusinessLineAndEnvironment() {
        when(governance.getEntity()).thenReturn(config(true, false));
        var grant = grant(K8S_TOOLS, Set.of(LINE), false);
        when(roles.evaluateForUser(42L, "reader", McpCallerContext.ClientTier.INTERNAL_CLIENT)).thenReturn(grant);

        var scope = auth.authorizeToolCall(READER, LOGS, args("targetKey", "bl000005-test-k8s-test-ol",
                "workload", "ol-gateway"), resourceCatalog);

        assertEquals(new AuthorizedScope("K8S_READ", LINE, "TEST"), scope);
        assertDenied(() -> auth.authorizeToolCall(READER, LOGS, args("targetKey", "bl000006-test-k8s-test-ol"), resourceCatalog),
                "当前角色无权访问 K8s 目标: bl000006-test-k8s-test-ol");
        // 生产目标：未获授生产环境的角色读不到，哪怕业务线看得见（与数据库、服务器目标同一道生产校验）
        assertDenied(() -> auth.authorizeToolCall(READER, EVENTS, args("targetKey", "bl000005-prod-k8s-prod-ol"), resourceCatalog),
                "当前角色未获授生产环境访问权限");
        // 工具没获授：根本到不了目标判定
        assertDenied(() -> auth.authorizeToolCall(READER, "run_readonly_query", args("targetKey", "bl000005-test-k8s-test-ol"),
                resourceCatalog), "未获授 MCP 工具权限");
    }

    @Test
    void imTurnCallsFollowTheSameTargetRule() {
        var requester = grant(K8S_TOOLS, Set.of(OTHER_LINE), false);
        var owner = grant(K8S_TOOLS, null, true);

        var scope = auth.authorizeImTurnToolCall(requester, owner, STATUS, args("targetKey", "bl000006-test-k8s-test-ol"),
                resourceCatalog);
        assertEquals(new AuthorizedScope("K8S_READ", OTHER_LINE, "TEST"), scope);
        var denied = assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> auth.authorizeImTurnToolCall(requester, owner, LOGS, args("targetKey", "bl000005-test-k8s-test-ol"),
                        resourceCatalog));
        assertTrue(denied.getMessage().contains("当前角色无权访问 K8s 目标"), denied.getMessage());
    }

    private static void assertDenied(Runnable call, String fragment) {
        var denied = assertThrows(org.springframework.security.access.AccessDeniedException.class, call::run);
        assertTrue(denied.getMessage().contains(fragment), denied.getMessage());
    }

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

    private static McpResourceCatalog.KubernetesTarget kubernetes(String key, String line, String environment) {
        return new McpResourceCatalog.KubernetesTarget(key, 7L, "测试集群", List.of(line), environment, "K8s 目标", "test-ol",
                "https://rancher.example.com/k8s/clusters/c-1", null, List.of("ol-gateway"),
                List.of(new McpResourceCatalog.KubernetesProfile("diagnostic", 200, 10, 65536, 50)));
    }

    private static ObjectNode args(String... pairs) {
        var node = JsonNodeFactory.instance.objectNode();
        for (int index = 0; index < pairs.length; index += 2) {
            node.put(pairs[index], pairs[index + 1]);
        }
        return node;
    }
}
