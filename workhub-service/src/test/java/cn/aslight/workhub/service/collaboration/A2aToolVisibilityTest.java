package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.service.agent.AgentCliProcessProbe;
import cn.aslight.workhub.service.agent.AgentRunStore;
import cn.aslight.workhub.service.agent.AgentToolData;
import cn.aslight.workhub.service.agent.A2aTasks;
import cn.aslight.workhub.service.agent.PlatformAgentToolPolicy;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.IntakeService;
import cn.aslight.workhub.service.mcp.McpAuthorizationService;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import cn.aslight.workhub.service.mcp.McpResourceService;
import cn.aslight.workhub.service.mcp.McpRuntimeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static cn.aslight.workhub.model.collaboration.A2a.SENT;
import static cn.aslight.workhub.service.collaboration.A2aTools.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 内部工具登记（REQ-79894896 T-13）：五个 A2A 委派工具由平台 MCP 登记，只在数字员工的对话轮次里可见可调；
 * 委派开关关闭时不登记；回报会话、A2A 任务会话、受控协作轮次与外部调用者都看不到、调不到。
 */
class A2aToolVisibilityTest extends A2aDelegationTestBase {
    static final List<String> OTHER_FOUR = List.of(LIST, GET, SUPPLY, CANCEL);
    private final ObjectMapper mcp = new ObjectMapper();
    FakeA2aPeer peer;
    AgentDefinitionResponse worker;
    AgentRunEntity turn;

    @BeforeEach
    void ready() throws Exception {
        open(false, true, true, "");
        peer = new FakeA2aPeer();
        registerPeer(peer, true);
        worker = agent("外联专员", OWNER, List.of(test));
        turn = useToken(startTurn(worker, OWNER));
        grant(worker, true, true, List.of("task", "alert-summary"), 20);
    }

    @AfterEach
    void stopPeer() { peer.close(); }

    /** 平台 MCP 运行时：装上真实的委派服务与 A2A 任务服务，业务目录为空。 */
    private McpRuntimeService runtime() {
        var runtime = new McpRuntimeService(new EmptyResources(), new NoIntake(), new NoRepositories());
        runtime.setA2aDelegations(delegations);
        runtime.setA2aSwitches(properties, switches);
        runtime.setA2aTasks(new A2aTasks(mapper, a2a, new AgentRunStore(mapper, json, access, new AgentToolData(json), providers,
                mock(AgentCliProcessProbe.class)), access, providers, json, manager));
        return runtime;
    }

    private JsonNode list(McpRuntimeService runtime) throws Exception {
        return runtime.handle(mcp.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).at("/result/tools");
    }

