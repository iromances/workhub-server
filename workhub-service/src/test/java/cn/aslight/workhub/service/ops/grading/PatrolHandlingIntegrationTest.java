package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.util.List;

import static cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatrolHandlingIntegrationTest extends PatrolWorkflowFixture {
    @Test void noDuplicateP3ConversionAndNoLostDeadlineAfterAssignment() {
        accept(graded("improve", "P3", null), PROD);
        var first = active();
        var missing = command(first, "ACK").put("nextAction", "安排计划");
        assertThrows(IllegalArgumentException.class, () -> act(first, "dev", missing));
        assertThrows(IllegalArgumentException.class, () -> PatrolAction.parse(missing.put("role", "DUTY_LEAD")));
        assertThrows(PatrolException.class, () -> acknowledge(first, "other"));
        assertEquals(1, active().version);
        var ack = acknowledge(first, "dev");
        assertEquals(IMPROVEMENT, ack.handlingStatus);
        assertEquals(ack.version, acknowledge(first, "dev").version);
        assertThrows(PatrolException.class, () -> act(first, "dev", command(first, "ACK")
                .put("nextAction", "不同请求内容").put("nextUpdateAt", clock.instant().plusSeconds(900).toString())));
        var scheduled = act(ack, "dev", command(ack, "SCHEDULE").put("iteration", "R26").put("owner", "dev")
                .put("acceptanceAt", clock.instant().plusSeconds(20 * 86400L).toString()));
        assertEquals(SCHEDULED, scheduled.handlingStatus);
        assertThrows(IllegalArgumentException.class, () -> act(scheduled, "dev", command(scheduled, "CONVERT")));
        var conversion = command(scheduled, "CONVERT").put("reason", "跟进监控指标交付");
        var converted = act(scheduled, "dev", conversion);
        assertEquals(converted.ticketId, act(scheduled, "dev", conversion).ticketId);
        assertEquals(1, count("pm_iteration_ticket"));
        assertEquals("P3", ticketMapper.findById(converted.ticketId).getSeverity());
        assertEquals(scheduled.plan, converted.plan);
        when(permissions.permissionCodes((long) "backup".hashCode())).thenReturn(List.of(
                "ops:system-alert:manage", "demand:ticket:view"));
        assertThrows(IllegalArgumentException.class, () -> act(converted, "dev",
                command(converted, "ASSIGN").put("owner", "backup").put("reason", "无工单处置权限")));
        assertEquals("dev", active().owner);
        var reassigned = act(converted, "dev", command(converted, "ASSIGN").put("owner", "primary").put("reason", "移交"));
        assertEquals(first.detectedAt, reassigned.detectedAt);
        assertEquals(first.timing.respondDueAt(), reassigned.timing.respondDueAt());
        assertEquals("dev", reassigned.acknowledgedBy);
        assertThrows(PatrolException.class, () -> act(converted, "dev", command(converted, "START")));
    }

    @Test void successorRequiresNewWorkAndKeepsTheOriginalDeliveryAndClock() {
        accept(report("original-ticket", "P1"), PROD);
        var first = acknowledge(active(), "primary");
        var follow = command(first, "FOLLOW_UP").put("reason", "上线后写入异常持续，需要开发批量限流");
        assertThrows(AccessDeniedException.class, () -> act(first, "primary", follow));
        assertFalse(ticketMapper.finishedAssessments(List.of(first.ticketId)).contains(first.ticketId));
        jdbc.update("UPDATE pm_iteration_ticket SET status='RELEASED', release_version='R1', version=version+1 WHERE id=?", first.ticketId);
        assertEquals(List.of(first.id), store.delivered(List.of(first.id)));
        assertThrows(IllegalArgumentException.class, () -> act(first, "primary", command(first, "FOLLOW_UP")));
        var next = act(first, "primary", follow);
        assertEquals(next.ticketId, act(first, "primary", follow).ticketId);
        assertEquals(first.id, next.id);
        assertEquals(first.ticketId, next.predecessorTicketId);
        assertNotEquals(first.ticketId, next.ticketId);
        assertEquals("RELEASED", ticketMapper.findById(first.ticketId).getStatus());
        assertEquals("R1", ticketMapper.findById(first.ticketId).getReleaseVersion());
        assertEquals("PENDING_DEV", ticketMapper.findById(next.ticketId).getStatus());
        assertEquals(first.detectedAt, next.detectedAt);
        assertEquals(first.acknowledgedAt, next.acknowledgedAt);
        assertEquals(2, count("pm_iteration_ticket"));
        assertTrue(store.delivered(List.of(first.id)).isEmpty());
        assertThrows(AccessDeniedException.class, () -> act(next, "primary", command(next, "FOLLOW_UP").put("reason", "重复")));
        var request = PatrolAction.parse(command(next, "RECHECK").put("triggerPoint", "DIRECT"));
        assertThrows(PatrolException.class, () -> tx.execute(t ->
                handling.executeForTicket(next.id, first.ticketId, request, "primary")));
        assertEquals(0, count("ops_ticket_recheck_attempt"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "REPEATED_DEBIT_ONGOING,P0,P0-03,fund", "ACCOUNTING_ERROR,P1,P1-04,fund",
            "SENSITIVE_LEAK,P0,P0-06,data", "IRREVERSIBLE_DATA_LOSS,P0,P0-05,data"
    })
    void forcedFactsRequireAuthorizedVerificationAndReachTheSpecialist(String fact, String level, String rule, String specialist) {
        var r = graded("forced", "P3", "MINOR");
        var risk = (ObjectNode) r.at("/findings/0/risk");
        risk.putArray("forcedFacts").addObject().put("code", fact).put("evidenceKey", "e1");
        accept(r, PROD);
        var raw = active();
        assertTrue(raw.needsVerification);
        assertEquals("P3", raw.currentSeverity);
        assertNull(raw.ticketId);
        assertTrue(raw.trustedFacts.isEmpty());
        var verify = command(raw, "VERIFY").put("reason", "回查原始证据及受影响对象").put("observedAt", clock.instant().toString());
        verify.putArray("evidenceRefs").add("e1");
        verify.set("risk", risk);
        assertThrows(AccessDeniedException.class, () -> act(raw, "primary", verify));
        var input = json.createObjectNode().put("assessmentId", raw.id).put("suggestedSeverity", "P3");
        input.set("risk", risk);
        var preview = queryService().preview(input, "lead");
        var approved = act(raw, "lead", verify);
        assertEquals(preview.grade(), approved.grade);
        assertEquals(preview.route(), approved.route);
        assertEquals(preview.timing(), approved.timing);
        assertEquals(level, approved.currentSeverity);
        assertEquals(rule, approved.grade.matchedRules().getFirst().rule());
        assertTrue(approved.route.recipients().contains(specialist));
        assertEquals(level, ticketMapper.findById(approved.ticketId).getSeverity());
        assertEquals("P0".equals(level) ? 1 : 0,
                deliveries.list(approved.id).stream().filter(d -> specialist.equals(d.target())).count());
        var untrusted = command(approved, "VERIFY").put("reason", "撤销").put("observedAt", clock.instant().toString());
        untrusted.putArray("evidenceRefs").add("e1");
        untrusted.set("risk", graded("weaker", "P3", "MINOR").at("/findings/0/risk"));
        assertThrows(AccessDeniedException.class, () -> act(approved, "primary", untrusted));
        assertEquals(level, active().currentSeverity);
    }

    @Test void originalTimesSurviveDowngradeAndLeadCannotApproveOwnRequest() {
        accept(report("p1", "P1"), PROD);
        var first = active();
        clock.advance(1860);
        var ack = acknowledge(first, "primary");
        assertTrue(ack.responseOverdue);
        assertNull(ack.startedAt);
        accept(graded("p2", "P2", "MODERATE"), PROD);
        var after = active();
        var req = command(after, "REQUEST_DOWNGRADE").put("reason", "确认损失范围").put("severity", "P2");
        req.putArray("evidenceRefs").add("e1");
        var pending = act(after, "primary", req);
        var approve = command(pending, "APPROVE_DOWNGRADE").put("reason", "核对原始证据");
        approve.putArray("evidenceRefs").add("e1");
        assertThrows(AccessDeniedException.class, () -> act(pending, "primary", approve));
        verify(audit).denied(eq("primary"), eq("APPROVE_DOWNGRADE"), eq(pending.id), any());
        var approved = act(pending, "lead", approve);
        assertEquals("P2", approved.currentSeverity);
        var basis = queryService().ticketSeverities(List.of(first.ticketId), "primary").getFirst().severityBasis();
        assertTrue(basis.downgraded());
        assertEquals("确认损失范围", basis.approvalReason());
        assertEquals("A01", basis.hits().getFirst().rule());
        assertEquals("P1", approved.peakSeverity);
        assertEquals("P1", approved.initialSeverity);
        assertEquals(first.timing.respondDueAt(), approved.timing.respondDueAt());
        assertTrue(approved.responseOverdue);
        assertEquals("P2", ticketMapper.findById(first.ticketId).getSeverity());
    }

    @Test void deadlineChangeRequiresTwoDistinctApproversBeforeOriginalDeadline() {
        accept(report("p2", "P2"), PROD);
        var a = acknowledge(active(), "primary");
        var requested = a.timing.submitDueAt().plusSeconds(86400);
        var request = command(a, "REQUEST_EXTENSION").put("targetDate", requested.toString())
                .put("targetType", "SUBMIT").put("reason", "外部依赖尚未完成");
        request.putArray("evidenceRefs").add("e1");
        var pending = act(a, "primary", request);
        var business = act(pending, "biz", command(pending, "APPROVE_BUSINESS").put("reason", "确认业务影响"));
        assertEquals(a.timing.submitDueAt(), business.timing.submitDueAt());
        var approve = command(business, "APPROVE_SYSTEM").put("reason", "确认技术可行性");
        assertThrows(AccessDeniedException.class, () -> act(business, "biz", approve));
        var approved = act(business, "dev", approve);
        assertEquals(requested, approved.timing.submitDueAt());
        assertNull(approved.pendingChange);
        assertEquals(a.timing.respondDueAt(), approved.timing.respondDueAt());
        clock.advance(9 * 86400);
        assertThrows(RuntimeException.class, () -> act(approved, "primary", request.put("requestId", "late")
                .put("expectedVersion", approved.version).put("targetDate", clock.instant().plusSeconds(86400).toString())));
        assertEquals(requested, active().timing.submitDueAt());
    }

    @Test void originalEnvironmentAndSeparateReviewersRequiredAfterFailedRetry() {
        accept(report("urgent", "P0"), PROD);
        var a = acknowledge(active(), "primary");
        var req = command(a, "RECHECK").put("triggerPoint", "DIRECT").put("fixVersion", "fix-1")
                .put("evidence", "变更单-001").put("acceptanceCriteria", "业务连续成功");
        var queued = act(a, "primary", req);
        assertEquals("PROD", attempts.find(queued.attemptId).targetEnv());
        when(legacy.startAssessmentAttempt(any(), any())).thenThrow(new IllegalStateException("演练不可用")).thenReturn("retry");
        rechecks.process(queued.attemptId);
        assertEquals("FAILED", attempts.find(queued.attemptId).status());
        var failed = active();
        assertEquals(PROCESSING, failed.handlingStatus);
        var retry = act(failed, "primary", command(failed, "RETRY_RECHECK").put("reason", "环境已恢复"));
        assertNotEquals(failed.attemptId, retry.attemptId);
        assertEquals(2, attempts.find(retry.attemptId).attemptNo());
        rechecks.process(retry.attemptId);
        answer(retry, "retry", PROD, true);
        var pending = active();
        assertEquals(AWAITING_CONFIRMATION, pending.handlingStatus);
        var review = command(pending, "REVIEW").put("evidence", "核对变更和原检查").put("businessMetrics", "业务成功率恢复");
        assertThrows(AccessDeniedException.class, () -> act(pending, "primary", review));
        var reviewed = act(pending, "backup", review);
        assertTrue(reviewed.active());
        var confirm = command(reviewed, "CONFIRM").put("reason", "核实原范围");
        assertThrows(AccessDeniedException.class, () -> act(reviewed, "primary", confirm));
        assertThrows(AccessDeniedException.class, () -> act(reviewed, "backup", confirm));
        var closed = act(reviewed, "lead", confirm);
        assertEquals(CLOSED, closed.handlingStatus);
        assertFalse(closed.active());
        assertNotNull(closed.reviewDueAt);
        assertEquals(closed.reviewDueAt, closed.nextDueAt);
        assertTrue(ticketMapper.finishedAssessments(List.of(closed.ticketId)).contains(closed.ticketId));
        verify(legacy, times(1)).proposeCheck(any(), eq("lead"));
        var reopened = act(closed, "lead", command(closed, "REOPEN").put("reason", "结论有误"));
        assertEquals(a.detectedAt, reopened.detectedAt);
        assertEquals(a.timing.respondDueAt(), reopened.timing.respondDueAt());
        assertEquals(a.ticketId, reopened.ticketId);
    }

    @Test void transferringTheTicketDoesNotLetThePersonWhoSubmittedTheFixReviewIt() {
        accept(report("transfer", "P0"), PROD);
        var initial = acknowledge(active(), "primary");
        var assigned = act(initial, "primary", command(initial, "ASSIGN").put("owner", "lead").put("reason", "接手整改"));
        var queued = act(assigned, "lead", command(assigned, "RECHECK").put("triggerPoint", "DIRECT")
                .put("fixVersion", "fix-transfer").put("evidence", "修复记录").put("acceptanceCriteria", "原检查通过"));
        when(legacy.startAssessmentAttempt(any(), any())).thenReturn("fix-transfer");
        rechecks.process(queued.attemptId);
        answer(queued, "fix-transfer", PROD, true);
        var pending = active();
        var delegated = act(pending, "lead", command(pending, "ASSIGN").put("owner", "dev").put("reason", "接班"));
        var review = command(delegated, "REVIEW").put("evidence", "核对变更").put("businessMetrics", "业务恢复");
        assertThrows(AccessDeniedException.class, () -> act(delegated, "lead", review));
        var reviewed = act(delegated, "backup", review);
        assertThrows(AccessDeniedException.class, () -> act(reviewed, "lead", command(reviewed, "CONFIRM").put("reason", "试图自审")));
        assertThrows(PatrolException.class, () -> act(reviewed, "dev", command(reviewed, "ASSIGN")
                .put("owner", "backup").put("reason", "复核人接手")));
        assertEquals(AWAITING_CONFIRMATION, active().handlingStatus);
    }

    @Test void onlyTheLiveAttemptCanUseMemoryForItsBoundDeliveryAndEnvironment() {
        accept(report("memory", "P1"), PROD);
        var a = acknowledge(active(), "primary");
        jdbc.update("UPDATE pm_iteration_ticket SET status='PENDING_RELEASE', test_env_code='TEST', commit_sha='sha-1' WHERE id=?", a.ticketId);
        rechecks.transitioned(ticketMapper.findById(a.ticketId), "PENDING_RELEASE");
        var queued = active();
        String run = "memory-recheck";
        var time = LocalDateTime.now(clock);
        var chat = new AgentConversationEntity(run, "agent", "复查", null, null,
                0, "owner", 0, time, time, AgentConversationEntity.TICKET_RECHECK, "patrol-attempt:" + queued.attemptId);
        assertFalse(rechecks.authorizesMemory(run, chat, TEST));
        when(legacy.startAssessmentAttempt(any(), any())).thenReturn(run);
        rechecks.process(queued.attemptId);
        when(agents.findRun(run)).thenReturn(new AgentRunEntity(run, "agent", "recheck", "owner", "{}",
                json.writeValueAsString(new AgentRunSpec("", List.of(TEST))), "{}", "RUNNING", 1, 1, false,
                null, null, null, null, null, 0, time, time, run, "", null));
        assertTrue(rechecks.authorizesMemory(run, chat, TEST));
        assertFalse(rechecks.authorizesMemory(run, chat, PROD));
        assertFalse(rechecks.authorizesMemory("other", chat, TEST));
        assertFalse(rechecks.authorizesMemory(run, chat, new AgentScope("BL000013", "TEST")));
        jdbc.update("UPDATE pm_iteration_ticket SET test_env_code='UAT' WHERE id=?", a.ticketId);
        assertFalse(rechecks.authorizesMemory(run, chat, TEST));
        jdbc.update("UPDATE pm_iteration_ticket SET test_env_code='TEST', commit_sha='sha-2' WHERE id=?", a.ticketId);
        assertFalse(rechecks.authorizesMemory(run, chat, TEST));
        jdbc.update("UPDATE pm_iteration_ticket SET commit_sha='sha-1' WHERE id=?", a.ticketId);
        assertTrue(rechecks.authorizesMemory(run, chat, TEST));
        answer(queued, run, TEST, true);
        assertFalse(rechecks.authorizesMemory(run, chat, TEST));
    }

    @Test void testPassDoesNotClearProductionAndLateResultOnlyCompletesItsOwnAttempt() {
        accept(report("prod", "P1"), PROD);
        var a = acknowledge(active(), "primary");
        when(legacy.startAssessmentAttempt(any(), any())).thenReturn("test", "prod1", "prod2", "prod3");
        jdbc.update("UPDATE pm_iteration_ticket SET status='PENDING_RELEASE', test_env_code='TEST', commit_sha='sha-1' WHERE id=?", a.ticketId);
        rechecks.transitioned(ticketMapper.findById(a.ticketId), "PENDING_RELEASE");
        var test = active();
        assertEquals("TEST", attempts.find(test.attemptId).targetEnv());
        rechecks.process(test.attemptId);
        answer(test, "test", TEST, true);
        assertEquals(PROCESSING, active().handlingStatus);
        assertNull(active().resolvedAt);
        jdbc.update("UPDATE pm_iteration_ticket SET status='RELEASED', release_version='release-1', version=version+1 WHERE id=?", a.ticketId);
        rechecks.transitioned(ticketMapper.findById(a.ticketId), "RELEASED");
        var first = active();
        rechecks.process(first.attemptId);
        answer(first, "prod1", PROD, false);
        assertEquals(PROCESSING, active().handlingStatus);
        assertTrue(active().needsVerification);
        assertEquals("RELEASED", ticketMapper.findById(a.ticketId).getStatus());
        clock.advance(60);
        accept(report("again", "P1"), PROD);
        assertEquals(a.ticketId, active().ticketId);
        assertEquals(1, count("pm_iteration_ticket"));
        jdbc.update("UPDATE pm_iteration_ticket SET release_version='release-2', version=version+1 WHERE id=?", a.ticketId);
        rechecks.transitioned(ticketMapper.findById(a.ticketId), "RELEASED");
        var second = active();
        rechecks.process(second.attemptId);
        jdbc.update("UPDATE pm_iteration_ticket SET release_version='release-3', version=version+1 WHERE id=?", a.ticketId);
        rechecks.transitioned(ticketMapper.findById(a.ticketId), "RELEASED");
        var third = active();
        rechecks.process(third.attemptId);
        answer(third, "prod3", PROD, true);
        assertEquals(AWAITING_CONFIRMATION, active().handlingStatus);
        var version = active().version;
        answer(second, "prod2", PROD, false);
        assertEquals("UNRESOLVED", attempts.find(second.attemptId).status());
        assertEquals("RESOLVED", attempts.find(third.attemptId).status());
        assertEquals(version, active().version);
        assertEquals(third.attemptId, active().attemptId);
        assertEquals(AWAITING_CONFIRMATION, active().handlingStatus);
        assertEquals(4, attempts.list(a.id).size());
        var review = command(active(), "REVIEW").put("evidence", "复核").put("businessMetrics", "业务恢复");
        jdbc.update("UPDATE pm_iteration_ticket SET release_version='release-4' WHERE id=?", a.ticketId);
        assertThrows(PatrolException.class, () -> act(third, "backup", review));
        jdbc.update("UPDATE pm_iteration_ticket SET release_version='release-3' WHERE id=?", a.ticketId);
        when(reports.findings("prod3")).thenReturn(null);
        assertThrows(PatrolException.class, () -> act(third, "backup", review));
    }

    @Test void recurrenceLinksHistoryAndMiscloseRestoresPriorClockWithoutDuplicateTicket() {
        accept(report("original", "P2"), PROD);
        var a = acknowledge(active(), "primary");
        var queued = act(a, "primary", command(a, "RECHECK").put("triggerPoint", "DIRECT").put("fixVersion", "fix-1")
                .put("evidence", "变更单-001").put("acceptanceCriteria", "检查通过"));
        when(legacy.startAssessmentAttempt(any(), any())).thenReturn("passed");
        rechecks.process(queued.attemptId);
        answer(queued, "passed", PROD, true);
        var pending = active();
        var closed = act(pending, "backup", command(pending, "REVIEW").put("evidence", "复核").put("businessMetrics", "业务恢复"));
        assertFalse(closed.active());
        assertTrue(ticketMapper.finishedAssessments(List.of(closed.ticketId)).contains(closed.ticketId));
        clock.advance(60);
        accept(report("recurrence", "P1"), PROD);
        var recurrence = active();
        assertEquals(RECURRENCE, recurrence.handlingStatus);
        assertEquals(a.id, recurrence.previousId);
        assertEquals(a.ticketId, recurrence.previousTicketId);
        assertNull(recurrence.ticketId);
        assertEquals(1, count("pm_iteration_ticket"));
        var restore = command(recurrence, "RESTORE_ROUND").put("reason", "原问题未消除");
        when(permissions.permissionCodes((long) "lead".hashCode())).thenReturn(List.of("ops:system-alert:manage"));
        assertThrows(AccessDeniedException.class, () -> act(recurrence, "lead", restore));
        when(permissions.permissionCodes((long) "lead".hashCode())).thenReturn(List.of("ops:system-alert:manage",
                "demand:ticket:view", "demand:ticket:operate"));
        act(recurrence, "lead", restore);
        assertEquals(a.id, active().id);
        assertFalse(ticketMapper.finishedAssessments(List.of(a.ticketId)).contains(a.ticketId));
        assertEquals(a.acknowledgedAt, active().acknowledgedAt);
        assertEquals(a.detectedAt, active().detectedAt);
        // 复发预警由 P2 升为 P1，时限须从原发现时间收紧至 30 分钟，不能从复发时刻重算。
        assertEquals(a.detectedAt.plusSeconds(1800), active().timing.respondDueAt());
        assertEquals(a.timing.respondDueAt(), journal.read(store.history(a.id, active().version, 1).getFirst().stateJson()).timing.respondDueAt());
        assertEquals(1, count("pm_iteration_ticket"));
    }

    private void answer(PatrolAssessment a, String run, AgentScope target, boolean passed) {
        var time = LocalDateTime.now(clock);
        var result = report(run, "P1");
        ((ObjectNode) result.at("/findings/0")).put("key", "r1").put("disposition", passed ? "RESOLVED" : "OPEN");
        ((ObjectNode) result.at("/evidence/0")).put("targetKey", "r1").put("environment", target.environmentCode());
        when(reports.findings(run)).thenReturn(result);
        when(agents.findRun(run)).thenReturn(new AgentRunEntity(run, "agent", "recheck", "owner", "{}",
                json.writeValueAsString(new AgentRunSpec("", List.of(target))), "{}", "COMPLETED", 1, 1, false,
                null, null, null, null, null, 0, time, time, run, "", null));
        when(agents.findConversation(run)).thenReturn(new AgentConversationEntity(run, "agent", "复查", null, null,
                0, "owner", 0, time, time, AgentConversationEntity.TICKET_RECHECK, "patrol-attempt:" + a.attemptId));
        rechecks.afterTurn(run);
    }
}
