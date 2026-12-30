package cn.aslight.workhub.service.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.ai.*;
import cn.aslight.workhub.service.ops.grading.PatrolGradingSettings;
import cn.aslight.workhub.service.ops.grading.PatrolReportIntake;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentMemoryRuntimeTest extends AgentChatExecutionFixture {
    private final AgentScope test = new AgentScope("BL000012", "TEST");
    private final AgentScope prod = new AgentScope("BL000012", "PROD");
    private final AgentScope another = new AgentScope("BL000013", "TEST");
    private final List<String> prompts = new ArrayList<>();

    private AgentDefinitionResponse multi() {
        var second = new BusinessLineEntity();
        second.setBusinessLineCode("BL000013");
        second.setEnabled(true);
        second.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000013")).thenReturn(second);
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("同名员工", "回答",
                1L, "configured-model", List.of(test, prod, another), null)), "owner");
        return workbench.setEnabled(agent.id(), agent.version(), true, "owner");
    }

    private void write(String agentId, AgentScope scope, String name, String value) {
        long generation = memoryStore.head(agentId).generation();
        memory.create(agentId, new AgentMemoryEntryResponse.CreateRequest(name, "巡检", "preference", value),
                "owner", scope, generation, "create-" + generation);
    }

    private String chat(String agentId, AgentScope scope) {
        return conversations.create(agentId, new AgentConversationCreateRequest("测试", null, null, scope), "owner").id();
    }

    private AgentRunEntity send(String agentId, String conversation, String content) {
        var turn = conversations.send(agentId, conversation, new AgentMessageSendRequest(content, UUID.randomUUID().toString()), "owner");
        var run = store.claim();
        assertEquals(turn.run().id(), run.id());
        return run;
    }

    private void execute(AgentRunEntity run, String answer) {
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenAnswer(invocation -> {
            prompts.add(((AiAgentApiRequest) invocation.getArgument(0)).prompt());
            return AiGatewayResult.succeeded(answer, "fixture", "configured-model", 1);
        });
        dispatcher(null, gateway, workspaces, memory).execute(run.id(), run.ownerToken());
        assertEquals("COMPLETED", store.get(run.id()).status());
    }

    @Test void cleanupRequiresCommitAndNeverFollowsLinks() throws Exception {
        var agent = multi();
        write(agent.id(), null, "item", "material");
        String id = chat(agent.id(), null);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        Path base = memoryStore.agentDirectory(agent.id());
        Path saved = Files.createDirectories(base.resolve("sessions").resolve(id));
        Files.writeString(saved.resolve("session.db"), "temporary");
        long version = mapper.findConversation(id).version();
        tx.executeWithoutResult(status -> {
            conversations.delete(agent.id(), id, version, "owner");
            assertTrue(Files.exists(saved));
            status.setRollbackOnly();
        });
        assertTrue(Files.exists(saved));
        assertNotNull(mapper.memoryBinding(id));
        conversations.delete(agent.id(), id, version, "owner");
        assertFalse(Files.exists(saved));
        assertFalse(memory.list(agent.id(), "owner").isEmpty());
        var disabled = workbench.setEnabled(agent.id(), agent.version(), false, "owner");
        Path peer = Files.createDirectories(workspaceRoot.resolve("other-agent"));
        Path flag = Files.writeString(peer.resolve("flag"), "untouched");
        Path legacy = workspaces.ensureWorkspace(agent.id());
        if (Files.getFileStore(legacy).supportsFileAttributeView("posix")) {
            Files.createSymbolicLink(legacy.resolve("escape"), peer);
        }
        tx.executeWithoutResult(status -> {
            workbench.deleteAgent(agent.id(), disabled.version(), "owner");
            assertTrue(Files.exists(base));
            status.setRollbackOnly();
        });
        assertEquals(1, memory.list(agent.id(), "owner").size());
        workbench.deleteAgent(agent.id(), disabled.version(), "owner");
        assertFalse(Files.exists(base));
        assertFalse(Files.exists(legacy));
        assertTrue(Files.exists(flag));
        assertNull(mapper.memoryHead(agent.id()));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE action='DELETE_WORKSPACE'", Integer.class));
    }

    @Test @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX,
            org.junit.jupiter.api.condition.OS.MAC})
    void unsafeCleanupIsRecordedForCompensation() throws Exception {
        var agent = multi();
        var disabled = workbench.setEnabled(agent.id(), agent.version(), false, "owner");
        Path peer = Files.createDirectories(workspaceRoot.resolve("peer"));
        Path flag = Files.writeString(peer.resolve("flag"), "untouched");
        Files.createSymbolicLink(workspaceRoot.resolve(agent.id()), peer);
        workbench.deleteAgent(agent.id(), disabled.version(), "owner");
        assertTrue(Files.exists(flag));
        String payload = jdbc.queryForObject("SELECT payload_json FROM pm_agent_audit WHERE action='CLEANUP_FAILED'", String.class);
        assertTrue(payload.contains("ticket"));
        assertFalse(payload.contains(peer.toString()));
    }

    private void token(String token) {
        var request = new MockHttpServletRequest();
        if (token != null) request.setParameter("turn", token);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach void clearToken() { RequestContextHolder.resetRequestAttributes(); }

    private AgentMemoryRuntime.Turn begin(AgentRunEntity run) {
        var turn = memory.runtime().open(run, store.context(run), "ZCODE/CLI_WITH_MCP", "指引");
        turn.workspace("ZCODE", false);
        store.beginNative(run.id(), run.ownerToken(), "attempt", "fixture");
        store.nativeStarted(run.id(), run.ownerToken(), "attempt", 1001, "2026-11-28T10:00:00Z");
        turn.started("attempt");
        token(run.toolToken());
        return turn;
    }

    private void end(AgentRunEntity run, AgentMemoryRuntime.Turn turn) {
        turn.stopped(true);
        store.endNative(run.id(), run.ownerToken(), "attempt", Map.of("processTreeStopped", true));
    }

    private void commit(AgentRunEntity run, AgentMemoryRuntime.Turn turn) {
        end(run, turn);
        turn.finish(() -> store.finishChat(run.id(), run.ownerToken(), "已处理", "session-id", "ZCODE", null));
    }

    @Test void replayIncludesOnlyCommittedPairsWithTheCurrentAuthorization() {
        String agent = enabledAgent("owner", "API").id();
        String conversation = chat(agent, null);
        execute(send(agent, conversation, "首轮成功问题"), "首轮成功回复");
        var failed = send(agent, conversation, "失败的问题不能回放");
        store.finish(failed.id(), failed.ownerToken(), "FAILED", null, "失败");
        var cancelled = send(agent, conversation, "取消的问题不能回放");
        store.finish(cancelled.id(), cancelled.ownerToken(), "CANCELLED", null, "取消");
        execute(send(agent, conversation, "再问"), "有效回复");
        String replay = prompts.getLast();
        assertTrue(replay.contains("首轮成功问题") && replay.contains("首轮成功回复"));
        assertFalse(replay.contains("不能回放"));
        jdbc.update("UPDATE pm_agent_memory_context SET status='REVOKED' WHERE run_id IN "
                + "(SELECT run_id FROM pm_agent_message WHERE content='首轮成功回复')");
        execute(send(agent, conversation, "追问"), "确认");
        assertFalse(prompts.getLast().contains("首轮成功"));
        assertTrue(prompts.getLast().contains("有效回复"));
    }

    @Test void sessionStorageTracksOnlyTheCommittedBindingEvenAfterAChannelSwitch() throws Exception {
        String agent = enabledAgent("owner", "API").id();
        String conversation = chat(agent, null);
        var run = send(agent, conversation, "保存原生会话");
        try (var turn = begin(run)) {
            Files.writeString(turn.root().resolve("storage/session.db"), "已完成会话");
            commit(run, turn);
        }
        Path sessions = memoryStore.agentDirectory(agent).resolve("sessions").resolve(conversation);
        String token = mapper.memoryBinding(conversation).sessionStore();
        var known = sessions.resolve(token.substring(0, 36));
        assertTrue(Files.exists(known.resolve("session.json")));
        var abort = send(agent, conversation, "未完成的会话");
        try (var turn = begin(abort)) {
            Files.writeString(turn.root().resolve("storage/session.db"), "未提交会话");
            end(abort, turn);
            assertThrows(IllegalStateException.class, () -> turn.finish(() -> { throw new IllegalStateException("中断"); }));
        }
        store.finish(abort.id(), abort.ownerToken(), "FAILED", null, "测试故障");
        assertEquals(token, mapper.memoryBinding(conversation).sessionStore());
        try (var files = Files.list(sessions)) { assertEquals(List.of(known), files.toList()); }
        execute(send(agent, conversation, "改用 API"), "已核查");
        assertFalse(prompts.getLast().contains("已处理") || prompts.getLast().contains("保存原生会话"));
        assertNull(mapper.memoryBinding(conversation).sessionStore());
        assertFalse(Files.exists(known));
    }

    @Test void occupiedNativePathFallsBackWithoutTouchingEarlierFiles() throws Exception {
        useCliChannel();
        String agent = enabledAgent("owner", "CLI").id();
        String conversation = chat(agent, null);
        var first = send(agent, conversation, "首轮");
        Path previous;
        try (var turn = begin(first)) {
            previous = turn.root();
            Files.writeString(previous.resolve("storage/session.db"), "原会话");
            commit(first, turn);
        }
        assertFalse(Files.exists(previous));
        Files.createDirectory(previous);
        Path flag = Files.writeString(previous.resolve("foreign"), "不应读写");
        var next = send(agent, conversation, "继续");
        try (var turn = memory.runtime().open(next, store.context(next), "ZCODE/CLI_WITH_MCP", "指引")) {
            assertTrue(turn.canResume());
            assertFalse(turn.workspace("ZCODE", true));
            assertNotEquals(previous, turn.root());
            assertFalse(Files.exists(turn.root().resolve("storage/session.db")));
            assertTrue(turn.workspace("ZCODE", false));
            assertFalse(Files.exists(turn.root().resolve("foreign")));
        }
        assertEquals("不应读写", Files.readString(flag));
    }

    /** REQ-e28a2785 T-14：技能写进本轮目录的工作目录和用户目录各一份；没有技能时不建 .zcode；目录名不合法不写。 */
    @Test void skillsAreWrittenUnderWorkAndHomeOnlyWhenThereAreAny() throws Exception {
        useCliChannel();
        String agent = enabledAgent("owner", "CLI").id();
        var run = send(agent, chat(agent, null), "带技能的一轮");
        try (var turn = memory.runtime().open(run, store.context(run), "ZCODE/CLI_WITH_MCP", "指引")) {
            assertTrue(turn.workspace("ZCODE", false));
            turn.skills(List.of());
            assertFalse(Files.exists(turn.root().resolve("work/.zcode")), "没有技能时不出现 .zcode 目录");
            assertFalse(Files.exists(turn.root().resolve("home/.zcode")));

            turn.skills(List.of(new AgentMemoryWorkspace.Skill("testing-expert", "---\nname: testing-expert\n---\n\n# 测试专家\n"),
                    new AgentMemoryWorkspace.Skill("test-case-review", "---\nname: test-case-review\n---\n\n# 评审\n")));
            for (String base : List.of("work", "home")) {
                Path dir = turn.root().resolve(base).resolve(".zcode/skills");
                assertEquals("---\nname: testing-expert\n---\n\n# 测试专家\n", Files.readString(dir.resolve("testing-expert/SKILL.md")));
                assertEquals("---\nname: test-case-review\n---\n\n# 评审\n", Files.readString(dir.resolve("test-case-review/SKILL.md")));
            }
            // 目录名不合法就不写：不能借技能目录名写到本轮目录外面
            assertThrows(AgentMemoryException.class, () -> turn.skills(List.of(new AgentMemoryWorkspace.Skill("../escape", "x"))));
            assertThrows(AgentMemoryException.class, () -> turn.skills(List.of(new AgentMemoryWorkspace.Skill(null, "x"))));
            assertFalse(Files.exists(turn.root().resolve("work/escape")));
        }
    }

    @Test void movedRootServesTheSameRowsToPageApiAndBothCliProjectionsAfterEveryEdit() throws Exception {
        var id = multi().id();
        String first = UUID.randomUUID().toString(), last = UUID.randomUUID().toString();
        importFromOldRoot(id, test, first);
        var expected = new TreeMap<>(Map.of("approved", first, "obsolete", "OLD-UNUSED-ROW"));
        checkProjections(id, expected);
        write(id, test, "added", "new-value");
        expected.put("added", "new-value");
        checkProjections(id, expected);
        memory.update(id, "approved", new AgentMemoryEntryResponse.UpdateRequest(null, "fact", last),
                "owner", test, 2L, "edit");
        expected.put("approved", last);
        checkProjections(id, expected);
        memory.delete(id, "obsolete", "owner", test, 3L, "delete");
        expected.remove("obsolete");
        checkProjections(id, expected);
        reopenMemoryStore();
        checkProjections(id, expected);
        assertFalse(prompts.getLast().contains(first) || prompts.getLast().contains("OLD-UNUSED-ROW"));
        assertEquals(4, memoryStore.head(id).generation());
    }

    private void checkProjections(String id, Map<String, String> expected) throws Exception {
        var listed = memory.list(id, "owner", test);
        assertEquals(expected, listed.stream().collect(java.util.stream.Collectors.toMap(
                AgentMemoryEntryResponse::name, AgentMemoryEntryResponse::content)));
        execute(send(id, chat(id, test), "我的巡检标记是什么？"), "已核对");
        var prompt = prompts.getLast();
        for (var value : expected.values()) assertTrue(prompt.contains(value));
        var run = send(id, chat(id, test), "核对投影");
        try (var turn = memory.runtime().open(run, store.context(run), "CODEX/CLI", "指引")) {
            String section = turn.selection("核对投影", 10);
            for (var value : expected.values()) assertTrue(section.contains(value));
            assertTrue(turn.workspace("ZCODE", false));
            Path folder = AgentMemoryFiles.nativeDirectory(turn.root());
            String index = Files.readString(folder.resolve("MEMORY.md"));
            try (var files = Files.list(folder)) { assertEquals(expected.size() + 1, files.count()); }
            for (var entry : expected.entrySet()) {
                String file = entry.getKey() + ".md";
                assertTrue(index.contains("(" + file + ")"));
                assertTrue(Files.readString(folder.resolve(file)).contains(entry.getValue()));
            }
            if (!expected.containsKey("obsolete")) {
                assertFalse(index.contains("obsolete"));
                assertFalse(section.contains("OLD-UNUSED-ROW"));
            }
            turn.finish(() -> store.finishChat(run.id(), run.ownerToken(), "ok", null, null, null));
        }
    }

    @Test void sameNameCannotCrossScopeEvenWhenOtherContentRanksHigher() throws Exception {
        var id = multi().id();
        write(id, test, "guide", "测试范围答案");
        write(id, prod, "guide", "生产范围答案");
        write(id, another, "guide", "另一业务线高分");
        write(id, null, "guide", "通用偏好");
        assertThrows(AccessDeniedException.class, () -> chat(id, new AgentScope("BL000013", "PROD")));
        var values = Map.of(test, "测试范围答案", prod, "生产范围答案", another, "另一业务线高分");
        for (var entry : values.entrySet()) {
            var run = send(id, chat(id, entry.getKey()), "guide");
            assertEquals(List.of(entry.getKey()), store.context(run).spec().scopes());
            execute(run, "仅作合成回答");
            String prompt = prompts.getLast();
            assertTrue(prompt.contains(entry.getValue()));
            assertFalse(prompt.contains("通用偏好"));
            for (String text : values.values()) if (!text.equals(entry.getValue())) assertFalse(prompt.contains(text));
        }
        execute(send(id, chat(id, null), "guide"), "只用通用条目");
        assertTrue(prompts.getLast().contains("通用偏好"));
        assertTrue(values.values().stream().noneMatch(prompts.getLast()::contains));
        useCliChannel();
        var run = send(id, chat(id, test), "guide");
        try (var turn = begin(run)) {
            Path dir = AgentMemoryFiles.nativeDirectory(turn.root());
            assertTrue(Files.readString(dir.resolve("guide.md")).contains("测试范围答案"));
            try (var files = Files.list(dir)) { assertEquals(2, files.count()); }
            Files.writeString(dir.resolve("guide.md"), "本轮新值");
            commit(run, turn);
        }
        assertEquals("本轮新值", memory.list(id, "owner", test).getFirst().content());
        assertEquals("生产范围答案", memory.list(id, "owner", prod).getFirst().content());
        assertEquals("通用偏好", memory.list(id, "owner").getFirst().content());
    }

    @Test void queuedScopeIsRecheckedAndRetryNeverWidensIt() {
        var employee = multi();
        var id = employee.id();
        write(id, test, "probe", "已撤销的测试值");
        write(id, prod, "probe", "生产值");
        String conversation = chat(id, test);
        var queued = conversations.send(id, conversation, new AgentMessageSendRequest("查阅", "enqueue"), "owner");
        var narrowed = new AgentConfiguration("同名员工", "回答", 1L, "configured-model", List.of(prod), null);
        var updated = workbench.update(id, new AgentSaveRequest(employee.version(), narrowed), "owner");
        var run = store.claim();
        assertEquals(queued.run().id(), run.id());
        var gateway = mock(AiGatewayClient.class);
        assertThrows(AccessDeniedException.class, () -> dispatcher(null, gateway, workspaces, memory)
                .execute(run.id(), run.ownerToken()));
        verifyNoInteractions(gateway);
        store.finish(run.id(), run.ownerToken(), "FAILED", null, "执行前缩权");
        var retry = new AgentMessageRetryRequest("retry");
        assertThrows(AccessDeniedException.class, () -> conversations.retry(id, conversation, run.messageId(), retry, "owner"));
        var restored = new AgentConfiguration("同名员工", "回答", 1L, "configured-model", List.of(test, prod), null);
        workbench.update(id, new AgentSaveRequest(updated.version(), restored), "owner");
        var repeated = conversations.retry(id, conversation, run.messageId(), retry, "owner");
        assertEquals(repeated.run().id(), conversations.retry(id, conversation, run.messageId(), retry, "owner").run().id());
        var next = store.claim();
        assertEquals(test, mapper.memoryContext(next.id()).scope());
        assertEquals(List.of(test), store.context(next).spec().scopes());
        execute(next, "已回答");
        assertTrue(prompts.getLast().contains("已撤销的测试值"));
        assertFalse(prompts.getLast().contains("生产值"));
    }

    @Test void unscopedSystemAndProxyTurnsDoNotAcquirePrivateOrBusinessMemory() {
        var employee = multi();
        String id = employee.id();
        write(id, null, "private", "本人私有内容");
        write(id, test, "probe", "测试范围内容");
        for (String source : List.of(AgentConversationEntity.ORG_REPORT, AgentConversationEntity.INTAKE_DEV,
                AgentConversationEntity.ISSUE_FIX)) {
            var turn = conversations.startPatrolTurn(id, source, UUID.randomUUID().toString(),
                    "无业务绑定", "核对授权", "owner", null);
            assertEquals(AgentMemoryData.Mode.NONE, mapper.memoryContext(turn.run().id()).memoryMode());
            execute(store.claim(), "无记忆");
        }
        assertThrows(AccessDeniedException.class, () -> conversations.startPatrolTurn(id,
                AgentConversationEntity.SIGNAL, "unknown", "无范围信号", "核实", "owner", null));
        var other = enabledAgent("other", "API").id();
        memory.create(other, new AgentMemoryEntryResponse.CreateRequest("probe", "", null, "另一人私有内容"), "other");
        var proxy = send(other, chat(other, null), "管理员代用");
        assertEquals(AgentMemoryData.Mode.NONE, mapper.memoryContext(proxy.id()).memoryMode());
        execute(proxy, "未读");
        assertTrue(prompts.stream().noneMatch(p -> p.contains("本人私有内容") || p.contains("测试范围内容")
                || p.contains("另一人私有内容")));
    }

    @Test void separateOwnersAndEmployeesCannotRecallEachOthersRandomMarkers() {
        List<String> ids = List.of(enabledAgent("owner", "API").id(), enabledAgent("owner", "API").id(),
                enabledAgent("other", "API").id());
        List<String> markers = ids.stream().map(i -> UUID.randomUUID().toString()).toList();
        for (int i = 0; i < ids.size(); i++) {
            String user = i == 2 ? "other" : "owner";
            memory.create(ids.get(i), new AgentMemoryEntryResponse.CreateRequest("probe", "巡检", "fact", markers.get(i)), user);
        }
        for (int i = 0; i < ids.size(); i++) {
            String user = i == 2 ? "other" : "owner";
            var turn = chatRun(workbench.detail(ids.get(i), user), "我的巡检标记是什么？", "ask", user);
            var run = store.claim();
            assertEquals(turn.id(), run.id());
            execute(run, "核对完成");
            String prompt = prompts.getLast();
            for (int j = 0; j < ids.size(); j++) assertEquals(i == j, prompt.contains(markers.get(j)));
        }
        assertThrows(AccessDeniedException.class, () -> memory.list(ids.getFirst(), "other"));
    }

    @Test void explicitApiSaveIsIdempotentAndDoesNotExtractUnrequestedModelOutput() {
        String agent = enabledAgent("owner", "API").id();
        String chat = chat(agent, test);
        var run = send(agent, chat, "请记下一条偏好");
        var input = new Save(run.messageId(), "preference", null, "preference", "用户亲自确认", 0L, "save");
        assertThrows(AgentMemoryException.class, () -> memory.saveMessage(agent, chat, input, "owner"));
        execute(run, "memory_save: 不能自动保存");
        assertTrue(memory.list(agent, "owner", test).isEmpty());
        assertThrows(AccessDeniedException.class, () -> memory.saveMessage(agent, chat, input, "other"));
        var receipt = memory.saveMessage(agent, chat, input, "owner");
        assertEquals(receipt, memory.saveMessage(agent, chat, input, "owner"));
        assertEquals("COMMITTED", receipt.status());
        assertEquals(1, receipt.generation());
        assertTrue(memory.list(agent, "owner").isEmpty());
        assertEquals("用户亲自确认", memory.list(agent, "owner", test).getFirst().content());
        assertEquals("REQUEST_CONFLICT", assertThrows(AgentMemoryException.class, () -> memory.saveMessage(agent, chat,
                new Save(run.messageId(), "preference", null, "preference", "另一正文", 0L, "save"), "owner")).code());
        execute(send(agent, chat, "读新值"), "已读");
        assertFalse(prompts.getLast().contains("不能自动保存"));
        assertTrue(prompts.getLast().contains("用户亲自确认"));
    }

    /** 与 2026-12-26 开发机的状态相同：正式存储的标识文件不在本机，库里的记忆头仍指向它。返回留作恢复的副本。 */
    private Path loseStorage() throws Exception {
        Path identity = memoryStore.root.resolve(".memory-store").resolve(".identity");
        Path kept = Files.createTempFile(workspaceRoot, "identity-", ".keep");
        Files.copy(identity, kept, StandardCopyOption.REPLACE_EXISTING);
        Files.delete(identity);
        return kept;
    }

    private String mode(AgentRunEntity run) {
        return jdbc.queryForObject("SELECT memory_mode FROM pm_agent_memory_context WHERE run_id=?", String.class, run.id());
    }

    private int degradedAudits() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='MEMORY' AND action='MEMORY_DEGRADED'",
                Integer.class);
    }

    /** 运行时在核验未通过时写的那条告警，取格式化后的文字便于断言。 */
    private String loggedStorageState(Runnable action) {
        var logger = (Logger) LoggerFactory.getLogger(AgentMemoryRuntime.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try {
            action.run();
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
        return capture.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("记忆存储核验未通过")).collect(java.util.stream.Collectors.joining("\n"));
    }

    @Test void storageLossDegradesTheTurnToRunWithoutMemoryAndReadingResumesWhenStorageReturns() throws Exception {
        String agent = multi().id();
        write(agent, test, "item", "仅限测试环境的材料");
        String conversation = chat(agent, test);
        execute(send(agent, conversation, "带上记忆回答"), "首轮");
        assertTrue(prompts.getLast().contains("仅限测试环境的材料"));

        Path kept = loseStorage();
        int degraded = degradedAudits();
        var run = send(agent, conversation, "存储不可用后继续回答");
        String logged = loggedStorageState(() -> execute(run, "降级后的回复"));
        assertTrue(logged.contains("runId=" + run.id() + ", state=标识=缺失，登记=续期中"), logged);
        assertTrue(logged.contains("清单总数=1，缺失=0，不符=0"), logged);
        assertFalse(logged.contains(workspaceRoot.toString()));
        assertFalse(prompts.getLast().contains("仅限测试环境的材料"));
        assertTrue(prompts.getLast().contains(AgentMemoryRuntime.DEGRADED_NOTICE));
        assertEquals("NONE", mode(run));
        assertEquals(degraded + 1, degradedAudits());
        assertTrue(store.events(run.id()).stream().anyMatch(e -> e.kind().equals("MEMORY_DEGRADED")));
        assertEquals(1, memoryStore.head(agent).generation());
        // 记忆管理不降级：存储核验不过时照旧拒绝，不把丢失说成空记忆
        assertEquals("MEMORY_STORE_UNAVAILABLE", assertThrows(AgentMemoryException.class,
                () -> memory.list(agent, "owner", test)).code());

        Files.copy(kept, memoryStore.root.resolve(".memory-store").resolve(".identity"));
        Files.delete(kept);
        execute(send(agent, conversation, "存储恢复后再读"), "已读");
        assertTrue(prompts.getLast().contains("仅限测试环境的材料"));
        assertFalse(prompts.getLast().contains(AgentMemoryRuntime.DEGRADED_NOTICE));
        assertEquals(degraded + 1, degradedAudits());
    }

    @Test void degradedCliTurnGetsNoMemoryCopyAndRefusesMemoryToolsAsUnavailable() throws Exception {
        useCliChannel();
        String agent = multi().id();
        write(agent, test, "item", "仅限测试环境的材料");
        var run = send(agent, chat(agent, test), "存储不可用时执行");
        Path kept = loseStorage();
        try (var turn = begin(run)) {
            assertFalse(turn.enabled());
            assertTrue(Files.readString(turn.root().resolve("AGENTS.md")).contains(AgentMemoryRuntime.DEGRADED_NOTICE));
            try (var files = Files.walk(turn.root())) {
                assertTrue(files.noneMatch(path -> path.getFileName().toString().equals("item.md")));
            }
            assertEquals("MEMORY_STORE_UNAVAILABLE", assertThrows(AgentMemoryException.class,
                    () -> memory.saveForChatRun("memo", "", null, "降级期间不能保存")).code());
            commit(run, turn);
        } finally {
            Files.copy(kept, memoryStore.root.resolve(".memory-store").resolve(".identity"));
            Files.delete(kept);
        }
        assertEquals("COMPLETED", store.get(run.id()).status());
        assertEquals("NONE", mode(run));
        assertEquals(1, memoryStore.head(agent).generation());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_memory_version WHERE agent_id=?", Integer.class, agent));
    }

    @Test void reasonsOtherThanStorageLossStillStopTheTurn() throws Exception {
        String agent = multi().id();
        write(agent, test, "item", "材料");
        var run = send(agent, chat(agent, test), "迁移未完成时不能降级");
        jdbc.update("UPDATE pm_agent_memory_head SET state='MIGRATING' WHERE agent_id=?", agent);
        int degraded = degradedAudits();
        var gateway = mock(AiGatewayClient.class);
        // 只有存储核验不过才降级：迁移未完成等其余拒绝原因照旧中止本轮
        assertEquals("MIGRATION_CONFLICT", assertThrows(AgentMemoryException.class,
                () -> dispatcher(null, gateway, workspaces, memory).execute(run.id(), run.ownerToken())).code());
        verifyNoInteractions(gateway);
        assertEquals(degraded, degradedAudits());
    }

    @Test void actualRequestKeepsTheWholeQuestionAtTheGlobalLimitAndSkipsOversizedCalls() {
        String id = multi().id();
        write(id, null, "a", "一条参考");
        String question = "查明应急标记";
        int overhead = AgentChatExecutionService.composePrompt("", "", "", question).length();
        for (int size : List.of(179900, 180000, 180001)) {
            var run = send(id, chat(id, null), question);
            var workspace = mock(AgentWorkspaceService.class);
            when(workspace.prepareAgentsMd(any(), any(), eq(AgentPlatformGuide.Channel.API)))
                    .thenReturn("基".repeat(size - overhead));
            var gateway = mock(AiGatewayClient.class);
            when(gateway.executeAgentApi(any())).thenReturn(AiGatewayResult.succeeded("ok", "fixture", "configured-model", 1));
            dispatcher(null, gateway, workspace, memory).execute(run.id(), run.ownerToken());
            if (size > 180000) {
                verifyNoInteractions(gateway);
                assertEquals("FAILED", store.get(run.id()).status());
            } else {
                verify(gateway).executeAgentApi(argThat(request -> request.prompt().endsWith(question)
                        && request.prompt().length() >= size && request.prompt().length() <= 180000));
                assertEquals("COMPLETED", store.get(run.id()).status());
            }
        }
    }

    @Test void overBudgetApiHasTheAnswerInTheActualGatewayRequest() {
        var id = enabledAgent("owner", "API").id();
        String tail = "VALUE-" + UUID.randomUUID();
        String shortAnswer = "VALUE-" + UUID.randomUUID();
        write(id, null, "long", "海".repeat(20_000) + "\n窗口代号 " + tail);
        write(id, null, "short", "应急编号 " + shortAnswer);
        for (var sample : Map.of("窗口代号", tail, "应急编号", shortAnswer).entrySet()) {
            var run = send(id, chat(id, null), sample.getKey());
            var gateway = mock(AiGatewayClient.class);
            when(gateway.executeAgentApi(any())).thenAnswer(call -> {
                String prompt = ((AiAgentApiRequest) call.getArgument(0)).prompt();
                prompts.add(prompt);
                var hits = java.util.regex.Pattern.compile("VALUE-[a-f0-9-]{36}").matcher(prompt)
                        .results().map(java.util.regex.MatchResult::group).toList();
                return AiGatewayResult.succeeded(hits.size() == 1 ? hits.getFirst() : "未知", "fixture", "configured-model", 1);
            });
            dispatcher(null, gateway, workspaces, memory).execute(run.id(), run.ownerToken());
            verify(gateway, times(1)).executeAgentApi(any());
            assertEquals("COMPLETED", store.get(run.id()).status());
            assertEquals(sample.getValue(), store.get(run.id()).resultText());
            assertTrue(prompts.getLast().contains(sample.getKey() + " " + sample.getValue()));
        }
        for (String prompt : prompts) {
            assertFalse(prompt.contains("仅注入索引"));
            assertTrue(prompt.length() <= 180_000);
        }
    }

    @Test void recordsOnlyDeliveredReferencesAndNoRawAnswerInExecutionEvents() {
        String agent = multi().id();
        write(agent, null, "long", "远".repeat(20000) + "窗口代号 翠鸟甲丁");
        write(agent, null, "short", "应急编号 红杉戊乙");
        var run = send(agent, chat(agent, null), "窗口代号");
        execute(run, "翠鸟甲丁");
        var refs = json.readTree(mapper.memoryContext(run.id()).consumedRefs());
        assertEquals(1, refs.size());
        assertEquals(memoryStore.current(agent).find(null, "long").reference(), refs.get(0).asText());
        assertEquals("翠鸟甲丁", mapper.findMessage(run.conversationId(), run.messageId()).content());
        for (var event : store.events(run.id())) {
            assertFalse(event.payloadJson().contains("翠鸟甲丁") || event.payloadJson().contains("红杉戊乙")
                    || event.payloadJson().contains(run.toolToken()) || event.payloadJson().contains(workspaceRoot.toString()));
        }
    }

    @Test void revokedShareCutsOffInFlightRequestsAndHistoryOnSubsequentTurns() {
        var a = enabledAgent("owner", "API").id();
        var b = enabledAgent("owner", "API").id();
        write(a, null, "sentinel", "个人偏好蓝海");
        var src = memory.state(a, "owner", null).entries().getFirst();
        var grant = memoryGrants.create(a, new Share("PERSONAL", src.entryId(), src.entryRevision(),
                b, null, null, "个人偏好", 1L, "share"), "owner");
        var chat = chat(b, null);
        execute(send(b, chat, "上次的问题"), "旧回复不应回放");
        assertTrue(prompts.getFirst().contains("个人偏好蓝海"));
        var pending = send(b, chat, "撤回时的问题");
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenAnswer(invocation -> {
            memoryGrants.decide(a, grant.grantId(), new Decision(null, "撤回", 0L, "revoke"), true, "owner");
            return AiGatewayResult.succeeded("待撤回结果", "fixture", "configured-model", 5);
        });
        assertThrows(AgentMemoryException.class, () -> dispatcher(null, gateway, workspaces, memory)
                .execute(pending.id(), pending.ownerToken()));
        assertEquals("REVOKED", mapper.memoryContext(pending.id()).status());
        assertNull(store.get(pending.id()).externalHandle());
        assertTrue(store.events(pending.id()).stream().noneMatch(e -> e.payloadJson().contains("待撤回结果")));
        store.finish(pending.id(), pending.ownerToken(), "FAILED", null, "共享失效");
        execute(send(b, chat, "新问题"), "新的回复");
        execute(send(b, chat, "再问一次"), "已复核");
        for (String prompt : prompts.subList(1, prompts.size())) {
            assertFalse(prompt.contains("个人偏好蓝海") || prompt.contains("旧回复不应回放")
                    || prompt.contains("撤回时的问题") || prompt.contains("上次的问题"));
        }
        assertTrue(prompts.getLast().contains("新的回复"));
    }

    @Test void concurrentUserTurnsMergeDisjointWritesAndKeepFirstConflictingValue() {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI").id();
        var first = send(agent, chat(agent,null), "任务一");
        var second = send(agent, chat(agent,null), "任务二");
        try (var a = begin(first); var b = begin(second)) {
            assertNotEquals(a.root(), b.root());
            token(first.toolToken());
            memory.saveForChatRun("first", "", "fact", "甲");
            memory.saveForChatRun("common", "", "fact", "先发布");
            token(second.toolToken());
            memory.saveForChatRun("second", "", "fact", "乙");
            memory.saveForChatRun("common", "", "fact", "后发布");
            commit(first, a);
            b.check();
            commit(second, b);
        }
        assertEquals(3, memory.list(agent,"owner").size());
        assertEquals("COMPLETED",store.get(second.id()).status());
        assertNotNull(store.event(second.id(),AgentChatControl.PARTIAL));
        assertEquals("先发布",memoryStore.body(memoryStore.current(agent).find(null,"common")).content());
    }

    @Test void nativeAndMcpWritesCommitTogetherAndConflictOrRollbackLeavesNoChange() throws Exception {
        useCliChannel();
        var id = enabledAgent("owner", "CLI").id();
        write(id, null, "obsolete", "待删");
        var run = send(id, chat(id, null), "写入");
        try (var turn = begin(run)) {
            var data = memory.saveForChatRun("new", "说明", "fact", "合成记忆甲");
            assertEquals("STAGED", data.get("status"));
            assertEquals(data, memory.saveForChatRun("new", "说明", "fact", "合成记忆甲"));
            assertThrows(AgentMemoryException.class, () -> memory.saveForChatRun("new", "", null, "不同改动"));
            memory.deleteForChatRun("obsolete");
            Path nativeDir = AgentMemoryFiles.nativeDirectory(turn.root());
            Files.write(nativeDir.resolve("new.md"), new AgentMemoryFiles.Body("new", "说明", "fact", "合成记忆甲").markdown("new"));
            Files.writeString(nativeDir.resolve("auto.md"), "原生写入");
            assertEquals(1, memory.list(id, "owner").size());
            commit(run, turn);
        }
        assertEquals(2, memoryStore.head(id).generation());
        assertEquals(List.of("auto", "new"), memory.list(id, "owner").stream().map(AgentMemoryEntryResponse::name).toList());
        var audit = store.events(run.id()).stream().filter(e -> e.kind().equals("MEMORY_COMMITTED")).findFirst().orElseThrow();
        assertFalse(audit.payloadJson().contains("合成记忆甲") || audit.payloadJson().contains(run.toolToken()));
        var refusal = store.events(run.id()).stream().filter(e -> e.kind().equals("MEMORY_REJECTED")).findFirst().orElseThrow();
        assertTrue(refusal.payloadJson().contains("REQUEST_CONFLICT"));
        assertFalse(refusal.payloadJson().contains("不同改动") || refusal.payloadJson().contains(run.toolToken()));
        assertThrows(IllegalArgumentException.class, () -> memory.deleteForChatRun("auto"));
        var conflict = send(id, chat(id, null), "冲突");
        try (var turn = begin(conflict)) {
            memory.saveForChatRun("new", "", "fact", "本轮修改");
            Files.writeString(AgentMemoryFiles.nativeDirectory(turn.root()).resolve("new.md"), "原生不同修改");
            assertEquals("WRITE_CONFLICT", assertThrows(AgentMemoryException.class, () -> commit(conflict, turn)).code());
        }
        assertEquals(2, memoryStore.head(id).generation());
        store.finish(conflict.id(), conflict.ownerToken(), "FAILED", null, "冲突");
        var abort = send(id, chat(id, null), "提交故障");
        try (var turn = begin(abort)) {
            memory.saveForChatRun("late", "", null, "不能提交");
            end(abort, turn);
            assertThrows(IllegalStateException.class, () -> turn.finish(() -> { throw new IllegalStateException("合成故障"); }));
        }
        assertEquals(2, memoryStore.head(id).generation());
        assertEquals(2, memory.list(id, "owner").size());
        assertEquals("DISCARDED", mapper.memoryContext(abort.id()).status());
    }

    @Test void missingNativeFileNeedsExplicitDeletionAndSharedCopiesCannotBeImported() throws Exception {
        useCliChannel();
        var a = enabledAgent("owner", "CLI").id();
        var b = enabledAgent("owner", "CLI").id();
        write(a, null, "origin", "共享偏好");
        var run = send(a, chat(a, null), "删除错误");
        try (var turn = begin(run)) {
            Files.delete(AgentMemoryFiles.nativeDirectory(turn.root()).resolve("origin.md"));
            assertEquals("UNCONFIRMED_DELETE", assertThrows(AgentMemoryException.class, () -> commit(run, turn)).code());
        }
        store.finish(run.id(), run.ownerToken(), "FAILED", null, "删除未确认");
        var src = memory.state(a, "owner", null).entries().getFirst();
        var grant = memoryGrants.create(a, new Share("PERSONAL", src.entryId(), src.entryRevision(),
                b, null, null, "个人偏好", 1L, "share"), "owner");
        var shared = send(b, chat(b, null), "共享");
        try (var turn = begin(shared)) {
            var dir = AgentMemoryFiles.nativeDirectory(turn.root());
            var projected = dir.resolve("wh-shared-" + grant.grantId() + ".md");
            assertTrue(Files.readString(projected).contains("共享偏好"));
            assertThrows(AgentMemoryException.class, () -> memory.saveForChatRun("copied", "", null, "改写材料"));
            Files.copy(projected, dir.resolve("renamed.md"));
            assertThrows(AgentMemoryException.class, () -> commit(shared, turn));
        }
        assertTrue(memory.list(b, "owner").isEmpty());
        assertEquals(1, memory.list(a, "owner").size());
    }

    @Test void toolsRequireThisLiveAttemptAndOutputRootEvenWhenOnlyOneRunExists() throws Exception {
        useCliChannel();
        var id = enabledAgent("owner", "CLI").id();
        var run = send(id, chat(id, null), "交付");
        var deliver = new AgentDeliverableService(mapper, memory.runtime(), json, clock);
        var reports = mock(AgentReportService.class);
        when(reports.save(any(), any(), any())).thenReturn(true);
        var report = new AgentReportToolService(mapper, store, reports, memory.runtime(), json);
        try (var turn = begin(run)) {
            Path work = turn.root().resolve("work");
            assertFalse(Files.exists(turn.root().resolve(".workhub/report-v3.schema.json")));
            Files.writeString(work.resolve("doc.md"), "# 本轮文档");
            Files.writeString(work.resolve("report.json"), "{\"title\":\"本轮报告\",\"findings\":[]}");
            Files.writeString(turn.root().resolve("storage/leak.md"), "其他资料");
            for (String token : Arrays.asList(null, "", "wrong")) {
                token(token);
                assertThrows(IllegalArgumentException.class, () -> memory.saveForChatRun("memo", "", null, "没有身份"));
                assertThrows(IllegalArgumentException.class, () -> deliver.submitForChatRun("work/doc.md", null, null));
                assertThrows(IllegalArgumentException.class, () -> report.submitForChatTurn("work/report.json"));
            }
            var duplicated = new MockHttpServletRequest();
            duplicated.addParameter("turn", run.toolToken(), "another");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(duplicated));
            assertThrows(AgentMemoryException.class, () -> memory.saveForChatRun("memo", "", null, "重复令牌"));
            token(run.toolToken());
            for (String invalid : List.of("../storage/leak.md", "work/../storage/leak.md",
                    turn.root().resolve("storage/leak.md").toString(), ".workhub/report-schema.json")) {
                assertThrows(IllegalArgumentException.class, () -> deliver.submitForChatRun(invalid, null, null));
                assertThrows(IllegalArgumentException.class, () -> report.submitForChatTurn(invalid));
            }
            Files.createDirectories(work.resolve("storage"));
            Files.writeString(work.resolve("storage/note.md"), "不可交付");
            Files.writeString(work.resolve("MEMORY.md"), "索引");
            Files.createLink(work.resolve("linked.md"), turn.root().resolve("storage/leak.md"));
            for (var blocked : List.of("storage/note.md", "work/MEMORY.md", "work/linked.md")) {
                assertThrows(IllegalArgumentException.class, () -> deliver.submitForChatRun(blocked, null, null));
            }
            Files.createSymbolicLink(work.resolve("cross"), turn.root().resolve("storage"));
            assertThrows(IllegalArgumentException.class, () -> deliver.submitForChatRun("work/cross/leak.md", null, null));
            assertEquals(run.id(), deliver.submitForChatRun(work.resolve("doc.md").toString(), null, "文档").get("runId"));
            assertEquals(true, report.submitForChatTurn("work/report.json").get("accepted"));
            verify(reports).save(argThat(current -> current.id().equals(run.id())),
                    argThat(value -> value.path("schemaVersion").asInt() == 2), isNull());
            assertEquals("STAGED", memory.saveForChatRun("memo", "", null, "撤销前暂存").get("status"));
            jdbc.update("UPDATE pm_agent_run SET lease_until=? WHERE id=?", memoryStore.now(), run.id());
            assertThrows(AgentRunStore.LeaseLost.class, () -> memory.deleteForChatRun("memo"));
            assertThrows(AgentRunStore.LeaseLost.class, () -> report.submitForChatTurn("work/report.json"));
            jdbc.update("UPDATE pm_agent_run SET lease_until=?,cancel_requested=1,status='CANCELLING' WHERE id=?",
                    run.leaseUntil(), run.id());
            assertThrows(AgentRunStore.StopRequested.class, () -> memory.saveForChatRun("n", "", null, "已撤销"));
            assertThrows(AgentRunStore.StopRequested.class, () -> deliver.submitForChatRun("work/doc.md", null, null));
            turn.stopped(true);
        }
        assertTrue(memory.list(id, "owner").isEmpty());
    }

    @Test void scopedGradingUsesV3OnlyWithinTheAuthorizedTurn() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        var run = send(agent.id(), chat(agent.id(), test), "本次巡检");
        var settings = new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, "BL000012/TEST");
        ReflectionTestUtils.setField(memory.runtime(), "grading", settings);
        var grading = mock(PatrolReportIntake.class);
        when(grading.usesV3(any())).thenReturn(true);
        var reports = mock(AgentReportService.class);
        when(reports.save(any(), any(), any())).thenReturn(true);
        var tool = new AgentReportToolService(mapper, store, reports, memory.runtime(), json);
        ReflectionTestUtils.setField(tool, "grading", grading);
        try (var turn = begin(run)) {
            Path schema = turn.root().resolve(".workhub/report-v3.schema.json");
            assertEquals(AgentReportContract.SCHEMA_V3, Files.readString(schema));
            assertEquals(AgentReportContract.SCHEMA, Files.readString(turn.root().resolve(".workhub/report-schema.json")));
            assertThrows(IllegalArgumentException.class, () -> tool.submitForChatTurn(schema.toString()));
            Files.writeString(turn.root().resolve("work/check.json"), "{\"title\":\"本轮报告\",\"findings\":[]}");
            assertEquals(true, tool.submitForChatTurn("work/check.json").get("accepted"));
            verify(reports).save(argThat(current -> current.id().equals(run.id())),
                    argThat(value -> value.path("schemaVersion").asInt() == 3), isNull());
            turn.stopped(true);
        }
    }

    @Test void oldLeaseAndUnverifiableProductionCliCannotPublishOrLaunch() {
        useCliChannel();
        var agentId = enabledAgent("owner", "CLI").id();
        var run = send(agentId, chat(agentId, null), "测试");
        var untrusted = mock(AgentCliProtocol.class);
        when(untrusted.supports(any())).thenReturn(true);
        var execution = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(untrusted), broadcaster, json, new cn.aslight.workhub.config.McpProperties(), "", "8080", "");
        execution.execute(run.id(), run.ownerToken());
        verify(untrusted).supports(any());
        verifyNoMoreInteractions(untrusted);
        assertEquals("FAILED", store.get(run.id()).status());
        assertTrue(store.get(run.id()).errorMessage().contains("ISOLATION_UNAVAILABLE"));

        var next = send(agentId, chat(agentId, null), "换租约");
        try (var turn = begin(next)) {
            memory.saveForChatRun("memo", "", null, "旧执行器");
            end(next, turn);
            jdbc.update("UPDATE pm_agent_run SET owner_token='next-worker',tool_token='new-token' WHERE id=?", next.id());
            assertThrows(AgentRunStore.LeaseLost.class, () -> turn.finish(() -> fail("不能提交旧租约")));
        }
        assertTrue(memory.list(agentId, "owner").isEmpty());
    }

    @Test void legacySystemFollowUpStartsCleanWithoutInheritingTheBusinessTask() {
        var id = multi().id();
        write(id, null, "common", "个人资料标记");
        write(id, test, "case", "任务资料标记");
        var original = conversations.startPatrolTurn(id, AgentConversationEntity.SIGNAL, "old-batch",
                "历史任务", "已过期的材料", "owner", test);
        var run = store.claim();
        store.finish(run.id(), run.ownerToken(), "FAILED", null, "存量消息");
        mapper.deleteConversationMemoryContexts(original.conversationId());
        mapper.deleteConversationMemoryBinding(original.conversationId());
        var next = send(id, original.conversationId(), "人工追问");
        assertEquals(AgentMemoryData.Mode.NONE, mapper.memoryContext(next.id()).memoryMode());
        assertNull(mapper.memoryBinding(original.conversationId()).scope());
        execute(next, "已处理");
        var prompt = prompts.getLast();
        assertFalse(prompt.contains("个人资料标记") || prompt.contains("任务资料标记") || prompt.contains("已过期的材料"));
    }

    @Test void sameTicketSwitchingEnvironmentUsesDifferentConversationsAndRequiresSourceRecord() {
        var id = multi().id();
        var one = conversations.startPatrolTurn(id, AgentConversationEntity.TICKET_RECHECK, "30",
                "待上线", "复查", "owner", test);
        var two = conversations.startPatrolTurn(id, AgentConversationEntity.TICKET_RECHECK, "30",
                "已上线", "复查", "owner", prod);
        assertNotEquals(one.conversationId(), two.conversationId());
        assertEquals(test, mapper.memoryBinding(one.conversationId()).scope());
        assertEquals(prod, mapper.memoryBinding(two.conversationId()).scope());
        var run = store.claim();
        var gateway = mock(AiGatewayClient.class);
        assertThrows(AccessDeniedException.class, () -> dispatcher(null, gateway, workspaces, memory)
                .execute(run.id(), run.ownerToken()));
        verifyNoInteractions(gateway);
    }

    @Test void signalChecksTheBoundBatchAndUnscopedScheduleSeesNoPrivateMemory() {
        String id = enabledAgent("owner", "API").id();
        write(id, null, "prefs", "通用用户资料");
        write(id, test, "test", "测试核实资料");
        var signal = conversations.startPatrolTurn(id, AgentConversationEntity.SIGNAL, "source",
                "信号", "核实", "owner", test);
        var batches = mock(cn.aslight.workhub.dao.ops.signal.SignalBatchMapper.class);
        var batch = new cn.aslight.workhub.model.ops.signal.SignalBatchEntity();
        batch.setStatus("RUNNING");
        batch.setBusinessLineCode(test.businessLineCode());
        batch.setEnvironmentCode(test.environmentCode());
        batch.setAgentId(id);
        batch.setConversationId(signal.conversationId());
        batch.setSourceRef("source");
        batch.setRunId(signal.run().id());
        when(batches.findByRunId(signal.run().id())).thenReturn(batch);
        ReflectionTestUtils.setField(access, "signalBatches", batches);
        execute(store.claim(), "信号已核实");
        assertTrue(prompts.getLast().contains("测试核实资料"));
        assertFalse(prompts.getLast().contains("通用用户资料"));
        conversations.startSystemTurn(id, AgentConversationEntity.SCHEDULE, null, "定时", "按时检查", "owner");
        execute(store.claim(), "已处理");
        assertFalse(prompts.getLast().contains("测试核实资料") || prompts.getLast().contains("通用用户资料"));
    }
}
