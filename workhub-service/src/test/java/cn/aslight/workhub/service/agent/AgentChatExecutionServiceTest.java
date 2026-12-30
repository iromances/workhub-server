package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.ai.AiAgentApiRequest;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.collaboration.PatrolExecution;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** REQ-5e0a9e11 T-04：对话执行接入——夹具进程走真实 ZCode 会话协议（create/resume/回放/取消）、协调器分流、finishChat 落库与 API 通道回放。 */
class AgentChatExecutionServiceTest extends AgentChatExecutionFixture {
    @Test
    void coordinatorRoutesClaimedTurnsToChatServiceThenRunsTurnHooks() throws Exception {
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        var chatSpy = mock(AgentChatExecutionService.class);
        coordinator = new AgentExecutionCoordinator(mapper, store, mock(AgentScheduleDispatcher.class), chatSpy, hooks);
        coordinator.tick();
        var claimed = mapper.findRun(run.id());
        verify(chatSpy, timeout(5000)).execute(eq(run.id()), eq(claimed.ownerToken()));
        // 轮次执行出口后执行结束钩子（预警、工单摄取、修复流转都在钩子里）
        verify(hooks, timeout(5000)).afterTurn(run.id());
    }

    @Test
    void chatTurnRunsThroughFixtureCliPersistsResultAndBindsSession() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "create", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        var received = new ArrayList<AgentRunEventBroadcaster.ChatEvent>();
        broadcaster.subscribe(run.id(), received::add);
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(run.id()).status());
        // 员工消息内容与运行 result 均为最终回复
        var message = mapper.findMessage(run.conversationId(), run.messageId());
        assertEquals("已核对 12 条规则，结论如下", message.content());
        assertEquals("已核对 12 条规则，结论如下", store.get(run.id()).resultText());
        // 会话回填原生会话标识与通道
        var conversation = mapper.findConversation(run.conversationId());
        assertEquals("sess-fixture-chat-0001", conversation.nativeSessionId());
        assertEquals("ZCODE", conversation.cliType());
        // 对话收尾不做验收
        assertFalse(store.events(run.id()).stream().anyMatch(event -> "ACCEPTANCE_CHECKED".equals(event.kind())));
        // CHAT_ACTIVITY 落库、流式原文留痕
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "CHAT_ACTIVITY".equals(event.kind())
                && json.readTree(event.payloadJson()).path("label").asText().contains("search_business_logs")));
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "CLI_RAW_RESULT".equals(event.kind())));
        // SSE 顺序：delta（整段快照）→ activity → done
        assertTrue(received.stream().anyMatch(event -> "delta".equals(event.name())
                && "已核对 12 条规则".equals(event.payload().get("text"))));
        assertTrue(received.stream().anyMatch(event -> "activity".equals(event.name())));
        assertEquals("done", received.getLast().name());
        assertEquals("COMPLETED", received.getLast().payload().get("status"));
        // 首轮无原生会话：send 内容为组合提示词（AGENTS.md 上下文 + 本次消息）；AGENTS.md 已写入工位
        String transcript = Files.readString(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt"));
        assertTrue(transcript.contains("叉车运维员"), "组合提示词以工位 AGENTS.md 开头");
        assertTrue(transcript.contains("本次使用者消息\n看下今早的账务差异"));
        assertTrue(transcript.startsWith(lastGuide));
        assertFalse(Files.exists(lastWorkspace));
        verify(configs).findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY);
    }

    /**
     * CLI 还没启动、环境检查就不通过：按失败收尾，原因照旧，消息可以重发。不再收成「等待资源」把轮次搁置
     * （REQ-8537152e v1.6，AC-35；2026-12-20 保费分期 08:00 的定时巡检就是这样挂了五个多小时）。
     */
    @Test
    void preflightFailureEndsTheTurnAsFailedSoTheMessageCanBeRetried() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        String reason = "ZCode CLI 无法启动；CJS 分发需要已安装且支持 node:sqlite 的 Node 运行时";
        chatService = chatService(() -> "create", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"), reason);
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());

        var after = store.get(run.id());
        assertEquals("FAILED", after.status());
        assertTrue(after.errorMessage().contains("预检失败"));
        assertTrue(after.errorMessage().contains(reason), "预检异常里的真实原因要带进失败原因，不能只剩一句“预检失败”：" + after.errorMessage());

        var retried = conversations.retry(agent.id(), run.conversationId(), run.messageId(), new AgentMessageRetryRequest("r1"), "owner");
        assertEquals("QUEUED", retried.run().status(), "失败的消息可以重发：换一个新轮次");
        assertNotEquals(run.id(), retried.run().id());
    }

    /**
     * CLI 报 turn.failed（例如上游限流）：抛出的异常要把读协议线程的异常挂在 cause 上，最外层才写得出真实原因
     * （2026-12-27 批次里一整排“CLI 协议执行失败”，真实原因只在服务端日志里）。
     */
    @Test
    void protocolFailureCarriesTheUnderlyingErrorOnItsCause() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "turn-failed", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        var claim = store.claim();

        var failure = assertThrows(IllegalStateException.class, () -> chatService.execute(claim.id(), claim.ownerToken()));

        assertEquals("CLI 协议执行失败", failure.getMessage());
        assertEquals("ZCode 对话执行失败；错误类型 rate_limit_error：Upstream rate limit exceeded, please retry later",
                failure.getCause().getMessage());
        assertEquals("CLI 协议执行失败；原因：ZCode 对话执行失败；错误类型 rate_limit_error：Upstream rate limit exceeded, please retry later",
                AgentFailureReason.describe(failure), "最外层写进轮次失败原因的就是这一句");
    }

    /** 选了 CLI 通道却没有唯一匹配的协议适配器：同样在 CLI 启动之前，按失败收尾。 */
    @Test
    void aCliChannelWithoutAProtocolAdapterEndsTheTurnAsFailed() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(), broadcaster, json, new cn.aslight.workhub.config.McpProperties(), "", "8080", "");
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());

        var after = store.get(run.id());
        assertEquals("FAILED", after.status());
        assertTrue(after.errorMessage().startsWith("所选 CLI 尚无唯一匹配的原生协议适配器"), after.errorMessage());
    }

    /** 领取时签发本轮工具令牌（与租约凭据不同），CLI 拿到的 MCP 地址带 turn=令牌；轮次结束后令牌失效。 */
    @Test
    void claimIssuesToolTokenCarriedInMcpUrlAndClearedOnFinish() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "create", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        assertNull(mapper.findRun(run.id()).toolToken());
        var claim = store.claim();
        assertNotNull(claim.toolToken());
        assertNotEquals(claim.ownerToken(), claim.toolToken(), "工具令牌不能当租约凭据用");
        assertEquals(run.id(), mapper.findActiveRunByToolToken(claim.toolToken()).id());
        var authentication = new AgentMcpAuthentication(mapper, json, clock);
        var bearer = AgentMcpAuthentication.issue("test-mcp-token", claim);
        var employee = authentication.authenticate("test-mcp-token", bearer, claim.toolToken());
        assertNotNull(employee);
        assertTrue(employee.isEmployee());
        assertEquals(run.id(), authentication.requireActive(employee, claim.toolToken()).id());
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("http://127.0.0.1:8080/api/mcp/runtime?turn=" + claim.toolToken(), lastMcpUrl);
        assertEquals(bearer, lastMcpBearer);
        assertNotEquals("test-mcp-token", lastMcpBearer, "CLI 不能取得平台共享凭据");
        assertEquals("COMPLETED", store.get(run.id()).status());
        assertNull(store.get(run.id()).toolToken(), "轮次结束后工具令牌失效");
        assertNull(mapper.findActiveRunByToolToken(claim.toolToken()));
        assertNull(authentication.authenticate("test-mcp-token", lastMcpBearer, claim.toolToken()));
        // 工位里带正式报告的结构文件
        assertEquals(AgentReportContract.SCHEMA, lastSchema);
        assertFalse(Files.exists(lastWorkspace));
    }

    @Test
    void finishChatBackfillsTurnDeliverablesOntoAssistantMessage() {
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "出一份巡检报告", "k1", "owner");
        var claim = store.claim();
        // 模拟 CLI 在本轮经 submit_deliverable 入库的交付物（message_id 为空）
        jdbc.update("INSERT INTO pm_agent_deliverable(id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by,created_at) "
                        + "VALUES ('del-1',?,?,NULL,'report.html','text/html',6,?, '巡检报告', X'616263','owner','2026-11-28 10:00:00')",
                agent.id(), claim.id(), "a".repeat(64));
        store.finishChat(claim.id(), claim.ownerToken(), "报告已生成交付", null, "API", null);
        assertEquals("COMPLETED", store.get(run.id()).status());
        assertEquals(run.messageId(), jdbc.queryForObject("SELECT message_id FROM pm_agent_deliverable WHERE id='del-1'", String.class));
        // 消息 DTO 携带附件卡片数据（同一事务可见）
        var detail = conversations.detail(agent.id(), run.conversationId(), null, 20, "owner");
        var assistantView = detail.messages().items().getFirst();
        assertEquals("COMPLETED", assistantView.status());
        assertEquals(1, assistantView.deliverables().size());
        assertEquals("report.html", assistantView.deliverables().getFirst().filename());
    }

    @Test
    void resumeSuccessSendsOnlyUserMessageWithoutReplay() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "create", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("续接会话"), "owner");
        var first = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第一轮问题", "k1"), "owner");
        var initial = store.claim();
        chatService.execute(initial.id(), initial.ownerToken());
        assertEquals("COMPLETED", store.get(first.run().id()).status());
        Files.delete(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt"));
        // 第二轮：cliType 匹配且 resume 成功 → 只发用户消息（工具级上下文由原生会话保留）
        chatService.setProgress(new AgentChatProgress(store, mapper, broadcaster,
                new cn.aslight.workhub.service.mcp.McpCapabilityCatalog(), new AgentToolData(json), json, true));
        var second = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第二轮问题", "k2"), "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(second.run().id()).status());
        assertEquals("第二轮问题", Files.readString(workspaceRoot.resolve(agent.id()).resolve("transcript-resume.txt")));
        assertFalse(Files.exists(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt")), "续接成功不重放历史");
    }

    @Test
    void codexReadsMemoryOnlyForNewSessionOrReplayAndReusesOneGuidePerTurn() throws Exception {
        useCliChannel();
        providers.getEnabledById(1L).setCliType("CODEX");
        var agent = enabledAgent("owner", "CLI");
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("记忆读取"), "owner");
        memory.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("guide", "", null, "首轮记忆"), "owner");
        var mode = new java.util.concurrent.atomic.AtomicReference<>("create");
        var workspace = workspaceRoot.resolve(agent.id());
        chatService = chatService(mode::get, phase -> workspace.resolve(phase + ".txt"));

        for (String phase : List.of("create", "resume-ok", "resume-fail")) {
            mode.set(phase);
            conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("提问 " + phase, phase), "owner");
            var claim = store.claim();
            chatService.execute(claim.id(), claim.ownerToken());
            assertEquals("COMPLETED", store.get(claim.id()).status());
            if ("create".equals(phase)) {
                assertTrue(Files.readString(workspace.resolve("create.txt")).contains("首轮记忆"));
            } else if ("resume-ok".equals(phase)) {
                assertEquals("提问 resume-ok", Files.readString(workspace.resolve("resume.txt")));
                assertTrue(store.events(claim.id()).stream().noneMatch(e -> e.kind().equals("MEMORY_SELECTION")));
            } else {
                String replay = Files.readString(workspace.resolve("create.txt"));
                assertTrue(replay.contains("首轮记忆") && replay.contains("此前对话回放"));
                assertTrue(replay.contains("本次使用者消息\n提问 resume-fail"));
            }
        }
        verify(configs, times(3)).findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY);
    }

    @Test
    void resumeFailureFallsBackToReplayPromptWithHistory() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "resume-fail", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("回放会话"), "owner");
        // 第一轮：完成并绑定原生会话
        var first = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第一轮问题", "k1"), "owner");
        var initial = store.claim();
        chatService.execute(initial.id(), initial.ownerToken());
        assertEquals("COMPLETED", store.get(first.run().id()).status());
        Files.delete(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt"));
        // 第二轮：resume 失败 → 新建会话 + 回放组合提示词（旧消息不丢）
        var second = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第二轮问题", "k2"), "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(second.run().id()).status());
        String replayPrompt = Files.readString(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt"));
        assertTrue(replayPrompt.contains("此前对话回放"), replayPrompt);
        assertTrue(replayPrompt.contains("使用者：第一轮问题"), replayPrompt);
        assertTrue(replayPrompt.contains("数字员工：已核对 12 条规则，结论如下"), replayPrompt);
        assertTrue(replayPrompt.contains("本次使用者消息\n第二轮问题"), replayPrompt);
        assertTrue(replayPrompt.contains("叉车运维员"), "组合提示词以工位 AGENTS.md 开头");
        // 同值绑定幂等：回填与既有值一致，不报唯一键冲突
        assertEquals("sess-fixture-chat-0001", mapper.findConversation(conversation.id()).nativeSessionId());
    }

    @Test
    void cancellingChatTurnStopsProcessAndMarksCancelled() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "hang", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var run = chatRun(agent, "长时间的问题", "k1", "owner");
        var claim = store.claim();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(() -> chatService.execute(claim.id(), claim.ownerToken()));
            String handle = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                String text = store.get(run.id()).externalHandle();
                if (text != null && text.contains("\"pid\"")) { handle = text; break; }
                Thread.sleep(20);
            }
            assertNotNull(handle, "外部句柄应带 pid");
            long pid = json.readTree(handle).path("pid").asLong();
            workbench.cancel(run.agentId(), run.id(), store.get(run.id()).version(), "owner");
            var stopped = assertThrows(ExecutionException.class, () -> running.get(10, TimeUnit.SECONDS));
            assertInstanceOf(AgentRunStore.StopRequested.class, stopped.getCause());
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "CLI 进程树须已停止");
            assertNull(store.get(run.id()).externalHandle(), "进程树确认停止后解除外部句柄");
            // 协调器口径：取消后的 FAILED 收尾实际落为 CANCELLED
            store.finish(run.id(), claim.ownerToken(), "FAILED", null, "cancelled");
            assertEquals("CANCELLED", store.get(run.id()).status());
        }
    }

    @Test
    void collaborationAndBoundSchedulesOnlyUseTheApprovedPromptAndSubmitOnce() {
        var agent = enabledAgent("owner", "API");
        var patrol = mock(PatrolExecution.class);
        var workspace = mock(AgentWorkspaceService.class);
        var memories = mock(AgentMemoryService.class);
        var gateway = mock(AiGatewayClient.class);
        var service = dispatcher(patrol, gateway, workspace, memories);
        when(patrol.start(any())).thenReturn(true);
        when(patrol.prompt(any(), eq("授权快照"))).thenReturn("仅本轮材料");
        when(gateway.executeAgentApi(any())).thenReturn(AiGatewayResult.succeeded("合成答复", "configured", "configured-model", 10));

        for (String source : List.of(AgentConversationEntity.COLLAB, AgentConversationEntity.SCHEDULE)) {
            var turn = conversations.startSystemTurn(agent.id(), source, UUID.randomUUID().toString(), "复查", "授权快照", "owner");
            var claim = store.claim();
            assertEquals(turn.run().id(), claim.id());
            service.execute(claim.id(), claim.ownerToken());
            verify(patrol).submit(argThat(run -> claim.id().equals(run.id())), eq(claim.ownerToken()), eq("合成答复"));
            assertEquals("COMPLETED", store.get(claim.id()).status());
        }
        verify(gateway, times(2)).executeAgentApi(argThat(in -> "仅本轮材料".equals(in.prompt())));
        verifyNoInteractions(workspace, memories);
    }

    @Test
    void missingPatrolLinkOrCliCannotFallBackToAPersonalWorkspace() {
        var agent = enabledAgent("owner", "API");
        var patrol = mock(PatrolExecution.class);
        var workspace = mock(AgentWorkspaceService.class);
        var memories = mock(AgentMemoryService.class);
        var gateway = mock(AiGatewayClient.class);
        var service = dispatcher(patrol, gateway, workspace, memories);
        conversations.startSystemTurn(agent.id(), AgentConversationEntity.COLLAB, "lost", "复查", "合成快照", "owner");
        var first = store.claim();
        var missing = assertThrows(IllegalStateException.class, () -> service.execute(first.id(), first.ownerToken()));
        assertTrue(missing.getMessage().contains("缺少有效协作轮次"));
        store.finish(first.id(), first.ownerToken(), "FAILED", null, "缺少关联");

        useCliChannel();
        var cliAgent = enabledAgent("owner", "CLI");
        conversations.startSystemTurn(cliAgent.id(), AgentConversationEntity.SCHEDULE, "bound", "复查", "合成快照", "owner");
        var second = store.claim();
        var channel = assertThrows(IllegalStateException.class, () -> service.execute(second.id(), second.ownerToken()));
        assertTrue(channel.getMessage().contains("受控执行不可使用共享工位"));
        verify(patrol, times(1)).start(any());
        verify(patrol, never()).submit(any(), any(), any());
        verifyNoInteractions(gateway, workspace, memories);
    }

    @Test
    void ordinaryScheduleStillUsesThePlatformGuideWhenCollaborationIsPresent() {
        var agent = enabledAgent("owner", "API");
        var patrol = mock(PatrolExecution.class);
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenReturn(AiGatewayResult.succeeded("正常", "configured", "configured-model", 10));
        conversations.startSystemTurn(agent.id(), AgentConversationEntity.SCHEDULE, null, "原定时", "原有指令", "owner");
        var claim = store.claim();
        dispatcher(patrol, gateway, workspaces, memory).execute(claim.id(), claim.ownerToken());
        verify(gateway).executeAgentApi(argThat(in -> in.prompt().contains("本轮 API 无工具") && in.prompt().contains("原有指令")));
        verifyNoInteractions(patrol);
        assertEquals("COMPLETED", store.get(claim.id()).status());
    }

    @Test
    void apiChannelComposesAgentsMdMemoryReplayAndUserMessage() throws Exception {
        var agent = enabledAgent("owner", "API");
        memory.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("shift-handover", "交接班注意事项", "reference",
                "夜班需重点核对账务差异"), "owner");
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("API 会话"), "owner");
        var first = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第一轮问题", "k1"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='第一轮回复' WHERE id=?", first.run().id());
        jdbc.update("UPDATE pm_agent_message SET content='第一轮回复' WHERE id=?", first.assistantMessage().id());
        var prompts = new ArrayList<String>();
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenAnswer(invocation -> {
            prompts.add(((AiAgentApiRequest) invocation.getArgument(0)).prompt());
            return AiGatewayResult.succeeded("API 回复", "configured", "configured-model", 10);
        });
        chatService = new AgentChatExecutionService(mapper, store, workspaces, memory, gateway, List.of(),
                broadcaster, json, new cn.aslight.workhub.config.McpProperties(), "", "8080", "");
        chatService.setProgress(new AgentChatProgress(store, mapper, broadcaster,
                new cn.aslight.workhub.service.mcp.McpCapabilityCatalog(), new AgentToolData(json), json, true));
        var second = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第二轮问题", "k2"), "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(second.run().id()).status());
        assertEquals("API 回复", mapper.findMessage(conversation.id(), second.assistantMessage().id()).content());
        var process = mapper.listProcessSteps(second.run().id(), 0, mapper.processThrough(second.run().id()), 10);
        assertEquals(1, process.size());
        assertEquals("等待模型响应", json.readTree(process.getFirst().payloadJson()).path("label").asText());
        assertFalse(prompts.getFirst().contains("等待模型响应"));
        assertEquals(1, prompts.size());
        String prompt = prompts.getFirst();
        verify(configs).findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY);
        assertFalse(Files.exists(workspaceRoot.resolve(agent.id()).resolve("AGENTS.md")));
        assertTrue(prompt.contains("本轮 API 无工具"));
        assertFalse(prompt.contains("ops_account_monitor_family"));
        assertTrue(prompt.contains("叉车运维员"), "以 AGENTS.md 上下文开头");
        assertTrue(prompt.contains("长期记忆"), prompt);
        assertTrue(prompt.contains("夜班需重点核对账务差异"), "记忆正文注入");
        assertFalse(prompt.contains("第一轮问题") || prompt.contains("第一轮回复"), "存量会话没有可信边界，不回放");
        assertTrue(prompt.contains("本次使用者消息\n第二轮问题"));
        // API 通道清空原生会话绑定（通道更换后下一轮自然回放重建）
        assertNull(mapper.findConversation(conversation.id()).nativeSessionId());
    }

    @Test
    void apiTurnPassesTheSnapshottedReasoningLevelToTheGateway() {
        providers.getEnabledById(1L).setDefaultReasoningLevel("low");
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "本轮任务", "k1", "owner");
        var spec = json.readValue(run.specificationJson(), AgentRunSpec.class);
        jdbc.update("UPDATE pm_agent_run SET specification_json=? WHERE id=?",
                json.writeValueAsString(new AgentRunSpec(spec.objective(), spec.scopes(), "high")), run.id());
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenReturn(AiGatewayResult.succeeded("答复", "configured", "configured-model", 10));

        var claim = store.claim();
        dispatcher(null, gateway, workspaces, memory).execute(claim.id(), claim.ownerToken());

        verify(gateway).executeAgentApi(argThat(in -> "high".equals(in.reasoningLevel())));
        assertEquals("COMPLETED", store.get(run.id()).status());
    }

    /** REQ-09dc7a9d：API 轮次单次模型调用的超时固定 300 秒，不再随已耗时缩短。 */
    @Test
    void apiTurnAlwaysRequestsTheFixedCallTimeout() throws Exception {
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        // 已耗时 800 秒：旧实现会把单次调用超时压到“时长 − 已耗时”= 100 秒
        jdbc.update("UPDATE pm_agent_run SET elapsed_millis=800000 WHERE id=?", run.id());
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenReturn(AiGatewayResult.succeeded("API 回复", "configured", "configured-model", 10));
        chatService = new AgentChatExecutionService(mapper, store, workspaces, memory, gateway, List.of(),
                broadcaster, json, new cn.aslight.workhub.config.McpProperties(), "", "8080", "");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(run.id()).status());
        verify(gateway).executeAgentApi(argThat(in -> in.timeoutSeconds() == 300));
        assertEquals(300, json.readTree(store.event(run.id(), "step:1:request").payloadJson()).path("timeoutSeconds").asInt());
    }

    /** REQ-09dc7a9d：CLI 轮次不再受 AI 接入“调用超时”约束；进程挂起超过该时长仍在执行，直到使用者停止。 */
    @Test
    void cliTurnIsNotCutByTheProviderCallTimeout() throws Exception {
        useCliChannel();
        providers.getEnabledById(1L).setCallTimeoutSeconds(1);
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "hang", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var run = chatRun(agent, "长时间的问题", "k1", "owner");
        var claim = store.claim();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(() -> chatService.execute(claim.id(), claim.ownerToken()));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline && !String.valueOf(store.get(run.id()).externalHandle()).contains("\"pid\"")) Thread.sleep(20);
            assertTrue(String.valueOf(store.get(run.id()).externalHandle()).contains("\"pid\""), "CLI 进程应已启动");
            // 旧实现在接入的调用超时（1 秒）到点时抛“CLI 运行时间预算已耗尽”；现在过了两倍多仍在执行
            Thread.sleep(2500);
            assertFalse(running.isDone(), "超过接入的调用超时后轮次不应被终止");
            assertEquals("RUNNING", store.get(run.id()).status());
            workbench.cancel(run.agentId(), run.id(), store.get(run.id()).version(), "owner");
            var stopped = assertThrows(ExecutionException.class, () -> running.get(10, TimeUnit.SECONDS));
            assertInstanceOf(AgentRunStore.StopRequested.class, stopped.getCause());
            assertNull(store.get(run.id()).externalHandle(), "进程树确认停止后解除外部句柄");
        }
    }

    /** REQ-a94537c5：同会话排队发送时，前一轮回放不串入后续排队消息，且执行顺序严格按消息顺序。 */
    @Test
    void queuedTurnsExecuteInOrderWithoutLeakingFutureMessagesIntoReplay() throws Exception {
        var agent = enabledAgent("owner", "API");
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("排队会话"), "owner");
        var first = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第一条消息", "q1"), "owner");
        var second = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第二条排队消息", "q2"), "owner");
        var prompts = new ArrayList<String>();
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenAnswer(invocation -> {
            prompts.add(((AiAgentApiRequest) invocation.getArgument(0)).prompt());
            return AiGatewayResult.succeeded("回复-" + prompts.size(), "configured", "configured-model", 10);
        });
        chatService = new AgentChatExecutionService(mapper, store, workspaces, memory, gateway, List.of(),
                broadcaster, json, new cn.aslight.workhub.config.McpProperties(), "", "8080", "");

        var claim1 = store.claim();
        assertEquals(first.run().id(), claim1.id(), "先发的消息须先被领取");
        chatService.execute(claim1.id(), claim1.ownerToken());
        assertEquals("COMPLETED", store.get(first.run().id()).status());
        assertFalse(prompts.getFirst().contains("第二条排队消息"), "第一轮回放不得串入后续排队消息");
        assertFalse(prompts.getFirst().contains("此前对话回放"), "首轮不应把自己重复放进回放段");
        assertTrue(prompts.getFirst().contains("本次使用者消息\n第一条消息"));

        var claim2 = store.claim();
        assertEquals(second.run().id(), claim2.id(), "第一轮结束后按顺序领取第二条");
        chatService.execute(claim2.id(), claim2.ownerToken());
        assertEquals("COMPLETED", store.get(second.run().id()).status());
        assertTrue(prompts.get(1).contains("使用者：第一条消息") && prompts.get(1).contains("数字员工：回复-1"));
        assertTrue(prompts.get(1).contains("本次使用者消息\n第二条排队消息"));
    }

    /** 会话覆盖的模型与推理档位保持不变，未标明可以公开的增量不进入会话。 */
    @Test
    void cliChatPassesConversationModelAndReasoningToProtocol() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "ok", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("模型切换会话"), "owner");
        conversations.updateModel(agent.id(), conversation.id(), new AgentConversationModelRequest("fixture/glm-5.4", "high"), "owner");
        var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("用高推理回答", "c1"), "owner");
        var thinkingEvents = new ArrayList<AgentRunEventBroadcaster.ChatEvent>();
        try (var ignored = broadcaster.subscribe(turn.run().id(), event -> {
            if ("thinking".equals(event.name())) thinkingEvents.add(event);
        })) {
            var claim = store.claim();
            chatService.execute(claim.id(), claim.ownerToken());
        }
        assertEquals("COMPLETED", store.get(turn.run().id()).status());
        assertEquals("fixture/glm-5.4", lastModel);
        assertEquals("high", lastReasoningLevel);
        assertTrue(thinkingEvents.isEmpty());
        var detail = conversations.detail(agent.id(), conversation.id(), null, 20, "owner");
        var assistant = detail.messages().items().getFirst();
        assertNull(assistant.thinking());
        assertNull(assistant.thinkingDurationMs());
    }

    @Test
    void revocationAfterPublicSummaryStopsTheNextToolEventAndReply() {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "public", phase -> workspaceRoot.resolve(agent.id()).resolve("revoked-" + phase));
        chatService.setProgress(new AgentChatProgress(store, mapper, broadcaster,
                new cn.aslight.workhub.service.mcp.McpCapabilityCatalog(), new AgentToolData(json), json, true));
        var run = chatRun(agent, "请核对账务规则", "public-revoked", "owner");
        var events = new java.util.concurrent.CopyOnWriteArrayList<AgentRunEventBroadcaster.ChatEvent>();
        try (var ignored = broadcaster.subscribe(run.id(), event -> {
            events.add(event);
            if ("已核对规则范围".equals(event.payload().get("text"))) grants.put(1L, List.of());
        })) {
            var claim = store.claim();
            assertThrows(RuntimeException.class, () -> chatService.execute(claim.id(), claim.ownerToken()));
        }
        assertTrue(grants.get(1L).isEmpty());
        assertTrue(events.stream().noneMatch(e -> "delta".equals(e.name()) || "activity".equals(e.name())));
        var recorded = mapper.listProcessSteps(run.id(), 0, mapper.processThrough(run.id()), 50);
        assertEquals(3, recorded.size());
        assertTrue(recorded.getLast().payloadJson().contains("已核对规则范围"));
        assertEquals("DISCARDED", mapper.memoryContext(run.id()).status());
        assertNotEquals("COMPLETED", store.get(run.id()).status());
    }

    @Test
    void publicSummaryAndNativeCallsAreDurableAndMcpSchedulingIsNotAnExtraCall() {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "public", phase -> workspaceRoot.resolve(agent.id()).resolve("public-" + phase));
        chatService.setProgress(new AgentChatProgress(store, mapper, broadcaster,
                new cn.aslight.workhub.service.mcp.McpCapabilityCatalog(), new AgentToolData(json), json, true));
        var run = chatRun(agent, "请核对账务规则", "public", "owner");
        var events = new ArrayList<AgentRunEventBroadcaster.ChatEvent>();
        try (var ignored = broadcaster.subscribe(run.id(), events::add)) {
            var claim = store.claim();
            chatService.execute(claim.id(), claim.ownerToken());
        }
        assertEquals("COMPLETED", store.get(run.id()).status());
        var detail = conversations.detail(agent.id(), run.conversationId(), null, 20, "owner");
        var assistant = detail.messages().items().getFirst();
        assertEquals(1, assistant.process().toolCount());
        assertEquals(1, assistant.process().summaryCount());
        assertNull(assistant.thinking());
        assertTrue(events.stream().anyMatch(e -> "已核对规则范围".equals(e.payload().get("text"))));
        var steps = mapper.listProcessSteps(run.id(), 0, mapper.processThrough(run.id()), 50);
        assertEquals(5, steps.size());
        assertTrue(steps.getFirst().payloadJson().contains("正在启动执行器"));
        assertTrue(steps.get(1).payloadJson().contains("已启动，等待模型回复"));
        assertFalse((steps.toString() + events).contains("再汇总差异结论"));
        assertTrue(store.events(run.id()).stream().noneMatch(e -> e.kind().startsWith("CHAT_THINK")));
    }

    @Test
    void finishChatPersistsUsageAndRejectsDoubleFinish() {
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "正常问题", "k1", "owner");
        var claim = store.claim();
        store.finishChat(claim.id(), claim.ownerToken(), "回复内容", "sess-x", "ZCODE", "{\"totalTokens\":123}");
        var completed = store.get(run.id());
        assertEquals("COMPLETED", completed.status());
        assertEquals("回复内容", mapper.findMessage(run.conversationId(), run.messageId()).content());
        var conversation = mapper.findConversation(run.conversationId());
        assertEquals("sess-x", conversation.nativeSessionId());
        assertEquals("ZCODE", conversation.cliType());
        assertTrue(conversation.contextVersion() > 0, "context_version 记录最近一轮的员工配置版本");
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "CHAT_USAGE".equals(event.kind())));
        // 已终态的运行不能再次收尾（租约口径拒绝）
        assertThrows(AgentRunStore.LeaseLost.class,
                () -> store.finishChat(claim.id(), claim.ownerToken(), "再次", "sess-x", "ZCODE", null));
    }

    @Test
    void chatTurnsAcceptOperatePermissionForOrdinaryOwners() {
        // 普通用户创建自己的员工并发起对话：requireRunAuthorization 的 CHAT 口径（agent:task:operate，不再要求 assign）
        var own = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("我的员工",
                "职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), null)), "other");
        workbench.setEnabled(own.id(), own.version(), true, "other");
        var run = chatRun(own, "我的问题", "k1", "other");
        var claim = store.claim();
        assertEquals("other", claim.requestedBy());
        // requireActive（含 CHAT 准入）在归属人持 operate 下通过
        assertDoesNotThrow(() -> store.requireActive(claim.id(), claim.ownerToken()));
        // 对话准入统一为 agent:task:operate：归属人失去该权限后不能再发起轮次
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> workbench.requireAssignable(own.id(),
                List.of(new AgentScope("BL000012", "TEST")), "other"));
    }

    @Test
    void ownerCanNowUpdateEnableAndDeleteOwnAgent() {
        var own = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("我的员工",
                "职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), null)), "other");
        // 归属人可启停、修改、删除自己的员工（原要求 agent:manage；停用级联取消等安全校验保留）
        var enabled = workbench.setEnabled(own.id(), own.version(), true, "other");
        var updated = workbench.update(enabled.id(), new AgentSaveRequest(enabled.version(),
                new AgentConfiguration("改名后的员工", "新职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), null)), "other");
        assertEquals("改名后的员工", updated.configuration().name());
        var disabled = workbench.setEnabled(updated.id(), updated.version(), false, "other");
        workbench.deleteAgent(disabled.id(), disabled.version(), "other");
        assertNull(mapper.findAgent(disabled.id()));
        // 无归属且无管理权的第三方仍被拒
        var owners = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("管理员员工",
                "职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), null)), "owner");
        workbench.setEnabled(owners.id(), owners.version(), true, "owner");
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () ->
                workbench.setEnabled(owners.id(), owners.version(), false, "other"));
    }
}
