package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.ai.*;
import cn.aslight.workhub.service.mcp.AgentChatPreflight;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentChatControlTest extends AgentChatExecutionFixture {
    private final AgentChatPreflight checks = mock(AgentChatPreflight.class);
    private final AgentExecutionCoordinator wake = mock(AgentExecutionCoordinator.class);
    private AgentChatControl control;

    @BeforeEach void wire() {
        control = new AgentChatControl(mapper,store,access,wake,broadcaster,checks,json);
        ReflectionTestUtils.setField(conversations,"control",control);
    }

    private AgentConversationTurnResponse add(AgentRunEntity run, String text, String key) {
        return conversations.send(run.agentId(),run.conversationId(),
                new AgentMessageSendRequest(text,key,"STEER",run.id()),"owner");
    }

    @Test void orderedIdempotentAndBoundToExactRun() {
        var agent = enabledAgent("owner","API");
        var r = chatRun(agent,"检查一二","start","owner");
        verify(wake).wake();
        assertNull(add(r,"改查三","s1").userMessage());
        assertEquals(1,add(r,"改查三","s1").assistantMessage().feedback().inputs().size());
        assertThrows(IllegalArgumentException.class,() -> add(r,"换内容","s1"));
        assertThrows(IllegalArgumentException.class,() -> add(r,"换意图","start"));
        assertEquals(2,mapper.countMessages(r.conversationId()));
        assertEquals(1,mapper.countRunsByAgent(agent.id()));
        var run = store.claim();
        add(run,"仅看今天","s2");
        var items = control.take(run.id(),run.ownerToken());
        assertEquals(List.of("改查三","仅看今天"),items.stream().map(AgentChatFeedback.Input::content).toList());
        assertTrue(control.take(run.id(),run.ownerToken()).isEmpty());
        control.receipt(run.id(),run.ownerToken(),items.getFirst().id(),true);
        store.finishChat(run.id(),run.ownerToken(),"已调整",null,null,null);
        assertThrows(IllegalArgumentException.class,() -> add(r,"迟到","late"));
        var history = conversations.detail(agent.id(),r.conversationId(),null,50,"owner");
        var result = history.messages().items().stream().filter(m -> m.feedback() != null).findFirst().orElseThrow();
        assertEquals(List.of("DELIVERED","UNCONFIRMED"),result.feedback().inputs().stream()
                .map(AgentChatFeedback.Input::status).toList());
        var other = chatRun(agent,"新任务","next","owner");
        assertThrows(AccessDeniedException.class,() -> conversations.send(agent.id(),other.conversationId(),
                new AgentMessageSendRequest("错会话","s3","STEER",run.id()),"owner"));
    }

    @Test void deniedBeforeWakeAndCannotRestartFromLateCompletion() {
        var agent = enabledAgent("owner","API");
        when(checks.check(any(), eq("查库"))).thenReturn("未通过访问校验");
        var refused = chatRun(agent,"查库","no","owner");
        assertEquals("FAILED",refused.status());
        assertNull(store.claim());
        verifyNoInteractions(wake);
        assertEquals("BLOCKED",control.feedback(refused.id(),refused.status()).outcome());
        var queued = chatRun(agent,"检查一","yes","owner");
        var r = store.claim();
        assertEquals(queued.id(),r.id());
        assertThrows(IllegalArgumentException.class,() -> add(r,"查库","deny"));
        assertTrue(mapper.chatInputs(r.id()).isEmpty());
        control.denyTool(r.toolToken(),r.id(),"run_readonly_query","ACCESS_DENIED","拒绝");
        verify(wake).interruptBlocked(r.id(), r.ownerToken());
        assertThrows(AccessDeniedException.class,() -> control.beforeTool(r.toolToken(),r.id(),"search_business_logs"));
        store.finishChat(r.id(),r.ownerToken(),"迟到的完成",null,null,null);
        assertEquals("FAILED",store.get(r.id()).status());
        assertEquals("拒绝",store.get(r.id()).errorMessage());
        assertEquals(1,store.events(r.id()).stream().filter(e -> "CHAT_BLOCKED".equals(e.kind())).count());
    }

    @Test void inputVersionsAdvanceAndNextToolReceivesCorrectionOnce() {
        var agent = enabledAgent("owner", "API");
        chatRun(agent, "查一和二", "start", "owner");
        var r = store.claim();
        assertEquals(0, mapper.feedbackRevision(r.id()));
        add(r, "跳过二改查三", "adjust");
        assertEquals(1, mapper.feedbackRevision(r.id()));
        assertTrue(control.beforeTool(r.toolToken(), r.id(), "search_business_logs").contains("跳过二改查三"));
        assertEquals(4, mapper.feedbackRevision(r.id()));
        assertNull(control.beforeTool(r.toolToken(), r.id(), "search_business_logs"));
        assertEquals("UNCONFIRMED", mapper.chatInputs(r.id()).getFirst().status());
    }

    @Test void executorAckBlocksStaleToolsAndCannotOverrideFinalReceipt() {
        var agent = enabledAgent("owner", "API");
        chatRun(agent, "查一和二", "start", "owner");
        var r = store.claim();
        add(r, "改查三", "adjust");
        String input = control.take(r.id(), r.ownerToken()).getFirst().id();
        assertEquals(2, mapper.feedbackRevision(r.id()));
        control.accepted(r.id(), "old-owner", input);
        assertEquals(2, mapper.feedbackRevision(r.id()));
        control.accepted(r.id(), r.ownerToken(), input);
        assertEquals(3, mapper.feedbackRevision(r.id()));
        assertEquals("ACCEPTED", control.feedback(r.id(), "RUNNING").inputs().getFirst().status());
        assertEquals("UNCONFIRMED", control.feedback(r.id(), "STOPPED").inputs().getFirst().status());
        assertTrue(control.beforeTool(r.toolToken(), r.id(), "search_business_logs").contains("尚未执行"));
        control.receipt(r.id(), r.ownerToken(), input, true);
        control.accepted(r.id(), r.ownerToken(), input);
        control.receipt(r.id(), r.ownerToken(), input, false);
        assertEquals(4, mapper.feedbackRevision(r.id()));
        assertEquals("DELIVERED", mapper.chatInputs(r.id()).getFirst().status());
        assertNull(control.beforeTool(r.toolToken(), r.id(), "search_business_logs"));
    }

    @Test void revokedDuringQueueNeverCallsModel() {
        var agent = enabledAgent("owner", "API");
        chatRun(agent, "查库", "start", "owner");
        var r = store.claim();
        when(checks.check(any(), eq("查库"))).thenReturn("已撤权");
        var gateway = mock(AiGatewayClient.class);
        var execution = dispatcher(null, gateway, workspaces, memory);
        execution.control = control;
        execution.execute(r.id(), r.ownerToken());
        verifyNoInteractions(gateway);
        assertEquals("FAILED", store.get(r.id()).status());
        assertEquals("BLOCKED", control.feedback(r.id(), "FAILED").outcome());
    }

    @Test void optionalDenialAllowsOnlyIndependentReadAndPartialSurvivesFinish() {
        var agent = enabledAgent("owner","API");
        chatRun(agent,"查日志，可选：查库","start","owner");
        var r = store.claim();
        control.denyTool(r.toolToken(), r.id(), "run_readonly_query", "ACCESS_DENIED", "拒绝");
        assertNotNull(control.beforeTool(r.toolToken(), r.id(), "run_readonly_query"));
        assertNotNull(control.beforeTool(r.toolToken(), r.id(), "update_schedule"));
        assertNull(control.beforeTool(r.toolToken(), r.id(), "search_business_logs"));
        store.finishChat(r.id(), r.ownerToken(), "已检查日志", null, null, null);
        assertEquals("PARTIAL", control.feedback(r.id(), "COMPLETED").outcome());
    }

    @Test void pureApiChangesPlanBeforeOldAnswerFinishes() throws Exception {
        var agent = enabledAgent("owner","API");
        chatRun(agent,"检查一二","start","owner");
        var run = store.claim();
        var gateway = mock(AiGatewayClient.class);
        var started = new CountDownLatch(1);
        var stop = new CountDownLatch(1);
        when(gateway.streamAgentApi(any(),any())).thenAnswer(call -> {
            AiAgentApiRequest req = call.getArgument(0);
            Consumer<String> output = call.getArgument(1);
            if (!req.prompt().contains("跳过二改查三")) {
                started.countDown();
                stop.await(8,TimeUnit.SECONDS);
                return AiGatewayResult.failed("不应完成","test",req.model(),0);
            }
            output.accept("已改查三");
            return AiGatewayResult.succeeded("已改查三","test",req.model(),1);
        });
        var execution = dispatcher(null,gateway,workspaces,memory);
        execution.control = control;
        var task = java.util.concurrent.CompletableFuture.runAsync(() -> execution.execute(run.id(),run.ownerToken()));
        try {
            assertTrue(started.await(3,TimeUnit.SECONDS));
            add(run,"跳过二改查三","add");
            task.get(5,TimeUnit.SECONDS);
            assertEquals("已改查三",store.get(run.id()).resultText());
            assertEquals("DELIVERED",mapper.chatInputs(run.id()).getFirst().status());
            assertEquals(1,mapper.countRunsByAgent(agent.id()));
        } finally { stop.countDown(); }
    }
}
