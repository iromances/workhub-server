package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.collaboration.A2aStore;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentMemoryData;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.collaboration.A2a;
import cn.aslight.workhub.model.collaboration.A2a.Caller;
import cn.aslight.workhub.model.collaboration.A2a.Task;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.collaboration.A2aProperties;
import cn.aslight.workhub.service.collaboration.A2aProtocol.Rejected;
import cn.aslight.workhub.service.collaboration.A2aSupport;
import cn.aslight.workhub.service.collaboration.CollaborationRules;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * REQ-79894896：外部系统经 A2A 入口交给数字员工的任务。沿用组织关系的测试基座：真实迁移、生产 Mapper 与 Spring 事务，
 * 不连接业务数据库、不调用 AI。alice 是员工归属人，bob 是服务的经办人（不是归属人），viewer 只读。
 */
class A2aTasksTest extends AgentOrgTestBase {
    private static final String INPUT = """
            {"type":"object","required":["businessLine","environment","days"],"additionalProperties":false,"properties":{
              "businessLine":{"type":"string","minLength":1,"maxLength":32},
              "environment":{"type":"string","enum":["DEV","TEST","PROD"]},
              "days":{"type":"integer","minimum":1,"maximum":90}}}""";
    private static final String OUTPUT = """
            {"type":"object","required":["total"],"additionalProperties":false,"properties":{
              "total":{"type":"integer","minimum":0}}}""";
    private static final String VALID_INPUT = "{\"businessLine\":\"BL000001\",\"environment\":\"TEST\",\"days\":7}";

    @TempDir Path root;

    private A2aStore a2a;
    private AiProviderConfigService providers;
    private A2aTasks tasks;
    private AgentDefinitionResponse worker;
    private String serviceId;
    private String credentialId;

