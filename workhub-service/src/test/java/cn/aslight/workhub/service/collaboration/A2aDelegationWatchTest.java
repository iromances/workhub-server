package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.collaboration.A2a;
import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 跟踪与回报（REQ-79894896 T-12）：首次回查约 15 秒后、此后约 30 秒一次；连续 5 次失败转人工；
 * 对端结束或要求输入时回报员工一轮，且只回报一次。时钟可拨动，扫描由测试驱动。
 */
class A2aDelegationWatchTest extends A2aDelegationTestBase {
    static final String SECRET = "password=Test@123";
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

    /** 推进 seconds 秒后扫描一次。 */
    private void sweepAfter(long seconds) {
        clock.advance(seconds);
        delegations.sweep();
    }

    @Test
    void firstCheckAfterFifteenSecondsThenEveryThirtySeconds() {
        String id = delegateText("分析近 7 天的告警");
        String remote = row(id).remoteTaskId();
        assertEquals(utc().plusSeconds(15), row(id).nextCheckAt());
        sweepAfter(14);
        assertEquals(0, peer.pollsReceived());
        sweepAfter(1);
        assertEquals(1, peer.pollsReceived());
        assertEquals(SENT, status(id));
        assertEquals(utc().plusSeconds(30), row(id).nextCheckAt());
        sweepAfter(29);
        assertEquals(1, peer.pollsReceived());
        sweepAfter(1);
        assertEquals(2, peer.pollsReceived());
        sweepAfter(30);
        assertEquals(3, peer.pollsReceived());
        // 回查读对端任务，不带历史；SUBMITTED 与 WORKING 都继续回查。
        assertTrue(peer.requests.contains("GET /tasks/" + remote));
        assertTrue(peer.requests.stream().filter(request -> request.startsWith("GET /tasks/")).noneMatch(request -> request.contains("historyLength")));
        assertEquals("Bearer " + TOKEN, peer.authorizations.getLast());
        assertEquals(List.of("CREATED", "SENT"), events(id));
        assertEquals(0, reportRuns(id).size());
        peer.states.put(remote, "TASK_STATE_SUBMITTED");
        sweepAfter(30);
        assertEquals(SENT, status(id));
        assertEquals(4, peer.pollsReceived());
    }

    @Test
    void completedResultsAreMaskedSavedAndReportedExactlyOnce() {
        String id = delegateText("分析近 7 天的告警");
        peer.artifacts = json.readTree("[{\"artifactId\":\"a1\",\"parts\":[{\"text\":\"共 3 条告警，凭据 " + SECRET + " 请删除\"}]}]");
        peer.polls(FakeA2aPeer.COMPLETED);
        sweepAfter(15);
        // 对端的成果脱敏后保存，委派结束。
        assertEquals(COMPLETED, status(id));
        assertEquals("COMPLETED", row(id).remoteStatus());
        String result = row(id).result();
        assertEquals(new McpExternalOutputMasker(null).maskExternalResult("共 3 条告警，凭据 " + SECRET + " 请删除"), result);
        assertFalse(result.contains("Test@123"));
        assertNotNull(row(id).finishedAt());
        assertNull(row(id).errorText());
        // 回报：给员工新开来源 A2A_REPORT 的一轮，发起人是原轮次的发起人，消息里是脱敏后的结果。
        var runs = reportRuns(id);
        assertEquals(1, runs.size());
        var run = mapper.findRun(runs.getFirst());
        assertEquals(OWNER, run.requestedBy());
        assertEquals(worker.id(), run.agentId());
        var conversation = mapper.findConversation(run.conversationId());
        assertEquals("A2A_REPORT", conversation.source());
        assertEquals(id, conversation.sourceRef());
        assertTrue(conversation.title().contains("A2A 委派已完成"));
        String message = mapper.listConversationMessages(conversation.id()).getFirst().content();
        assertTrue(message.contains("【A2A 委派结果】"));
        assertTrue(message.contains("已完成"));
        assertTrue(message.contains(result));
        assertFalse(message.contains("Test@123"));
        assertTrue(message.contains("只读的回报会话"));
        assertEquals(runs.getFirst(), row(id).reportRunId());
        assertNotNull(row(id).reportedAt());
        assertEquals(List.of("CREATED", "SENT", "COMPLETED", "REPORTED"), events(id));
        // 之后的扫描、服务的重新装配（重启）都不会再回报。
        sweepAfter(30);
        open(false, true, true, "");
        delegations.sweep();
        clock.advance(3600);
        delegations.sweep();
        assertEquals(1, reportRuns(id).size());
        assertEquals(1, a2a.count("select count(*) from pm_a2a_event where target_id=? and event_type='REPORTED'", id));
        // 回报会话只读：回报轮次里不能再发起委派。
        var reportTurn = useToken(activate(run.id()));
        assertEquals("当前会话不能发起委派", reason(() -> delegateText("再帮忙做一项")));
        assertEquals(COMPLETED, call(A2aTools.GET, "taskId", id).get("status"));
        useToken(turn);
    }