    private JsonNode call(McpRuntimeService runtime, String tool, String arguments) throws Exception {
        return runtime.handle(mcp.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":" + arguments + "}}"));
    }

    private static List<String> names(JsonNode tools) {
        return java.util.stream.StreamSupport.stream(tools.spliterator(), false).map(node -> node.path("name").asText()).toList();
    }

    private static JsonNode toolNamed(JsonNode tools, String name) {
        return java.util.stream.StreamSupport.stream(tools.spliterator(), false).filter(node -> name.equals(node.path("name").asText())).findFirst().orElseThrow();
    }

    private String errorText(JsonNode response) {
        assertTrue(response.at("/result/isError").asBoolean(), response.toString());
        return response.at("/result/content/0/text").asText();
    }

    private void assertFailed(JsonNode response, String expected) {
        assertTrue(response.has("error") || response.at("/result/isError").asBoolean(), response.toString());
        assertTrue(response.toString().contains(expected), response.toString());
    }

    @Test
    void toolsAreNotRegisteredWhileTheDelegationSwitchIsOff() throws Exception {
        open(false, true, false, "");
        var runtime = runtime();
        int requests = peer.requests.size();
        assertTrue(runtime.toolNames().stream().noneMatch(A2aTools.ALL::contains));
        var tools = list(runtime);
        assertTrue(names(tools).stream().noneMatch(A2aTools.ALL::contains));
        assertTrue(names(tools).contains("list_mcp_targets"));
        // 开关关闭后即使有人照着名字调用，也不会到达委派服务，更不会触达对端。
        for (String tool : A2aTools.ALL) assertFailed(call(runtime, tool, "{\"taskId\":\"" + id() + "\"}"), "未知 MCP 工具");
        assertEquals(requests, peer.requests.size());
        assertEquals(0, delegations());
        // 服务未装配时同样不登记。
        var bare = new McpRuntimeService(new EmptyResources(), new NoIntake(), new NoRepositories());
        bare.setA2aSwitches(properties, switches);
        assertTrue(bare.toolNames().stream().noneMatch(A2aTools.ALL::contains));
    }

    @Test
    void toolsAreRegisteredWithSchemasAndAnnotationsInsideAnOrdinaryTurn() throws Exception {
        var runtime = runtime();
        var tools = list(runtime);
        for (String tool : A2aTools.ALL) assertTrue(names(tools).contains(tool), tool);
        var delegate = toolNamed(tools, DELEGATE);
        assertEquals("[\"peer\"]", delegate.at("/inputSchema/required").toString());
        assertEquals("object", delegate.at("/inputSchema/properties/input/type").asText());
        assertEquals("string", delegate.at("/inputSchema/properties/peer/type").asText());
        assertEquals("string", delegate.at("/inputSchema/properties/text/type").asText());
        assertEquals("string", delegate.at("/inputSchema/properties/skill/type").asText());
        assertEquals(4, delegate.at("/inputSchema/properties").size());
        assertFalse(delegate.at("/annotations/readOnlyHint").asBoolean(true));
        assertFalse(delegate.at("/annotations/destructiveHint").asBoolean(true));
        assertTrue(delegate.at("/description").asText().contains("本轮最多 5 个"));
        assertTrue(delegate.at("/description").asText().contains("员工与操作者由当前轮次确定"));
        assertTrue(delegate.at("/description").asText().contains("脱敏"));
        var listTool = toolNamed(tools, LIST);
        assertTrue(listTool.at("/annotations/readOnlyHint").asBoolean());
        assertEquals(1, listTool.at("/inputSchema/properties/limit/minimum").asInt());
        assertEquals(50, listTool.at("/inputSchema/properties/limit/maximum").asInt());
        for (String tool : List.of(GET, SUPPLY, CANCEL)) assertEquals("[\"taskId\"]", toolNamed(tools, tool).at("/inputSchema/required").toString());
        assertTrue(toolNamed(tools, GET).at("/annotations/readOnlyHint").asBoolean());
        assertFalse(toolNamed(tools, SUPPLY).at("/annotations/readOnlyHint").asBoolean(true));
        assertFalse(toolNamed(tools, SUPPLY).at("/annotations/destructiveHint").asBoolean(true));
        assertFalse(toolNamed(tools, CANCEL).at("/annotations/readOnlyHint").asBoolean(true));
        assertTrue(toolNamed(tools, CANCEL).at("/annotations/destructiveHint").asBoolean());
        assertEquals("object", toolNamed(tools, SUPPLY).at("/inputSchema/properties/input/type").asText());
        // 五个工具都没有指名员工或操作者的参数；查询是只读的。
        for (String tool : A2aTools.ALL)
            for (String key : List.of("agentId", "operator", "user", "requestedBy", "onBehalfOf"))
                assertFalse(toolNamed(tools, tool).at("/inputSchema/properties").has(key), tool + "." + key);
        assertTrue(toolNamed(tools, SUPPLY).at("/description").asText().contains("INPUT_REQUIRED"));
        assertTrue(toolNamed(tools, CANCEL).at("/description").asText().contains("尚未结束"));
        assertTrue(toolNamed(tools, LIST).at("/description").asText().contains("只能看本员工发起的"));
        assertTrue(runtime.toolNames().containsAll(A2aTools.ALL));
    }

    @Test
    void callsAreForwardedToTheDelegationServiceWithTheArgumentsUnchanged() throws Exception {
        var runtime = runtime();
        var sent = call(runtime, DELEGATE, "{\"peer\":\"" + ALIAS + "\",\"text\":\"请汇总本周的告警\"}");
        assertFalse(sent.at("/result/isError").asBoolean(), sent.toString());
        assertEquals(SENT, mcp.readTree(sent.at("/result/content/0/text").asText()).path("status").asText());
        assertEquals(1, peer.sends());
        assertEquals("请汇总本周的告警", peer.messages.getFirst().path("parts").path(0).path("text").asText());
        // 参数原样转交：指名员工的参数由委派服务拒绝，对端收不到请求。
        assertTrue(errorText(call(runtime, DELEGATE, "{\"peer\":\"" + ALIAS + "\",\"text\":\"再来一项\",\"agentId\":\"someone\"}"))
                .contains("delegate_a2a_task 不接受参数 agentId：员工与操作者由当前轮次确定"));
        assertEquals(1, peer.sends());
        var listed = call(runtime, LIST, "{}");
        assertFalse(listed.at("/result/isError").asBoolean(), listed.toString());
        assertEquals(1, mcp.readTree(listed.at("/result/content/0/text").asText()).path("count").asInt());
    }

    @Test
    void delegateToolIsHiddenInReportConversationsAndOutsideATurn() throws Exception {
        var runtime = runtime();
        // 回报会话只读：delegate_a2a_task 不列出、调用被拒；查询与补交仍可用。
        var report = conversations.startPatrolTurn(worker.id(), "A2A_REPORT", id(), "A2A 委派已完成：" + ALIAS, "结果", OWNER, null);
        useToken(activate(report.run().id()));
        var tools = names(list(runtime));
        assertFalse(tools.contains(DELEGATE));
        assertTrue(tools.containsAll(OTHER_FOUR));
        assertFailed(call(runtime, DELEGATE, "{\"peer\":\"" + ALIAS + "\",\"text\":\"再帮忙做一项\"}"), "A2A 回报会话内不能再发起委派");
        assertEquals(0, peer.sends());
        assertFalse(call(runtime, LIST, "{}").at("/result/isError").asBoolean());
        // 不在轮次里（没有令牌）：delegate_a2a_task 不列出；其余四个可见，但调用会被委派服务拒绝。
        clearToken();
        tools = names(list(runtime));
        assertFalse(tools.contains(DELEGATE));
        assertTrue(tools.containsAll(OTHER_FOUR));
        assertTrue(errorText(call(runtime, LIST, "{}")).contains("list_a2a_tasks 工具只能在数字员工的对话轮次中调用"));
        assertTrue(errorText(call(runtime, DELEGATE, "{\"peer\":\"" + ALIAS + "\",\"text\":\"x\"}")).contains("delegate_a2a_task 工具只能在数字员工的对话轮次中调用"));
        assertEquals(0, peer.sends());
        // 系统来源的会话（这里是带来源引用的定时轮次）里不能发起：工具不列出，强行调用也被服务拒绝。
        var system = conversations.startPatrolTurn(worker.id(), "SCHEDULE", "plan-1", "定时巡检", "内容", OWNER, null);
        useToken(activate(system.run().id()));
        assertFalse(names(list(runtime)).contains(DELEGATE));
        assertEquals("当前会话不能发起委派", errorText(call(runtime, DELEGATE, "{\"peer\":\"" + ALIAS + "\",\"text\":\"x\"}")));
        // A2A 任务会话只放行服务允许的平台工具：委派工具不在其中，列不出也调不到。
        jdbc.update("update pm_agent_conversation set source='A2A_TASK',source_ref=? where id=?", "task-1", turn.conversationId());
        useToken(turn);
        assertTrue(names(list(runtime)).stream().noneMatch(A2aTools.ALL::contains));
        for (String tool : A2aTools.ALL) assertFailed(call(runtime, tool, "{}"), "A2A 任务轮次未放行此工具");
        jdbc.update("update pm_agent_conversation set source='USER',source_ref=null where id=?", turn.conversationId());
        assertEquals(0, peer.sends());
    }

    @Test
    void externalCallersCannotSeeOrCallTheDelegationToolsEvenWithATurnToken() throws Exception {
        var runtime = runtime();
        var audit = mock(McpAuditLogger.class);
        // 这两个装配入口只对 service.mcp 包开放，测试按字段名装入。
        ReflectionTestUtils.setField(runtime, "gatewayAuditLogger", audit);
        var authz = mock(McpAuthorizationService.class);
        runtime.setMcpAuthorizationService(authz);
        when(authz.isToolVisible(any(), any())).thenReturn(true);
        var previous = RequestContextHolder.getRequestAttributes();
        var security = SecurityContextHolder.getContext();
        try {
            // 外部身份带着真实轮次的令牌也不行：令牌不能借给外部调用者。
            var request = new MockHttpServletRequest();
            request.setParameter("turn", turn.toolToken());
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
            for (var type : List.of(McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.CallerType.EXTERNAL_PAT)) {
                var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
                auth.setDetails(new McpCallerContext(type, McpCallerContext.ClientTier.INTERNAL_CLIENT, 42L,
                        "reader", "Reader", List.of(), List.of(), "client", "Client", null));
                SecurityContextHolder.getContext().setAuthentication(auth);
                var tools = names(list(runtime));
                assertTrue(tools.stream().noneMatch(A2aTools.ALL::contains), tools.toString());
                assertTrue(tools.contains("list_mcp_targets"));
                for (String tool : A2aTools.ALL)
                    assertFailed(call(runtime, tool, "{\"peer\":\"" + ALIAS + "\",\"text\":\"x\"}"), "A2A 委派工具仅限数字员工在对话轮次内调用");
            }
            // 在通用授权之前拒绝，外部审计按高风险记录拒绝。
            verify(audit, times(10)).record(argThat(row -> A2aTools.ALL.contains(row.get("tool"))
                    && "HIGH".equals(row.get("riskLevel")) && "DENIED".equals(row.get("decision")) && "FAILED".equals(row.get("status"))));
            verify(authz, never()).authorizeToolCall(any(), argThat(A2aTools.ALL::contains), any(), any());
            assertEquals(0, peer.sends());
            assertEquals(0, delegations());
        } finally {
            SecurityContextHolder.setContext(security);
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    @Test
    void controlledCollaborationTurnsCannotSeeOrCallTheDelegationTools() throws Exception {
        var runtime = runtime();
        var tools = mock(CollaborationTools.class);
        when(tools.enabled()).thenReturn(true);
        ReflectionTestUtils.setField(runtime, "collaboration", new StaticListableBeanFactory(Map.of("collaboration", tools)).getBeanProvider(CollaborationTools.class));
        useRawToken("controlled");
        when(tools.restrictedTools("controlled")).thenReturn(Optional.of(Set.of("list_collaboration_inbox")));
        // 受控轮次只列放行的协作工具。
        assertEquals(List.of("list_collaboration_inbox"), names(list(runtime)));
        for (String tool : A2aTools.ALL) assertFailed(call(runtime, tool, "{\"peer\":\"" + ALIAS + "\",\"text\":\"x\"}"), "受控轮次禁止调用此工具");
        verify(tools, never()).call(any(), any(), any());
        // 没有放行任何工具的受控轮次：清单为空，委派工具同样调不到。
        useRawToken("strict");
        when(tools.restrictedTools("strict")).thenReturn(Optional.of(Set.of()));
        assertEquals(List.of(), names(list(runtime)));
        assertFailed(call(runtime, GET, "{\"taskId\":\"" + id() + "\"}"), "受控轮次禁止调用此工具");
        assertEquals(0, peer.sends());
        assertEquals(0, delegations());
    }

    @Test
    void a2aAndPlatformRestrictionsAreBothAppliedToListingAndCalling() throws Exception {
        var runtime = runtime();
        var tasks = mock(A2aTasks.class);
        var policy = mock(PlatformAgentToolPolicy.class);
        runtime.setA2aTasks(tasks);
        runtime.setPlatformAgentToolPolicy(policy);
        useRawToken("narrow-a2a");
        when(tasks.toolAllowance("narrow-a2a")).thenReturn(Optional.of(Set.of("list_mcp_targets", "read_workhub_guide")));
        when(policy.restrictedTools("narrow-a2a")).thenReturn(Optional.of(Set.of("list_mcp_targets", "get_knowledge_context")));
        when(policy.denialText("read_workhub_guide")).thenReturn("平台员工无此权限");
        assertEquals(List.of("list_mcp_targets"), names(list(runtime)));
        assertFailed(call(runtime, "get_knowledge_context", "{}"), "A2A 任务轮次未放行此工具");
        assertFailed(call(runtime, "read_workhub_guide", "{}"), "平台员工无此权限");
        assertFalse(call(runtime, "list_mcp_targets", "{}").at("/result/isError").asBoolean());
        when(tasks.toolAllowance("narrow-a2a")).thenReturn(Optional.of(Set.of()));
        assertTrue(names(list(runtime)).isEmpty());
        assertFailed(call(runtime, "list_mcp_targets", "{}"), "A2A 任务轮次未放行此工具");
        assertEquals(0, peer.sends());
    }

    @Test
    void catalogListsTheDelegationToolsAsInternalOnly() {
        var catalog = new McpCapabilityCatalog();
        for (String tool : A2aTools.ALL) {
            assertTrue(catalog.isInternalOnly(tool), tool);
            var metadata = catalog.find(tool).orElseThrow();
            assertEquals(McpCapabilityGroup.INTERNAL_AGENT_ONLY, metadata.capabilityGroup(), tool);
        }
        for (String tool : List.of(DELEGATE, SUPPLY, CANCEL)) {
            assertTrue(catalog.isWriteTool(tool), tool);
            assertEquals("HIGH", catalog.find(tool).orElseThrow().defaultRiskLevel(), tool);
        }
        for (String tool : List.of(LIST, GET)) {
            assertFalse(catalog.isWriteTool(tool), tool);
            assertEquals("LOW", catalog.find(tool).orElseThrow().defaultRiskLevel(), tool);
        }
        assertTrue(catalog.externalReadOnlyToolNames().stream().noneMatch(A2aTools.ALL::contains));
        var group = catalog.groupSummaries().stream().filter(summary -> summary.code().equals("INTERNAL_AGENT_ONLY")).findFirst().orElseThrow();
        assertTrue(group.internalAgentOnly());
        assertTrue(group.tools().stream().map(tool -> tool.toolName()).collect(Collectors.toSet()).containsAll(A2aTools.ALL));
    }

    /** 业务目录为空的平台 MCP 资源服务。 */
    private static final class EmptyResources extends McpResourceService {
        EmptyResources() { super(null, null, null, null, null, null); }

        @Override
        public McpCatalogResponse catalog() {
            return new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
        }
    }

    private static final class NoIntake extends IntakeService {
        NoIntake() { super(null, null, null, null, null, null, null, null, null, null); }
    }

    private static final class NoRepositories extends GitlabRepositoryService {
        NoRepositories() { super(null, null, null); }
    }
}