    @BeforeEach
    void a2a() throws Exception {
        try (var connection = jdbc.getDataSource().getConnection()) {
            A2aTestSchema.apply(connection);
        }
        a2a = new A2aStore(jdbc);
        providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.getEnabledById(1L)).thenReturn(provider);
        tasks = new A2aTasks(mapper, a2a, store, access, providers, json, manager, clock);
        tasks.setConversations(conversations);
        workbench.setA2aTasks(tasks);
        ReflectionTestUtils.setField(access, "a2aTasks", tasks);
        worker = agent("A2A 巡检员", "alice", List.of(test, prod));
        serviceId = service(worker, true, true, "[]");
        credentialId = credential(100);
    }

    // ---- 受理 ----

    @Test
    void textTaskStartsOneTurnForANonOwnerOperatorAndReplaysTheSameMessage() {
        var task = tasks.accept(caller(), service(), text("m-1", "汇总上周告警"));
        assertEquals(SUBMITTED, task.status());
        var conversation = mapper.findConversation(task.conversationId());
        assertEquals(AgentConversationEntity.A2A_TASK, conversation.source());
        assertEquals(task.id(), conversation.sourceRef());
        var run = mapper.findRun(task.runId());
        assertEquals("QUEUED", run.status());
        assertEquals("bob", run.requestedBy(), "发起人是服务的经办人");
        assertEquals(List.of(test), json.readValue(run.specificationJson(), AgentRunSpec.class).scopes());
        String message = messageTexts(task.conversationId()).getFirst();
        assertTrue(message.contains("外部系统") && message.contains("汇总上周告警"), message);

        // 同一消息号、同样的内容（空白不同也算相同）：返回同一个任务，员工只运行一轮。
        var replay = tasks.accept(caller(), service(), json.readTree("""
                { "message" : { "messageId" : "m-1" , "role" : "ROLE_USER" ,
                  "parts" : [ { "text" : "汇总上周告警" } ] } }
                """));
        assertEquals(task.id(), replay.id());
        assertEquals(1, count("pm_agent_run", "conversation_id", task.conversationId()));
        assertEquals(1, a2a.count("select count(*) from pm_a2a_task"));
        // 同一消息号、不同内容：409。
        var conflict = assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), text("m-1", "别的内容")));
        assertEquals("MESSAGE_CONFLICT", conflict.reason);
        assertEquals(409, conflict.http);
    }

    @Test
    void messagesThatBreakTheContractAreRejectedWithoutAnyEffect() {
        for (String body : List.of(
                "{\"message\":{\"messageId\":\"a\",\"parts\":[{\"text\":\"x\"}]}}",                                  // 缺 role
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"x\"}]}}",           // role 不是 ROLE_USER
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"x\"},{\"text\":\"y\"}]}}", // 多个 Part
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"x\"}],\"taskId\":\"t\"}}",    // 任务内续接
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"x\"}],\"contextId\":\"c\"}}", // 任务内续接
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"x\",\"agentId\":\"agg\"}]}}",  // 指定员工
                "{\"agentId\":\"agg\",\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"x\"}]}}",  // 指定员工
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"x\"}],\"scope\":\"PROD\"}}",    // 指定范围
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"data\":{}},{\"text\":\"x\"}]}}",
                "{\"message\":{\"messageId\":\"a\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"   \"}]}}",           // 空文本
                "{\"message\":{\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"x\"}]}}")) {                            // 缺消息号
            var rejected = assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), json.readTree(body)), body);
            assertEquals("REQUEST_REJECTED", rejected.reason, body);
        }
        assertEquals("REQUEST_REJECTED", assertThrows(Rejected.class,
                () -> tasks.accept(caller(), service(), text("x".repeat(101), "汇总"))).reason);
        assertEquals("REQUEST_REJECTED", assertThrows(Rejected.class,
                () -> tasks.accept(caller(), service(), text("a", "字".repeat(12_001)))).reason);
        assertEquals(0, a2a.count("select count(*) from pm_a2a_task"));
        assertEquals(0, mapper.countRunsByAgent(worker.id()));
    }

    @Test
    void modeAndSkillAreCheckedBeforeAnythingIsQueued() {
        jdbc.update("update pm_a2a_service set allow_text=false where id=?", serviceId);
        assertEquals("MODE_NOT_ALLOWED", assertThrows(Rejected.class,
                () -> tasks.accept(caller(), service(), text("m", "汇总"))).reason);
        assertEquals("SKILL_NOT_FOUND", assertThrows(Rejected.class,
                () -> tasks.accept(caller(), service(), data("m", "no-such-skill", VALID_INPUT))).reason);
        skill("no-such-skill", false);
        assertEquals("SKILL_NOT_FOUND", assertThrows(Rejected.class,
                () -> tasks.accept(caller(), service(), data("m", "no-such-skill", VALID_INPUT))).reason);
        skill("alert-summary", true);
        var invalid = assertThrows(Rejected.class, () -> tasks.accept(caller(), service(),
                data("m", "alert-summary", "{\"businessLine\":\"BL000001\",\"environment\":\"UAT\",\"days\":0}")));
        assertEquals("INPUT_INVALID", invalid.reason);
        assertEquals(400, invalid.http);
        assertTrue(invalid.details.toString().contains("environment"), invalid.details.toString());
        assertTrue(invalid.details.toString().contains("days"), invalid.details.toString());
        assertEquals("INPUT_INVALID", assertThrows(Rejected.class, () -> tasks.accept(caller(), service(),
                data("m", "alert-summary", "{\"businessLine\":\"" + "x".repeat(2048) + "\",\"environment\":\"TEST\",\"days\":7}"))).reason);
        assertEquals("INPUT_INVALID", assertThrows(Rejected.class,
                () -> tasks.accept(caller(), service(), data("m", "alert-summary", "{\"businessLine\":\"" + "x".repeat(64) + "\"}"))).reason,
                "不符合输入约定");
        assertEquals("REQUEST_REJECTED", assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), json.readTree("""
                {"message":{"messageId":"m","role":"ROLE_USER","parts":[{"data":{"skill":"alert-summary","input":{},"agentId":"x"}}]}}
                """))).reason, "data 只能含 skill 与 input 两个键");
        assertEquals(0, a2a.count("select count(*) from pm_a2a_task"));
    }

    @Test
    void structuredTaskPassesTheConventionToTheEmployee() {
        skill("alert-summary", true);
        var task = tasks.accept(caller(), service(), data("m-9", "alert-summary", VALID_INPUT));
        assertEquals(DATA, task.mode());
        assertEquals("alert-summary", task.skillId());
        String message = messageTexts(task.conversationId()).getFirst();
        assertTrue(message.contains("alert-summary") && message.contains("\"days\":7") && message.contains("只输出一个"), message);
        assertTrue(message.contains("\"total\":{\"type\":\"integer\",\"minimum\":0}"), "输出约定原样交给员工");
    }

    @Test
    void quotaExhaustionAndUnavailableEmployeeLeaveNoTaskBehind() {
        jdbc.update("update pm_a2a_credential set daily_quota=1 where id=?", credentialId);
        var audit = mock(SystemAuditService.class);
        tasks.setAudit(audit);
        tasks.accept(caller(), service(), text("m-1", "第一件"));
        var exhausted = assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), text("m-2", "第二件")));
        assertEquals("QUOTA_EXHAUSTED", exhausted.reason);
        assertEquals(429, exhausted.http);
        assertEquals(1, a2a.count("select count(*) from pm_a2a_task"));
        // 配额用尽留一条操作日志，操作者是凭据的名称，结果是 DENIED。
        String credentialName = jdbc.queryForObject("select name from pm_a2a_credential where id=?", String.class, credentialId);
        verify(audit).operation(eq("credential/" + credentialName), eq("agent:a2a:task"), eq("QUOTA_EXHAUSTED"), eq("A2A_CREDENTIAL"),
                eq(credentialId), isNull(), anyString(), eq("DENIED"), isNull(), isNull());
        // 隔天配额恢复：配额按 UTC 日计。
        clock.advance(86_400);
        tasks.accept(caller(), service(), text("m-2", "第二件"));
        assertEquals(2, a2a.count("select count(*) from pm_a2a_task"));
        // 员工不可用（AI 接入已停用）：503，不留下任务。配额先放开，免得先撞上配额。
        jdbc.update("update pm_a2a_credential set daily_quota=100 where id=?", credentialId);
        when(providers.getEnabledById(1L)).thenThrow(new IllegalArgumentException("AI 接入配置不存在或已停用"));
        var unavailable = assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), text("m-3", "第三件")));
        assertEquals("UNAVAILABLE", unavailable.reason);
        assertEquals(503, unavailable.http);
        assertEquals(2, a2a.count("select count(*) from pm_a2a_task"));
    }

    @Test
    void revokedExpiredOrUnauthorizedCredentialsAreRejected() {
        jdbc.update("update pm_a2a_credential set revoked_at=? where id=?", utc(), credentialId);
        assertEquals(401, assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), text("m", "汇总"))).http);
        jdbc.update("update pm_a2a_credential set revoked_at=null, expires_at=? where id=?", utc().minusSeconds(1), credentialId);
        assertEquals(401, assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), text("m", "汇总"))).http);
        jdbc.update("update pm_a2a_credential set expires_at=? where id=?", utc().plusDays(1), credentialId);
        jdbc.update("delete from pm_a2a_credential_service where credential_id=?", credentialId);
        var denied = assertThrows(Rejected.class, () -> tasks.accept(caller(), service(), text("m", "汇总")));
        assertEquals("REQUEST_REJECTED", denied.reason);
        assertEquals(403, denied.http);
    }

    // ---- 准入复核、记忆与工具边界 ----

    @Test
    void executionRechecksTheTaskTheServiceAndTheScope() {
        var task = tasks.accept(caller(), service(), text("m-1", "汇总"));
        var run = activate(task.runId());
        assertTrue(tasks.delegated(store.context(run)), "经办人不是归属人，也按任务与服务准入");
        var configuration = json.readValue(run.configurationJson(), AgentConfiguration.class);
        var wrongScope = new AgentToolContext(run.id(), run.agentId(), run.requestedBy(), configuration,
                new AgentRunSpec("汇总", List.of(prod), null));
        assertEquals("本轮范围与 A2A 任务不符",
                assertThrows(AccessDeniedException.class, () -> tasks.delegated(wrongScope)).getMessage());
        jdbc.update("update pm_a2a_service set enabled=false where id=?", serviceId);
        assertThrows(AccessDeniedException.class, () -> tasks.delegated(store.context(run)));
        jdbc.update("update pm_a2a_service set enabled=true where id=?", serviceId);
        jdbc.update("update pm_a2a_task set status='CANCELED' where id=?", task.id());
        assertThrows(AccessDeniedException.class, () -> tasks.delegated(store.context(run)));
        // 不在 A2A 任务里的轮次不受影响。
        clearToken();
        var plain = startTurn(worker, "alice");
        assertFalse(tasks.delegated(store.context(plain)));
    }

    @Test
    void dispatchIsAdmittedByTaskAndServiceNotByOwnership() {
        assertThrows(IllegalArgumentException.class, () -> conversations.startPatrolTurn(worker.id(),
                AgentConversationEntity.A2A_TASK, "no-such-task", "标题", "内容", "bob", test));
        assertEquals(0, mapper.countRunsByAgent(worker.id()));
        var task = tasks.accept(caller(), service(), text("m-1", "汇总"));
        jdbc.update("update pm_a2a_task set status='WORKING' where id=?", task.id());
        assertEquals("本轮范围与 A2A 任务不符", assertThrows(IllegalArgumentException.class, () -> conversations.startPatrolTurn(
                worker.id(), AgentConversationEntity.A2A_TASK, task.id() + ":1", "重试", "内容", "bob", prod)).getMessage());
        assertEquals("A2A 任务的发起人与轮次发起人不符", assertThrows(IllegalArgumentException.class, () -> conversations.startPatrolTurn(
                worker.id(), AgentConversationEntity.A2A_TASK, task.id() + ":1", "重试", "内容", "alice", test)).getMessage());
        // 任务仍在 SUBMITTED 时不能借重试来源再起一轮。
        jdbc.update("update pm_a2a_task set status='SUBMITTED' where id=?", task.id());
        assertEquals("A2A 任务不在待重试状态", assertThrows(IllegalArgumentException.class, () -> conversations.startPatrolTurn(
                worker.id(), AgentConversationEntity.A2A_TASK, task.id() + ":1", "重试", "内容", "bob", test)).getMessage());
        // 同一来源追加轮次走原有准入（这里是受控协作的拒绝），不能沿用任务准入。
        assertThrows(RuntimeException.class, () -> conversations.startPatrolTurn(
                worker.id(), AgentConversationEntity.A2A_TASK, task.id(), "重复", "内容", "bob", test));
        assertEquals(1, mapper.countRunsByAgent(worker.id()));
        // 经办人没有任务执行权限时入队被拒，任务不留下。
        jdbc.update("update pm_a2a_service set operator_user='viewer' where id=?", serviceId);
        var denied = assertThrows(AccessDeniedException.class, () -> tasks.accept(caller(), service(), text("m-2", "汇总")));
        assertEquals("缺少权限: agent:task:operate", denied.getMessage());
        assertEquals(1, a2a.count("select count(*) from pm_a2a_task"));
    }

    @Test
    void bothSourcesRunWithoutBusinessMemory() throws Exception {
        skill("alert-summary", true);
        // 先给员工放一条业务记忆，再看 A2A 轮次读不读得到。
        var workspace = mock(AgentWorkspaceService.class);
        when(workspace.configuredRoot()).thenReturn(root);
        try (var versions = new AgentMemoryStore(mapper, access, workspace, json, clock, transaction)) {
            new AgentMemoryService(versions, new AgentMemoryRuntime(versions, new AgentMemoryGrants(versions), store))
                    .create(worker.id(), new AgentMemoryEntryResponse.CreateRequest("probe", "", null, "memory-marker-7f3a"), "alice");
        }
        var task = tasks.accept(caller(), service(), data("m-1", "alert-summary", VALID_INPUT));
        var conversation = mapper.findConversation(task.conversationId());
        assertEquals(AgentMemoryData.Mode.NONE, mapper.memoryContext(task.runId()).memoryMode());
        assertEquals(AgentMemoryData.Mode.NONE, AgentMemoryPolicy.mode(conversation, mapper.findAgent(worker.id()), "bob", test));
        var report = new AgentConversationEntity(UUID.randomUUID().toString(), worker.id(), "回报", null, null, 0, "alice", 0, utc(), utc(),
                AgentConversationEntity.A2A_REPORT, "delegation-1");
        assertEquals(AgentMemoryData.Mode.NONE, AgentMemoryPolicy.mode(report, mapper.findAgent(worker.id()), "alice", null));
        // 真实跑一轮：员工已有的业务记忆读不到，轮次里写下的记忆也不发布。
        try (var versions = new AgentMemoryStore(mapper, access, workspace, json, clock, transaction)) {
            var runtime = new AgentMemoryRuntime(versions, new AgentMemoryGrants(versions), store);
            var memory = new AgentMemoryService(versions, runtime);
            var run = activate(task.runId());
            try (var turn = runtime.open(run, store.context(run), "API", "guide")) {
                assertFalse(turn.selection("probe 里记了什么", 40).contains("memory-marker-7f3a"));
                assertTrue(turn.workspace("ZCODE", false));
                var memoryDir = AgentMemoryFiles.nativeDirectory(turn.root());
                Files.createDirectories(memoryDir);
                Files.writeString(memoryDir.resolve("leak.md"), "written-by-a2a-turn");
                turn.finish(() -> store.finishChat(run.id(), run.ownerToken(), "{\"total\":0}", null, null, null));
            }
            assertEquals(List.of("memory-marker-7f3a"),
                    memory.list(worker.id(), "alice").stream().map(AgentMemoryEntryResponse::content).toList());
        }
        tasks.afterTurn(task.runId());
        assertEquals(COMPLETED, a2a.task(task.id(), false).status());
    }

    @Test
    void toolAllowanceEqualsTheServiceAllowlistAndNeverIncludesDelegationTools() {
        assertTrue(tasks.toolAllowance(null).isEmpty());
        var plain = startTurn(worker, "alice");
        useToken(plain);
        assertTrue(tasks.toolAllowance(plain.toolToken()).isEmpty(), "普通轮次不受 A2A 约束");
        assertFalse(tasks.reportConversation(plain.toolToken()));
        var task = tasks.accept(caller(), service(), text("m-1", "汇总"));
        var run = activate(task.runId());
        assertEquals(Optional.of(Set.of()), tasks.toolAllowance(run.toolToken()), "默认不放行任何工具");
        jdbc.update("update pm_a2a_service set allowed_tools_json=? where id=?",
                "[\"list_mcp_targets\",\"delegate_a2a_task\",\"list_a2a_tasks\"]", serviceId);
        assertEquals(Optional.of(Set.of("list_mcp_targets")), tasks.toolAllowance(run.toolToken()));
        assertFalse(tasks.reportConversation(run.toolToken()));
        jdbc.update("update pm_a2a_service set enabled=false where id=?", serviceId);
        assertEquals(Optional.of(Set.of()), tasks.toolAllowance(run.toolToken()), "服务停用后在途轮次立即收回工具");
        jdbc.update("update pm_a2a_service set enabled=true where id=?", serviceId);
        jdbc.update("update pm_a2a_task set cancel_requested=true where id=?", task.id());
        assertEquals(Optional.of(Set.of()), tasks.toolAllowance(run.toolToken()), "已申请取消的任务不再放行工具");
        jdbc.update("update pm_a2a_task set cancel_requested=false, status='FAILED' where id=?", task.id());
        assertEquals(Optional.of(Set.of()), tasks.toolAllowance(run.toolToken()), "轮次尚在途时也必须按任务终态收回工具");
    }

    // ---- 收尾 ----

    @Test
    void aCompletedTextTaskCarriesTheMaskedReply() {
        var task = tasks.accept(caller(), service(), text("m-1", "汇总"));
        clock.advance(1);
        var run = activate(task.runId());
        transaction.executeWithoutResult(status -> store.finishChat(run.id(), owner(run.id()),
                "上周共处理告警 12 条，负责人手机 13800138000。测试账号 password=Test@123。", null, null, null));
        assertEquals(SUBMITTED, a2a.task(task.id(), false).status(), "收尾前任务仍未结束");
        assertEquals(WORKING, tasks.current(tasks.read(task.id())).status(), "读取时按运行的实际状态显示为 WORKING");
        tasks.afterTurn(run.id());
        var done = a2a.task(task.id(), false);
        assertEquals(COMPLETED, done.status());
        assertTrue(done.result().contains("上周共处理告警 12 条"), done.result());
        assertFalse(done.result().contains("13800138000"), "回复里的手机号在离开 WorkHub 前被屏蔽");
        assertFalse(done.result().contains("Test@123"), "回复里凭据样式的字符串在离开 WorkHub 前被屏蔽：" + done.result());
        assertNotNull(done.finishedAt());
        assertEquals(List.of("ACCEPTED", "COMPLETED"), events(task.id()));
        tasks.afterTurn(run.id());
        assertEquals(List.of("ACCEPTED", "COMPLETED"), events(task.id()), "重复触发只收尾一次");
    }

    @Test
    void structuredResultsAreMaskedBeforeDelivery() {
        skill("with-phone", true, """
                {"type":"object","required":["total","phone"],"additionalProperties":false,"properties":{
                  "total":{"type":"integer","minimum":0},"phone":{"type":"string"}}}""");
        var task = tasks.accept(caller(), service(), data("m-1", "with-phone", VALID_INPUT));
        var run = activate(task.runId());
        transaction.executeWithoutResult(status -> store.finishChat(run.id(), owner(run.id()),
                "{\"total\": 3, \"phone\": \"13800138000\"}", null, null, null));
        tasks.afterTurn(run.id());
        var done = a2a.task(task.id(), false);
        assertEquals(COMPLETED, done.status());
        assertEquals("{", done.result().substring(0, 1));
        assertFalse(done.result().contains("13800138000"), done.result());
        assertEquals(3, json.readTree(done.result()).path("total").asInt());
    }

    @Test
    void emptyReplyAndFailedRunBecomeFailedWithReasons() {
        var empty = tasks.accept(caller(), service(), text("m-1", "空回复"));
        jdbc.update("update pm_agent_run set status='COMPLETED', result_text='  ' where id=?", empty.runId());
        tasks.reconcile();
        var failed = a2a.task(empty.id(), false);
        assertEquals(FAILED, failed.status());
        assertEquals(EMPTY_RESULT, failed.errorReason());

        clock.advance(1);
        var broken = tasks.accept(caller(), service(), text("m-2", "执行失败"));
        var run = activate(broken.runId());
        clock.advance(1);
        transaction.executeWithoutResult(status -> store.finish(run.id(), owner(run.id()), "FAILED", null, "模型调用失败"));
        tasks.afterTurn(run.id());
        failed = a2a.task(broken.id(), false);
        assertEquals(FAILED, failed.status());
        assertEquals(RUN_FAILED, failed.errorReason());
        assertTrue(failed.errorText().contains("模型调用失败"));
        assertEquals(List.of("ACCEPTED", "FAILED"), events(broken.id()));
    }

    @Test
    void aStructuredResultIsValidatedAndRetriedOnlyOnce() {
        skill("alert-summary", true);
        var task = tasks.accept(caller(), service(), data("m-1", "alert-summary", VALID_INPUT));
        var first = activate(task.runId());
        transaction.executeWithoutResult(status -> store.finishChat(first.id(), owner(first.id()), "上周没有告警。", null, null, null));
        tasks.afterTurn(first.id());
        var retried = a2a.task(task.id(), false);
        assertEquals(WORKING, retried.status(), "第一次不符合约定：任务保持 WORKING");
        assertEquals(1, retried.retries());
        assertNotNull(retried.retryRunId());
        var retry = mapper.findRun(retried.retryRunId());
        assertEquals("QUEUED", retry.status());
        var retryConversation = mapper.findConversation(retry.conversationId());
        assertNotEquals(task.conversationId(), retryConversation.id(), "重试新开一个会话");
        assertEquals(task.id() + ":1", retryConversation.sourceRef());
        assertTrue(messageTexts(retryConversation.id()).getFirst().contains("没有通过输出约定的校验"));
        assertTrue(events(task.id()).contains("RETRY_REQUESTED"));
        // 重试仍不符合：FAILED INVALID_RESULT，不再重试。
        var retryRun = activate(retry.id());
        jdbc.update("update pm_a2a_service set allowed_tools_json=? where id=?", "[\"list_mcp_targets\"]", serviceId);
        assertEquals(Optional.of(Set.of("list_mcp_targets")), tasks.toolAllowance(retryRun.toolToken()),
                "重试轮次可使用仍然生效的服务授权");
        transaction.executeWithoutResult(status ->
                store.finishChat(retryRun.id(), owner(retryRun.id()), "{\"days\":\"seven\"}", null, null, null));
        tasks.afterTurn(retryRun.id());
        var failed = a2a.task(task.id(), false);
        assertEquals(FAILED, failed.status());
        assertEquals(INVALID_RESULT, failed.errorReason());
        assertTrue(failed.errorText().contains("$.total"), failed.errorText());
        assertEquals(1, failed.retries());
        assertEquals(2, count("pm_agent_run", "agent_id", worker.id()));
        // 代码块里的 JSON 同样能取出；重试一轮改对即为 COMPLETED，成果按紧凑格式保存。
        var second = tasks.accept(caller(), service(), data("m-2", "alert-summary", VALID_INPUT));
        var run = activate(second.runId());
        transaction.executeWithoutResult(status -> store.finishChat(run.id(), owner(run.id()),
                "好的，结果如下：\n```json\n{\"total\": 3, \"extra\": true}\n```\n以上。", null, null, null));
        tasks.afterTurn(run.id());
        var retriedAgain = a2a.task(second.id(), false);
        assertEquals(WORKING, retriedAgain.status(), "多出约定的字段也不通过");
        var lastRun = activate(retriedAgain.retryRunId());
        transaction.executeWithoutResult(status ->
                store.finishChat(lastRun.id(), owner(lastRun.id()), "结果：{\"total\": 3}", null, null, null));
        tasks.afterTurn(lastRun.id());
        var done = a2a.task(second.id(), false);
        assertEquals(COMPLETED, done.status());
        assertEquals("{\"total\":3}", done.result());
    }

    // ---- 取消、对账、超时与停用 ----

    @Test
    void cancelBeforeStartEndsTheTaskAndWhileRunningWaitsForTheExecutor() {
        var queued = tasks.accept(caller(), service(), text("m-1", "排队中"));
        assertEquals(CANCELED, tasks.cancel(caller(), service(), queued.id()).status());
        assertEquals("CANCELLED", mapper.findRun(queued.runId()).status(), "运行尚未开始：直接取消轮次");
        assertEquals(CANCELED, tasks.current(tasks.visible(caller(), service(), queued.id(), false)).status());
        var again = assertThrows(Rejected.class, () -> tasks.cancel(caller(), service(), queued.id()));
        assertEquals("TASK_NOT_CANCELABLE", again.reason);
        assertEquals(409, again.http);

        var running = tasks.accept(caller(), service(), text("m-2", "执行中"));
        var run = activate(running.runId());
        var working = tasks.cancel(caller(), service(), running.id());
        assertEquals(WORKING, working.status(), "运行中：发出取消请求，返回仍是 WORKING");
        assertTrue(working.cancelRequested());
        assertEquals("CANCELLING", mapper.findRun(run.id()).status());
        assertEquals(WORKING, tasks.cancel(caller(), service(), running.id()).status(), "重复取消不报错");
        transaction.executeWithoutResult(status -> store.finish(run.id(), owner(run.id()), "FAILED", null, "已停止"));
        tasks.afterTurn(run.id());
        assertEquals(CANCELED, a2a.task(running.id(), false).status());
        assertTrue(events(running.id()).containsAll(List.of("CANCEL_REQUESTED", "CANCELED")));
    }

    @Test
    void aRunThatCompletesBeforeTheCancelRequestWins() {
        var task = tasks.accept(caller(), service(), text("m-1", "抢先完成"));
        var run = activate(task.runId());
        jdbc.update("update pm_agent_run set status='COMPLETED', result_text='已经完成' where id=?", run.id());
        assertEquals(COMPLETED, tasks.cancel(caller(), service(), task.id()).status());
        assertTrue(events(task.id()).contains("CANCEL_LOST"));
        assertEquals("已经完成", a2a.task(task.id(), false).result());
    }

    @Test
    void reconcileClosesTasksWhoseHookNeverRanExactlyOnce() {
        var task = tasks.accept(caller(), service(), text("m-1", "漏掉的收尾"));
        jdbc.update("update pm_agent_run set status='COMPLETED', result_text='对账补上的结果' where id=?", task.runId());
        assertEquals(SUBMITTED, a2a.task(task.id(), false).status());
        tasks.reconcile();
        tasks.reconcile();
        var done = a2a.task(task.id(), false);
        assertEquals(COMPLETED, done.status());
        assertEquals("对账补上的结果", done.result());
        assertEquals(1, events(task.id()).stream().filter("COMPLETED"::equals).count());
        // 运行中而任务仍是 SUBMITTED：对账把状态推进到 WORKING。
        var running = tasks.accept(caller(), service(), text("m-2", "执行中"));
        activate(running.runId());
        tasks.reconcile();
        assertEquals(WORKING, a2a.task(running.id(), false).status());
        assertTrue(events(running.id()).contains("RUN_STARTED"));
    }

    @Test
    void tasksPastTheTimeLimitAreCancelledAndEndAsTimeout() {
        tasks.setProperties(new A2aProperties("", "", 20, 20, 60L, "", true, true));
        var queued = tasks.accept(caller(), service(), text("m-1", "排队超时"));
        clock.advance(59);
        tasks.reconcile();
        assertFalse(a2a.task(queued.id(), false).timedOut());
        clock.advance(2);
        tasks.reconcile();
        var timedOut = a2a.task(queued.id(), false);
        assertEquals(FAILED, timedOut.status());
        assertEquals(TIMEOUT, timedOut.errorReason());
        assertEquals("CANCELLED", mapper.findRun(queued.runId()).status());
        // 运行中超时：先请求取消，运行结束后记为 TIMEOUT，即使运行留下回复也不交付。
        var running = tasks.accept(caller(), service(), text("m-2", "运行超时"));
        var run = activate(running.runId());
        clock.advance(61);
        tasks.reconcile();
        assertEquals("CANCELLING", mapper.findRun(run.id()).status());
        assertEquals(WORKING, a2a.task(running.id(), false).status());
        jdbc.update("update pm_agent_run set status='COMPLETED', result_text='迟到的结果' where id=?", run.id());
        tasks.reconcile();
        var late = a2a.task(running.id(), false);
        assertEquals(FAILED, late.status());
        assertEquals(TIMEOUT, late.errorReason());
        assertNull(late.result(), "超时的成果不交付");
    }

    @Test
    void disablingTheServiceFailsQueuedTasksAndCancelsRunningOnes() {
        var queued = tasks.accept(caller(), service(), text("m-1", "未开始"));
        var running = tasks.accept(caller(), service(), text("m-2", "运行中"));
        var run = activate(running.runId());
        jdbc.update("update pm_a2a_service set enabled=false where id=?", serviceId);
        tasks.serviceDisabled(serviceId);
        var failed = a2a.task(queued.id(), false);
        assertEquals(FAILED, failed.status());
        assertEquals(SERVICE_DISABLED, failed.errorReason());
        assertEquals("CANCELLING", mapper.findRun(run.id()).status(), "运行中的任务请求取消");
        transaction.executeWithoutResult(status -> store.finish(run.id(), owner(run.id()), "FAILED", null, "服务已停用"));
        tasks.afterTurn(run.id());
        failed = a2a.task(running.id(), false);
        assertEquals(FAILED, failed.status());
        assertEquals(SERVICE_DISABLED, failed.errorReason());
        // 停用后新任务被拒。
        assertEquals("SERVICE_NOT_FOUND", assertThrows(Rejected.class,
                () -> tasks.accept(caller(), service(), text("m-3", "再来一件"))).reason);
    }

    @Test
    void disablingTheEmployeeStopsItsServiceAndLeavesATrace() {
        assertTrue(a2a.service(serviceId, false).enabled());
        workbench.setEnabled(worker.id(), mapper.findAgent(worker.id()).version(), false, "alice");
        assertFalse(a2a.service(serviceId, false).enabled());
        assertEquals(List.of("DISABLED"), events(serviceId));
        // 员工重新启用后服务不会自己打开。
        workbench.setEnabled(worker.id(), mapper.findAgent(worker.id()).version(), true, "alice");
        assertFalse(a2a.service(serviceId, false).enabled());
    }

    // ---- 查询 ----

    @Test
    void tasksAreIsolatedPerCredential() {
        var mine = tasks.accept(caller(), service(), text("m-1", "我的任务"));
        var stranger = new Caller(credential(100), "stranger", Set.of(serviceId), 100);
        var hidden = assertThrows(Rejected.class, () -> tasks.visible(stranger, service(), mine.id(), false));
        assertEquals("TASK_NOT_FOUND", hidden.reason);
        assertEquals(404, hidden.http);
        assertTrue(tasks.page(stranger, service(), 20, "").tasks().isEmpty());
        var page = tasks.page(caller(), service(), 20, "");
        assertEquals(List.of(mine.id()), page.tasks().stream().map(Task::id).toList());
        assertEquals(1, page.total());
        assertEquals("", page.nextPageToken());
        assertEquals("REQUEST_REJECTED", assertThrows(Rejected.class, () -> tasks.page(caller(), service(), 101, "")).reason);
        assertEquals("REQUEST_REJECTED", assertThrows(Rejected.class, () -> tasks.page(caller(), service(), 0, "")).reason);
        assertEquals("REQUEST_REJECTED", assertThrows(Rejected.class, () -> tasks.page(caller(), service(), 20, "not-a-token")).reason);
        for (int i = 2; i <= 3; i++) tasks.accept(caller(), service(), text("m-" + i, "任务" + i));
        var first = tasks.page(caller(), service(), 2, "");
        assertEquals(3, first.total());
        assertNotEquals("", first.nextPageToken());
        var second = tasks.page(caller(), service(), 2, first.nextPageToken());
        assertEquals(1, second.tasks().size());
        assertEquals("", second.nextPageToken());
        // 员工配置页的列表与详情。
        assertEquals(3, tasks.recent(serviceId, 10).size());
        assertEquals("我的任务", tasks.detail(serviceId, mine.id()).inputText());
        assertThrows(CollaborationRules.Rejected.class, () -> tasks.detail("other-service", mine.id()));
    }

    // ---- 造数 ----

    private String service(AgentDefinitionResponse agent, boolean text, boolean data, String tools) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
            insert into pm_a2a_service(id,agent_id,service_code,enabled,operator_user,line_code,env_code,allow_text,allow_data,
                allowed_tools_json,blocking_wait_seconds,version,created_by,updated_by,created_at,updated_at)
            values(?,?,?,true,'bob','BL000012','TEST',?,?,?,25,1,'admin','admin',?,?)
            """, id, agent.id(), A2aSupport.serviceCode(), text, data, tools, utc(), utc());
        return id;
    }

    private String credential(int quota) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
            insert into pm_a2a_credential(id,name,token_prefix,token_hash,daily_quota,expires_at,created_by,created_at)
            values(?,?,?,?,?,?,?,?)
            """, id, "调用方-" + id.substring(0, 8), "wh_a2a_demo...", id.replace("-", "") + UUID.randomUUID().toString().replace("-", ""),
                quota, utc().plusDays(30), "admin", utc());
        jdbc.update("insert into pm_a2a_credential_service(credential_id,service_id,granted_by,granted_at) values(?,?,?,?)",
                id, serviceId, "admin", utc());
        return id;
    }

    private void skill(String skillId, boolean enabled) { skill(skillId, enabled, OUTPUT); }

    private void skill(String skillId, boolean enabled, String output) {
        jdbc.update("""
            insert into pm_a2a_skill(id,service_id,skill_id,name,description,input_schema,output_schema,max_input_bytes,enabled,
                version,created_by,updated_by,created_at,updated_at)
            values(?,?,?,?,?,?,?,1024,?,1,'admin','admin',?,?)
            """, UUID.randomUUID().toString(), serviceId, skillId, "告警汇总", "按业务线与环境汇总一段时间的告警处理情况",
                INPUT, output, enabled, utc(), utc());
    }

    private A2a.Service service() { return a2a.service(serviceId, false); }

    private Caller caller() { return new Caller(credentialId, "调用方", Set.of(serviceId), 100); }

    private JsonNode text(String messageId, String content) {
        return json.readTree("{\"message\":{\"messageId\":\"" + messageId
                + "\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"" + content + "\"}]}}");
    }

    private JsonNode data(String messageId, String skill, String input) {
        return json.readTree("{\"message\":{\"messageId\":\"" + messageId
                + "\",\"role\":\"ROLE_USER\",\"parts\":[{\"data\":{\"skill\":\"" + skill + "\",\"input\":" + input + "}}]}}");
    }

    private List<String> events(String targetId) {
        return jdbc.queryForList("select event_type from pm_a2a_event where target_id=? order by created_at,id", String.class, targetId);
    }

    private long count(String table, String column, String value) {
        return jdbc.queryForObject("select count(*) from " + table + " where " + column + "=?", Long.class, value);
    }
}