    @Test
    void structuredResultsAreMaskedBeforeTheyAreSaved() {
        String id = (String) delegate("peer", ALIAS, "skill", "alert-summary", "input", java.util.Map.of("window", "7d")).get("taskId");
        peer.artifacts = json.readTree("[{\"artifactId\":\"a1\",\"parts\":[{\"data\":{\"count\":3,\"loginPassword\":\"Test@123\"}}]}]");
        peer.polls(FakeA2aPeer.COMPLETED);
        sweepAfter(15);
        assertEquals(COMPLETED, status(id));
        String result = row(id).result();
        assertFalse(result.contains("Test@123"));
        assertEquals("[REDACTED]", json.readTree(result).path("loginPassword").asText());
        assertEquals(3, json.readTree(result).path("count").asInt());
        assertFalse(mapper.listConversationMessages(mapper.findRun(reportRuns(id).getFirst()).conversationId()).getFirst().content().contains("Test@123"));
    }

    @Test
    void inputRequiredIsReportedOnceWhileThePeerWaits() {
        String id = delegateText("分析近 7 天的告警");
        peer.question = "请补充业务线与环境";
        peer.polls(FakeA2aPeer.INPUT_REQUIRED);
        sweepAfter(15);
        assertEquals(INPUT_REQUIRED, status(id));
        assertEquals("请补充业务线与环境", row(id).result());
        var runs = reportRuns(id);
        assertEquals(1, runs.size());
        var conversation = mapper.findConversation(mapper.findRun(runs.getFirst()).conversationId());
        assertTrue(conversation.title().contains("需要补充输入"));
        String message = mapper.listConversationMessages(conversation.id()).getFirst().content();
        assertTrue(message.contains("对端需要补充输入"));
        assertTrue(message.contains("请补充业务线与环境"));
        assertTrue(message.contains("supply_a2a_input"));
        assertEquals(List.of("CREATED", "SENT", "INPUT_REQUIRED", "REPORTED"), events(id));
        // 对端仍在等待：继续回查，但不重复回报。
        sweepAfter(30);
        sweepAfter(30);
        assertEquals(3, peer.pollsReceived());
        assertEquals(INPUT_REQUIRED, status(id));
        assertEquals(1, reportRuns(id).size());
        // 补交之后最终结果再回报一次，仍回到同一个回报会话。
        peer.replyState = FakeA2aPeer.FAILED;
        peer.question = null;
        assertEquals(FAILED, call(A2aTools.SUPPLY, "taskId", id, "text", "环境是 TEST").get("status"));
        var again = reportRuns(id);
        assertEquals(2, again.size());
        assertEquals(mapper.findRun(runs.getFirst()).conversationId(), mapper.findRun(again.get(1)).conversationId());
        assertEquals(List.of("CREATED", "SENT", "INPUT_REQUIRED", "REPORTED", "FAILED", "REPORTED"), events(id));
        assertEquals("对端执行失败（原因代码：RUN_FAILED）", row(id).errorText());
    }

    @Test
    void fiveConsecutiveFailuresMoveTheDelegationToManualAndStopPolling() {
        String id = delegateText("分析近 7 天的告警");
        peer.failNext = 5;
        for (int i = 1; i <= 4; i++) {
            sweepAfter(i == 1 ? 15 : 30);
            assertEquals(SENT, status(id), "第 " + i + " 次失败");
            assertEquals(i, row(id).failures());
            assertEquals(utc().plusSeconds(30), row(id).nextCheckAt());
        }
        sweepAfter(30);
        assertEquals(MANUAL, status(id));
        assertEquals(5, row(id).failures());
        assertTrue(row(id).errorText().contains("连续 5 次回查失败"), row(id).errorText());
        assertNotNull(row(id).finishedAt());
        assertEquals(List.of("CREATED", "SENT", "MANUAL", "REPORTED"), events(id));
        var runs = reportRuns(id);
        assertEquals(1, runs.size());
        assertTrue(mapper.findConversation(mapper.findRun(runs.getFirst()).conversationId()).title().contains("待人工核对"));
        // 转人工后不再回查。
        sweepAfter(30);
        sweepAfter(30);
        assertEquals(5, peer.requests.stream().filter(request -> request.startsWith("GET /tasks/")).count());
    }

    @Test
    void aSuccessfulCheckResetsTheFailureCount() {
        String id = delegateText("分析近 7 天的告警");
        peer.failNext = 2;
        sweepAfter(15);
        sweepAfter(30);
        assertEquals(2, row(id).failures());
        sweepAfter(30);
        assertEquals(SENT, status(id));
        assertEquals(0, row(id).failures());
        peer.failNext = 4;
        for (int i = 0; i < 4; i++) sweepAfter(30);
        assertEquals(4, row(id).failures());
        assertEquals(SENT, status(id));
    }

    @Test
    void terminalStatesCarryThePeersReason() {
        // 对端执行失败：原因代码加说明。
        String failed = delegateText("失败的一项");
        peer.question = "模型调用超时";
        peer.polls(FakeA2aPeer.FAILED);
        sweepAfter(15);
        assertEquals(FAILED, status(failed));
        assertEquals("对端执行失败（原因代码：RUN_FAILED）：模型调用超时", row(failed).errorText());
        assertEquals(List.of("CREATED", "SENT", "FAILED", "REPORTED"), events(failed));
        assertEquals(1, reportRuns(failed).size());
        // 对端拒绝。
        peer.question = null;
        peer.polls(FakeA2aPeer.REJECTED);
        String rejected = delegateText("被拒的一项");
        sweepAfter(15);
        assertEquals(REJECTED, status(rejected));
        assertEquals("对端拒绝了任务", row(rejected).errorText());
        assertTrue(eventDetails(rejected).contains("remoteTask=" + row(rejected).remoteTaskId() + " reason=REJECTED"));
        assertEquals(1, reportRuns(rejected).size());
        // 对端侧已取消。
        peer.polls(FakeA2aPeer.CANCELED);
        String canceled = delegateText("被取消的一项");
        sweepAfter(15);
        assertEquals(CANCELED, status(canceled));
        assertEquals("任务已取消", row(canceled).errorText());
        assertEquals(1, reportRuns(canceled).size());
        // 结束后不再回查。
        int polls = peer.pollsReceived();
        sweepAfter(60);
        assertEquals(polls, peer.pollsReceived());
    }

    @Test
    void authRequiredAndContractViolationsGoManualKeepingTheRawReceipt() {
        String auth = delegateText("需要授权的一项");
        peer.polls(FakeA2aPeer.AUTH_REQUIRED);
        sweepAfter(15);
        assertEquals(MANUAL, status(auth));
        assertEquals("AUTH_REQUIRED", row(auth).remoteStatus());
        assertEquals("对端要求补充授权，需人工核实授权", row(auth).errorText());
        assertEquals(List.of("CREATED", "SENT", "MANUAL", "REPORTED"), events(auth));
        assertTrue(eventDetails(auth).contains("reason=AUTH_REQUIRED"));
        // 回执不符契约：保留脱敏后的原数据供人工核对。
        String broken = delegateText("回执坏掉的一项");
        clock.advance(15);
        peer.breakNext = "{\"task\":{\"id\":\"\",\"contextId\":\"\",\"status\":{\"state\":\"TASK_STATE_QUEUED\"}}}";
        delegations.sweep();
        assertEquals(MANUAL, status(broken));
        assertEquals("对端回执不符合契约，已转人工核对", row(broken).errorText());
        assertTrue(row(broken).result().contains("TASK_STATE_QUEUED"));
        assertNotNull(row(broken).finishedAt());
        assertEquals(List.of("CREATED", "SENT", "MANUAL", "REPORTED"), events(broken));
        assertEquals(1, reportRuns(broken).size());
        // 对端返回 404（任务号在对端不存在）：按回查失败累计。
        String missing = delegateText("查不到的一项");
        jdbc.update("update pm_a2a_delegation set remote_task_id='vanished' where id=?", missing);
        sweepAfter(30);
        assertEquals(SENT, status(missing));
        assertEquals(1, row(missing).failures());
        assertEquals(utc().plusSeconds(30), row(missing).nextCheckAt());
    }

    @Test
    void undeliverableReportsAreRecordedAndNotRetried() {
        // 员工已停用：结果照常保存，回报记为未送达并留痕，不再重试。
        String disabled = delegateText("停用前发起的一项");
        peer.polls(FakeA2aPeer.COMPLETED);
        jdbc.update("update pm_agent_definition set enabled=false where id=?", worker.id());
        sweepAfter(15);
        assertEquals(COMPLETED, status(disabled));
        assertEquals(List.of(), reportRuns(disabled));
        assertNotNull(row(disabled).reportedAt());
        assertEquals("回报未送达：AGENT_DISABLED", row(disabled).errorText());
        assertEquals("system", auditActors("A2A_REPORT_SKIPPED").getFirst());
        assertTrue(auditPayloads("A2A_REPORT_SKIPPED").getFirst().contains("AGENT_DISABLED"));
        sweepAfter(30);
        assertEquals(1, auditPayloads("A2A_REPORT_SKIPPED").size());
        // 发起人已失效（不再有权操作员工）：同样记录后不再循环。
        jdbc.update("update pm_agent_definition set enabled=true where id=?", worker.id());
        String orphan = delegateText("发起人失效的一项");
        permissions.put(2L, List.of());
        peer.polls(FakeA2aPeer.CANCELED);
        try {
            sweepAfter(15);
        } finally {
            permissions.put(2L, USER_GRANTS);
        }
        assertEquals(CANCELED, status(orphan));
        assertEquals(List.of(), reportRuns(orphan));
        assertEquals("任务已取消；回报未送达：REQUESTER_INVALID", row(orphan).errorText());
        sweepAfter(30);
        assertEquals(2, auditPayloads("A2A_REPORT_SKIPPED").size());
    }

    @Test
    void transientReportFailuresAreRetriedUpToFiveTimes() {
        String id = delegateText("分析近 7 天的告警");
        var conversations = mock(AgentConversationService.class);
        when(conversations.startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("数字员工待执行的对话轮次达到上限"));
        delegations.setConversations(conversations);
        peer.polls(FakeA2aPeer.COMPLETED);
        for (int i = 1; i <= 4; i++) {
            sweepAfter(i == 1 ? 15 : 30);
            assertEquals(COMPLETED, status(id));
            assertEquals(i, row(id).failures(), "第 " + i + " 次回报失败");
            assertNull(row(id).reportedAt());
            assertEquals(utc().plusSeconds(30), row(id).nextCheckAt());
        }
        sweepAfter(30);
        assertNotNull(row(id).reportedAt());
        assertTrue(row(id).errorText().contains("回报未送达：多次尝试失败"));
        sweepAfter(60);
        verify(conversations, times(5)).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void sendingRowsStuckForAMinuteBecomeUnknown() {
        String id = delegateText("分析近 7 天的告警");
        // 进程在发送途中退出：SENDING 停留不到一分钟时先不动。
        jdbc.update("update pm_a2a_delegation set status='SENDING',remote_task_id=null,updated_at=? where id=?", utc(), id);
        sweepAfter(59);
        assertEquals(SENDING, status(id));
        sweepAfter(2);
        assertEquals(UNKNOWN, status(id));
        assertEquals("结果未知，已转人工核对", row(id).errorText());
        assertEquals(1, reportRuns(id).size());
        assertEquals(1, peer.sends());
    }

    @Test
    void nothingIsSweptWhileTheDelegationSwitchIsOff() {
        String id = delegateText("分析近 7 天的告警");
        open(false, true, false, "");
        peer.polls(FakeA2aPeer.COMPLETED);
        sweepAfter(60);
        assertEquals(0, peer.pollsReceived());
        assertEquals(SENT, status(id));
        assertEquals(List.of(), reportRuns(id));
    }

    @Test
    void theWatchComponentSweepsEveryFiveSecondsAndSurvivesFailures() throws Exception {
        assertEquals(5000, A2aDelegationWatch.class.getMethod("sweep").getAnnotation(Scheduled.class).fixedDelay());
        var delegations = mock(A2aDelegations.class);
        var watch = new A2aDelegationWatch(delegations);
        doThrow(new IllegalStateException("数据库暂不可用")).doNothing().when(delegations).sweep();
        assertDoesNotThrow(watch::sweep);
        assertDoesNotThrow(watch::sweep);
        verify(delegations, times(2)).sweep();
    }
}
