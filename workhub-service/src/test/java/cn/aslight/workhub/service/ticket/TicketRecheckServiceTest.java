package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.TicketRecheckEntity;
import cn.aslight.workhub.model.ticket.TicketRecheckModels.TriggerRequest;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.patrol.PatrolCheckService;
import cn.aslight.workhub.service.ops.signal.PatrolSignalTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工单复查与基线回流（REQ-8537152e，T-12，AC-15、AC-16）：待上线、已上线各起一轮复查，报告回写工单；
 * 同一触发点只起一次；未解决通知责任人；已关闭工单的签名起草成停用的应检项提议，人确认后才生效。
 * 巡检员工 agent-1（巡检员工甲）负责 BL000012，上级是 boss-1（巡检负责人）。当前时间 2026-12-19T02:00Z。
 */
class TicketRecheckServiceTest extends PatrolSignalTestBase {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);
    private static final String SIGNATURE = "3c1f" + "a".repeat(60);
    private static final String BOTH_ENVS = "[{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"" + ENV + "\"},"
            + "{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"TEST\"}]";
    private static final String NO_AGENT = "没有可用的巡检员工：请在信号配置里为这条业务线指定，或在组织关系里给它配下属";

    private TicketRecheckService service;
    private PatrolCheckService checks;
    private boolean recheckEnabled = true;
    private long ticketSequence = 10;

    @BeforeEach
    void inspectionTeam() {
        when(agentMapper.findAgent("agent-1")).thenReturn(staff("agent-1", "巡检员工甲", BOTH_ENVS));
        when(agentMapper.findAgent("boss-1")).thenReturn(staff("boss-1", "巡检负责人", "[]"));
        BusinessLineMapper lines = org.mockito.Mockito.mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode(LINE);
        line.setSupportedEnvironments("PROD, TEST");
        when(lines.findByCode(LINE)).thenReturn(line);
        checks = new PatrolCheckService(requiredCheckMapper, roster, audit, json);
        service = newService();
        stubTurns("run-1", "run-2", "run-3");
        enableLine(LINE, ENV, "agent-1", false);
    }

    /** 让起复查轮次依次返回这些轮次标识（会话 conv-1、conv-2…）；最后一个之后一直返回最后一个。 */
    private void stubTurns(String... runIds) {
        var turns = new java.util.ArrayList<AgentConversationService.SystemTurn>();
        for (int index = 0; index < runIds.length; index++) {
            turns.add(new AgentConversationService.SystemTurn("conv-" + (index + 1), "msg-" + runIds[index], run(runIds[index], "QUEUED")));
        }
        turnIndex = 0;
        org.mockito.Mockito.doAnswer(invocation -> turns.get(Math.min(turnIndex++, turns.size() - 1)))
                .when(conversations).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    private int turnIndex = 0;

    private TicketRecheckService newService() {
        TicketRecheckService created = new TicketRecheckService(ticketMapper, ticketLogMapper, recheckMapper, agentMapper, reportService,
                relationMapper, org.mockito.Mockito.mock(BusinessLineMapper.class), configs, checks,
                new ClosedLoopSwitches(false, false, false, recheckEnabled, "platform-owner", 24), notifications, json, manager, clock);
        org.springframework.test.util.ReflectionTestUtils.setField(created, "signalLifecycle", lifecycle);
        created.wire(conversations, coordinator);
        return created;
    }

    /** 一张巡检自动建的工单：有签名，研发负责人 dev-1、上线负责人 ops-1、建单人 creator。 */
    private IterationTicketEntity patrolTicket(String status) {
        return patrolTicket(status, SIGNATURE);
    }

    private IterationTicketEntity patrolTicket(String status, String signature) {
        IterationTicketEntity entity = new IterationTicketEntity();
        entity.setTicketNo("TK-" + (++ticketSequence));
        entity.setTitle("支付网关回调超时");
        entity.setSeverity("P1");
        entity.setStatus(status);
        entity.setBusinessLineCode(LINE);
        entity.setEnvironmentCode(ENV);
        entity.setSourceType("AGENT_PATROL");
        entity.setSourceAgentId("agent-1");
        entity.setSignature(signature);
        entity.setProblemSummary("支付回调大量超时");
        entity.setEvidenceSummary("5 分钟内 300 次 SocketTimeout");
        entity.setRootCause("连接池耗尽");
        entity.setFixSuggestion("调大连接池并加超时重试");
        entity.setTestEnvCode("test");
        entity.setDevOwner("dev-1");
        entity.setReleaseOwner("ops-1");
        entity.setCreatedBy("creator");
        entity.setOccurrenceCount(1);
        entity.setCreatedAt(T0);
        entity.setUpdatedAt(T0);
        ticketMapper.insert(entity);
        return entity;
    }

    /** 给一张工单起一轮复查并拿到它的记录（run-1、run-2… 依次）。 */
    private TicketRecheckEntity startedRecheck(String ticketStatus, String triggerStatus) {
        IterationTicketEntity ticket = patrolTicket(ticketStatus);
        TicketRecheckEntity recheck = service.trigger(ticket.getId(), triggerStatus, false);
        assertNotNull(recheck);
        assertNotNull(recheck.getRunId());
        return recheck;
    }

    private TicketRecheckEntity startedRecheck(String triggerStatus) {
        return startedRecheck(IterationTicketStateRules.PENDING_DEV, triggerStatus);
    }

    private ObjectNode findings(String signature, String disposition, String verification) {
        ObjectNode report = json.createObjectNode();
        report.put("reportType", "INSPECTION");
        report.putArray("evidence").addObject().put("key", "proof").put("targetType", "FINDING").put("targetKey", "r1")
                .put("source", "巡检日志").put("result", "已查询").put("environment", ENV).put("observedAt", clock.instant().toString());
        report.putArray("findings").addObject().put("key", "r1").put("title", "原报错已清零").put("severity", "P1")
                .put("signature", signature).put("disposition", disposition).put("verificationStatus", verification)
                .put("domain", "SYSTEM_ALERT").put("analysis", "复查 24 小时日志，没有再出现");
        return report;
    }

    private List<String> ticketLogs(Long ticketId) {
        return jdbc.queryForList("SELECT action_type || ':' || note FROM pm_iteration_ticket_log WHERE ticket_id = ? ORDER BY id",
                String.class, ticketId);
    }

    /** 直接改工单上的字段（工单的更新语句不覆盖这些列）。 */
    private void setTicket(Long ticketId, String column, Object value) {
        jdbc.update("UPDATE pm_iteration_ticket SET " + column + " = ? WHERE id = ?", value, ticketId);
    }

    private static String expectedCode(String signature) throws Exception {
        return "SIG_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(signature.getBytes(StandardCharsets.UTF_8)))
                .substring(0, 12).toUpperCase(Locale.ROOT);
    }

    // ---- 触发 ----

    @Test
    void memoryFollowsTheRecheckRecordAndCurrentEnvironment() {
        var row = startedRecheck(IterationTicketStateRules.PENDING_RELEASE);
        var chat = new AgentConversationEntity(row.getConversationId(), row.getAgentId(), "复查", null, null,
                0, "owner-agent-1", 0, T0, T0, AgentConversationEntity.TICKET_RECHECK,
                row.getTicketId().toString(), null, null);
        assertTrue(service.authorizesMemory(row.getRunId(), chat, new AgentScope(LINE, "TEST")));
        assertFalse(service.authorizesMemory(row.getRunId(), chat, new AgentScope(LINE, ENV)));
        assertFalse(service.authorizesMemory("other-run", chat, new AgentScope(LINE, "TEST")));
        assertFalse(service.authorizesMemory(row.getRunId(), chat, new AgentScope("BL000013", "TEST")));
        setTicket(row.getTicketId(), "test_env_code", "UAT");
        assertFalse(service.authorizesMemory(row.getRunId(), chat, new AgentScope(LINE, "TEST")));
        assertTrue(service.authorizesMemory(row.getRunId(), chat, new AgentScope(LINE, "UAT")));
    }

    @Test
    void pendingReleaseStartsARecheckInTheTestEnvironment() {
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.PENDING_RELEASE);

        TicketRecheckEntity recheck = service.trigger(ticket.getId(), IterationTicketStateRules.PENDING_RELEASE, false);

        assertEquals(IterationTicketStateRules.PENDING_RELEASE, recheck.getTriggerStatus());
        assertEquals(TicketRecheckService.QUEUED, recheck.getStatus());
        assertEquals(ticket.getId(), recheck.getTicketId());
        assertEquals("run-1", recheck.getRunId());
        assertEquals("agent-1", recheck.getAgentId());
        assertEquals("conv-1", recheck.getConversationId());
        assertEquals(T0, recheck.getStartedAt());
        ArgumentCaptor<String> source = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> sourceRef = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(conversations).startPatrolTurn(eq("agent-1"), source.capture(), sourceRef.capture(), title.capture(), content.capture(),
                eq("owner-agent-1"), eq(new AgentScope(LINE, "TEST")));
        assertEquals(AgentConversationEntity.TICKET_RECHECK, source.getValue());
        assertEquals(String.valueOf(ticket.getId()), sourceRef.getValue(), "来源引用是工单标识");
        assertEquals("工单复查 " + ticket.getTicketNo() + " · 支付网关回调超时", title.getValue());
        String prompt = content.getValue();
        assertTrue(prompt.startsWith("【工单复查任务】工单 " + ticket.getTicketNo() + "「支付网关回调超时」已进入「待上线」"));
        assertTrue(prompt.contains("业务线：" + LINE + " / 环境：TEST"));
        assertTrue(prompt.contains("复查签名：" + SIGNATURE), "内容是原发现与签名");
        assertTrue(prompt.contains("- 问题现象：支付回调大量超时") && prompt.contains("- 初步根因：连接池耗尽"));
        assertTrue(prompt.contains("修复还没上线，请在 TEST 环境"), "待上线：在测试环境复核");
        assertFalse(prompt.contains("修复进展："), "没有修复进展时不列");
        assertTrue(prompt.contains("只读核查") && prompt.contains("恰好一条发现") && prompt.contains("signature 原样照抄"));
        assertTrue(prompt.contains("disposition=RESOLVED 且 verificationStatus=VERIFIED"));
        assertTrue(prompt.length() <= TicketRecheckPrompt.MAX_CONTENT);
        assertEquals(List.of("RECHECK:进入「待上线」，已起第 1 轮复查（巡检员工甲，TEST）"), ticketLogs(ticket.getId()));
        verify(coordinator).drain();
    }

    @Test
    void releaseStartsAnotherRecheckInTheTicketEnvironmentWithTheFixProgress() {
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.RELEASED);
        setTicket(ticket.getId(), "dev_summary", "连接池调到 50 并加超时重试");
        setTicket(ticket.getId(), "test_summary", "回归通过");
        setTicket(ticket.getId(), "release_version", "v2.3.1");

        TicketRecheckEntity recheck = service.trigger(ticket.getId(), IterationTicketStateRules.RELEASED, false);

        assertEquals(IterationTicketStateRules.RELEASED, recheck.getTriggerStatus());
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(conversations).startPatrolTurn(eq("agent-1"), eq(AgentConversationEntity.TICKET_RECHECK), anyString(), anyString(),
                content.capture(), eq("owner-agent-1"), eq(new AgentScope(LINE, ENV)));
        assertTrue(content.getValue().contains("已进入「已上线」"));
        assertTrue(content.getValue().contains("修复已上线，请确认线上原报错已经收敛"));
        assertTrue(content.getValue().contains("修复进展：\n- 开发说明：连接池调到 50 并加超时重试\n- 测试说明：回归通过\n- 上线版本：v2.3.1\n"));
        assertEquals(List.of("RECHECK:进入「已上线」，已起第 1 轮复查（巡检员工甲，PROD）"), ticketLogs(ticket.getId()));
    }

    @Test
    void theSameTriggerPointStartsOnlyOneRecheck() {
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.PENDING_RELEASE);
        service.trigger(ticket.getId(), IterationTicketStateRules.PENDING_RELEASE, false);

        TicketRecheckEntity again = service.trigger(ticket.getId(), IterationTicketStateRules.PENDING_RELEASE, false);
        service.onTransitioned(ticket.getId(), IterationTicketStateRules.PENDING_RELEASE);

        assertEquals(1, count("ops_ticket_recheck"), "边界：同一工单在同一触发点只起一次复查");
        assertNotNull(again);
        verify(conversations, times(1)).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        // 另一个触发点是另一轮，轮次数按这张工单的复查记录累计
        service.onTransitioned(ticket.getId(), IterationTicketStateRules.RELEASED);
        assertEquals(2, count("ops_ticket_recheck"));
        assertEquals(List.of("RECHECK:进入「待上线」，已起第 1 轮复查（巡检员工甲，TEST）", "RECHECK:进入「已上线」，已起第 2 轮复查（巡检员工甲，PROD）"),
                ticketLogs(ticket.getId()));
    }

    @Test
    void ticketsWithoutASignatureOrWithTheSwitchOffAreNotRechecked() {
        IterationTicketEntity manual = patrolTicket(IterationTicketStateRules.RELEASED, null);

        assertNull(service.trigger(manual.getId(), IterationTicketStateRules.RELEASED, false), "手工建的工单没有原发现与签名，不复查");
        assertNull(service.trigger(manual.getId(), IterationTicketStateRules.PENDING_DEV, false), "不是触发点");
        assertEquals(0, count("ops_ticket_recheck"));
        verify(conversations, never()).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());

        recheckEnabled = false;
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.RELEASED);
        assertNull(newService().trigger(ticket.getId(), IterationTicketStateRules.RELEASED, false), "开关关闭时不起复查");
    }

    @Test
    void withoutAnAvailableInspectionEmployeeTheRecheckIsRecordedAsFailedAndCanBeRetried() {
        configMapper.delete(configMapper.find(LINE, ENV).getId());
        when(agentMapper.findAgent("agent-1")).thenReturn(null);
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.RELEASED);

        TicketRecheckEntity failed = service.trigger(ticket.getId(), IterationTicketStateRules.RELEASED, false);

        assertEquals(TicketRecheckService.FAILED, failed.getStatus());
        assertNull(failed.getRunId());
        assertEquals(NO_AGENT, failed.getFailureReason());
        assertNotNull(failed.getFinishedAt());
        assertEquals(List.of("RECHECK:进入「已上线」的复查没有发起：" + NO_AGENT), ticketLogs(ticket.getId()));
        assertEquals(failed.getId(), service.trigger(ticket.getId(), IterationTicketStateRules.RELEASED, false).getId(),
                "不要求重试时拿到的是这条失败记录");

        // 配好巡检员工后人再试：同一条记录绑上轮次
        enableLine(LINE, ENV, "agent-1", false);
        when(agentMapper.findAgent("agent-1")).thenReturn(staff("agent-1", "巡检员工甲", BOTH_ENVS));
        clock.advance(60);
        TicketRecheckEntity retried = service.triggerManually(ticket.getId(), new TriggerRequest("released"));

        assertEquals(failed.getId(), retried.getId());
        assertEquals("run-1", retried.getRunId());
        assertEquals(TicketRecheckService.QUEUED, retried.getStatus());
        assertNull(retried.getFailureReason());
        assertNull(retried.getFinishedAt());
        assertEquals(T0.plusMinutes(1), retried.getStartedAt(), "起算时间从这一次重新算");
        assertEquals(1, count("ops_ticket_recheck"));
    }

    @Test
    void theInspectionEmployeeFallsBackToTheSubordinateOfTheLineThenTheReportingAgent() {
        configMapper.delete(configMapper.find(LINE, ENV).getId());
        when(relationMapper.listByLine(LINE)).thenReturn(List.of(relation("rel-1", "boss-1", "agent-9", LINE)));
        when(agentMapper.findAgent("agent-9")).thenReturn(staff("agent-9", "值班巡检员", BOTH_ENVS));
        IterationTicketEntity first = patrolTicket(IterationTicketStateRules.RELEASED);
        assertEquals("agent-9", service.trigger(first.getId(), IterationTicketStateRules.RELEASED, false).getAgentId(), "组织关系里负责该线的下属");

        when(relationMapper.listByLine(LINE)).thenReturn(List.of());
        IterationTicketEntity second = patrolTicket(IterationTicketStateRules.RELEASED);
        assertEquals("agent-1", service.trigger(second.getId(), IterationTicketStateRules.RELEASED, false).getAgentId(), "当初发现问题的员工");
    }

    @Test
    void pendingReleaseRequiresAnExplicitTestEnvironment() {
        BusinessLineMapper lines = org.mockito.Mockito.mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode(LINE);
        line.setSupportedEnvironments("PROD,TEST, UAT");
        when(lines.findByCode(LINE)).thenReturn(line);
        TicketRecheckService withLines = new TicketRecheckService(ticketMapper, ticketLogMapper, recheckMapper, agentMapper, reportService,
                relationMapper, lines, configs, checks, new ClosedLoopSwitches(false, false, false, true, "platform-owner", 24),
                notifications, json, manager, clock);
        withLines.wire(conversations, coordinator);
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.PENDING_RELEASE);
        setTicket(ticket.getId(), "test_env_code", null);
        when(agentMapper.findAgent("agent-1")).thenReturn(staff("agent-1", "巡检员工甲", BOTH_ENVS));

        withLines.trigger(ticket.getId(), IterationTicketStateRules.PENDING_RELEASE, false);

        var attempt = recheckMapper.listByTicket(ticket.getId()).getFirst();
        assertEquals(TicketRecheckService.FAILED, attempt.getStatus());
        assertTrue(attempt.getFailureReason().contains("补充测试环境"));
        verify(conversations, never()).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void manualTriggerValidatesTheTicketAndTheSwitch() {
        assertThrows(IllegalArgumentException.class, () -> service.triggerManually(99999L, null), "工单不存在");
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.RELEASED);
        assertThrows(IllegalArgumentException.class, () -> service.triggerManually(ticket.getId(), new TriggerRequest("CLOSED")),
                "触发点只能是待上线或已上线");
        assertEquals("run-1", service.triggerManually(ticket.getId(), new TriggerRequest(null)).getRunId(), "不传触发点取工单当前的状态");

        recheckEnabled = false;
        TicketRecheckService off = newService();
        IterationTicketEntity another = patrolTicket(IterationTicketStateRules.RELEASED);
        assertThrows(IllegalArgumentException.class, () -> off.triggerManually(another.getId(), null), "开关关闭时不能发起");
        assertNull(off.backflow(another.getId(), null), "开关关闭时也不自动回流");
    }

    // ---- 回写 ----

    @Test
    void productionRecheckPassStopsOnlyTheBoundElkRound() {
        merge.ingest();
        var rowId = distinctSignal(0, "订单 1 扣款失败");
        merge.ingest();
        long id = rowMapper.findById(rowId).getIncidentId();
        var event = incidentMapper.findById(id);
        var ticket = patrolTicket(IterationTicketStateRules.RELEASED, event.getFingerprint());
        setTicket(ticket.getId(), "released_at", nowUtc());
        incidentMapper.updateTicket(id, ticket.getId(), nowUtc());
        service.trigger(ticket.getId(), IterationTicketStateRules.RELEASED, false);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        when(reportService.findings("run-1")).thenReturn(findings(event.getFingerprint(), "RESOLVED", "VERIFIED"));
        service.afterTurn("run-1");
        assertEquals("STOPPED", incidentMapper.findById(id).getStatus());
        assertTrue(incidentMapper.findById(id).getStopReason().contains("上线后原环境复查通过"));
    }

    @Test
    void releaseRequiresDirectEvidenceFromTheTargetEnvironmentAfterTheRecheckStarted() {
        for (String problem : List.of("missing", "other-env", "stale")) {
            var item = startedRecheck(IterationTicketStateRules.RELEASED, IterationTicketStateRules.RELEASED);
            var report = findings(SIGNATURE, "RESOLVED", "VERIFIED");
            var proof = (ObjectNode) report.path("evidence").get(0);
            switch (problem) {
                case "missing" -> report.remove("evidence");
                case "other-env" -> proof.put("environment", "TEST");
                case "stale" -> proof.put("observedAt", clock.instant().minusSeconds(10).toString());
            }
            when(agentMapper.findRun(item.getRunId())).thenReturn(run(item.getRunId(), "COMPLETED"));
            when(reportService.findings(item.getRunId())).thenReturn(report);

            service.afterTurn(item.getRunId());

            assertEquals(TicketRecheckService.UNRESOLVED, recheckMapper.findById(item.getId()).getStatus(), problem);
            assertNull(service.view(item.getTicketId()).recoveredAt());
            assertFalse(service.view(item.getTicketId()).backflowProposed());
        }
    }

    @Test
    void aResolvedVerifiedFindingPassesTheRecheckAndTellsTheCreator() {
        TicketRecheckEntity recheck = startedRecheck(IterationTicketStateRules.PENDING_RELEASE);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED", "TEST"));
        var report = findings(SIGNATURE, "RESOLVED", "VERIFIED");
        ((ObjectNode) report.path("evidence").get(0)).put("environment", "TEST");
        when(reportService.findings("run-1")).thenReturn(report);

        service.afterTurn("run-1");

        TicketRecheckEntity stored = recheckMapper.findById(recheck.getId());
        assertEquals(TicketRecheckService.RESOLVED, stored.getStatus(), "判为已解决：记录复查通过");
        assertEquals(T0, stored.getFinishedAt(), "通过时间就是这一轮的结束时间");
        assertEquals("原报错已清零：复查 24 小时日志，没有再出现", stored.getSummary());
        assertEquals(T0, stored.getNotifiedAt());
        assertEquals(List.of("RECHECK:进入「待上线」，已起第 1 轮复查（巡检员工甲，TEST）", "RECHECK:第 1 轮复查（待上线）通过：原报错已清零"),
                ticketLogs(recheck.getTicketId()));
        verify(notifications).createSystemNotification(eq("creator"), eq("ITERATION_TICKET"), eq("[迭代工单] TK-11 复查通过（第 1 轮）"),
                eq("支付网关回调超时：「待上线」的复查判定原问题已解决：原报错已清零。工单可以安排上线。"), eq(LINE), eq(ENV),
                eq("TICKET_RECHECK:" + recheck.getId() + ":creator"));
        var view = service.view(recheck.getTicketId());
        assertEquals(1, view.count());
        assertEquals(T0, view.passedAt());
        assertNull(view.recoveredAt(), "待上线复查通过不代表生产问题已恢复");

        // 重复触发与对账并发都是幂等的
        service.afterTurn("run-1");
        service.reconcile();
        verify(notifications, times(1)).createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aPassingRecheckAfterReleaseSettlesTheTicketAndDraftsTheProposal() throws Exception {
        when(relationMapper.listSuperiors("agent-1")).thenReturn(List.of(relation("rel-1", "boss-1", "agent-1", "")));
        TicketRecheckEntity recheck = startedRecheck(IterationTicketStateRules.RELEASED, IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        when(reportService.findings("run-1")).thenReturn(findings(SIGNATURE, "RESOLVED", "VERIFIED"));

        service.afterTurn("run-1");

        // 已上线是终态、不能再关闭：上线后的复查通过即结案，这时把签名沉淀成应检项的提议
        assertEquals(TicketRecheckService.RESOLVED, recheckMapper.findById(recheck.getId()).getStatus());
        var proposal = requiredCheckMapper.find(LINE, ENV, expectedCode(SIGNATURE));
        assertNotNull(proposal);
        assertFalse(proposal.getEnabled());
        assertEquals("巡检负责人", proposal.getProposedBy());
        assertEquals(List.of("RECHECK:进入「已上线」，已起第 1 轮复查（巡检员工甲，PROD）", "RECHECK:第 1 轮复查（已上线）通过：原报错已清零",
                "RECHECK:结案后已起草应检项提议 " + expectedCode(SIGNATURE) + "（停用，人在应检清单里确认后才生效）"), ticketLogs(recheck.getTicketId()));
        verify(notifications).createSystemNotification(eq("creator"), eq("ITERATION_TICKET"), eq("[迭代工单] TK-11 复查通过（第 1 轮）"),
                eq("支付网关回调超时：「已上线」的复查判定原问题已解决：原报错已清零。已起草应检项提议，待确认。"), eq(LINE), eq(ENV), anyString());
        assertTrue(service.view(recheck.getTicketId()).backflowProposed());
    }

    @Test
    void aLongAnalysisIsCutToFitTheColumnSoTheRecheckStillSettles() throws Exception {
        // 联调里巡检员工的分析写了近千字：标题加分析超过 1000 字，截断时又多带了一个省略号，写不进 varchar(1000)，整轮回写失败
        TicketRecheckEntity recheck = startedRecheck(IterationTicketStateRules.RELEASED, IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        ObjectNode report = findings(SIGNATURE, "RESOLVED", "VERIFIED");
        ((ObjectNode) report.path("findings").get(0)).put("analysis", "核".repeat(1500));
        when(reportService.findings("run-1")).thenReturn(report);

        service.afterTurn("run-1");

        TicketRecheckEntity stored = recheckMapper.findById(recheck.getId());
        assertEquals(TicketRecheckService.RESOLVED, stored.getStatus());
        assertTrue(stored.getSummary().length() <= 1000, "摘要不超过列宽");
        assertNotNull(requiredCheckMapper.find(LINE, ENV, expectedCode(SIGNATURE)), "回写成功后照常起草提议");
    }

    @Test
    void anUnresolvedRecheckAfterReleaseDoesNotDraftAProposal() {
        TicketRecheckEntity recheck = startedRecheck(IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        when(reportService.findings("run-1")).thenReturn(findings(SIGNATURE, "OPEN", "VERIFIED"));

        service.afterTurn("run-1");

        assertEquals(TicketRecheckService.UNRESOLVED, recheckMapper.findById(recheck.getId()).getStatus());
        assertEquals(0, count("ops_patrol_required_check"), "复查没通过的不沉淀");
        assertFalse(service.view(recheck.getTicketId()).backflowProposed());
    }

    @Test
    void anUnresolvedFindingIsRecordedAndTheResponsiblePeopleAreNotified() {
        TicketRecheckEntity recheck = startedRecheck(IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        ObjectNode report = findings(SIGNATURE, "OPEN", "VERIFIED");
        ((ObjectNode) report.path("findings").get(0)).put("title", "线上仍有超时").put("analysis", "上线后 10 分钟又出现 40 次");
        when(reportService.findings("run-1")).thenReturn(report);

        service.afterTurn("run-1");

        TicketRecheckEntity stored = recheckMapper.findById(recheck.getId());
        assertEquals(TicketRecheckService.UNRESOLVED, stored.getStatus(), "判为未解决：记录");
        assertEquals("线上仍有超时：上线后 10 分钟又出现 40 次", stored.getSummary());
        assertEquals(T0, stored.getNotifiedAt());
        assertTrue(ticketLogs(recheck.getTicketId()).getLast().contains("第 1 轮复查（已上线）未解决：线上仍有超时：上线后 10 分钟又出现 40 次，已通知责任人"));
        // 责任人：研发负责人、上线负责人、建单人
        for (String user : List.of("dev-1", "ops-1", "creator")) {
            verify(notifications).createSystemNotification(eq(user), eq("ITERATION_TICKET"), eq("[迭代工单] TK-11 复查未解决（第 1 轮）"),
                    contains("「已上线」的复查判定原问题仍未解决：线上仍有超时"), eq(LINE), eq(ENV), eq("TICKET_RECHECK:" + recheck.getId() + ":" + user));
        }
        verify(notifications, times(3)).createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        var view = service.view(recheck.getTicketId());
        assertNull(view.passedAt(), "没有通过");
        assertNull(view.recoveredAt());
    }

    @Test
    void anUnverifiedResolvedFindingIsNotTreatedAsPassed() {
        TicketRecheckEntity recheck = startedRecheck(IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        when(reportService.findings("run-1")).thenReturn(findings(SIGNATURE, "RESOLVED", "UNVERIFIED"));

        service.afterTurn("run-1");

        // 与恢复通知同一个口径：没核实的“已解决”不算通过
        assertEquals(TicketRecheckService.UNRESOLVED, recheckMapper.findById(recheck.getId()).getStatus());
    }

    @Test
    void aTurnThatDidNotCoverTheSignatureFailsTheRecheck() {
        TicketRecheckEntity first = startedRecheck(IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        when(reportService.findings("run-1")).thenReturn(findings("另一个签名", "RESOLVED", "VERIFIED"));
        service.afterTurn("run-1");
        TicketRecheckEntity stored = recheckMapper.findById(first.getId());
        assertEquals(TicketRecheckService.FAILED, stored.getStatus());
        assertEquals("复查报告没有覆盖工单的签名", stored.getFailureReason());
        verify(notifications).createSystemNotification(eq("creator"), eq("ITERATION_TICKET"), eq("[迭代工单] TK-11 复查没有完成（第 1 轮）"),
                contains("复查报告没有覆盖工单的签名"), eq(LINE), eq(ENV), anyString());

        TicketRecheckEntity second = startedRecheck(IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-2")).thenReturn(run("run-2", "COMPLETED"));
        when(reportService.findings("run-2")).thenReturn(null);
        service.afterTurn("run-2");
        assertEquals("轮次结束了，但没有提交正式报告", recheckMapper.findById(second.getId()).getFailureReason());

        TicketRecheckEntity third = startedRecheck(IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-3")).thenReturn(failedRun("run-3", "员工通道不可用"));
        service.reconcile();
        TicketRecheckEntity failed = recheckMapper.findById(third.getId());
        assertEquals(TicketRecheckService.FAILED, failed.getStatus());
        assertEquals("员工通道不可用", failed.getFailureReason());
        assertTrue(ticketLogs(third.getTicketId()).getFirst().contains("已起第 1 轮复查"));
    }

    @Test
    void reconcileClosesRechecksWhoseTurnNeverStartedAndRunsQueuedOnes() {
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.RELEASED);
        org.mockito.Mockito.doThrow(new IllegalStateException("员工没有可用的模型通道"))
                .when(conversations).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        TicketRecheckEntity failed = service.trigger(ticket.getId(), IterationTicketStateRules.RELEASED, false);
        assertEquals(TicketRecheckService.FAILED, failed.getStatus(), "起轮次失败直接记失败，原因写进去");
        assertEquals("复查轮次未能创建：员工没有可用的模型通道", failed.getFailureReason());
        assertTrue(ticketLogs(ticket.getId()).getLast().contains("复查轮次未能创建"));
        stubTurns("run-1");

        // 建了记录、轮次在执行：转为进行中；轮次结束后补做回写
        TicketRecheckEntity running = startedRecheck(IterationTicketStateRules.RELEASED);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "RUNNING"));
        service.reconcile();
        assertEquals(TicketRecheckService.RUNNING, recheckMapper.findById(running.getId()).getStatus());
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));
        when(reportService.findings("run-1")).thenReturn(findings(SIGNATURE, "RESOLVED", "VERIFIED"));
        assertEquals(1, service.reconcile());
        assertEquals(TicketRecheckService.RESOLVED, recheckMapper.findById(running.getId()).getStatus());

        // 两步之间进程退出：记录建了、轮次始终没绑上，过一阵按失败收口
        TicketRecheckEntity ghost = new TicketRecheckEntity();
        ghost.setTicketId(ticket.getId());
        ghost.setTriggerStatus(IterationTicketStateRules.PENDING_RELEASE);
        ghost.setStatus(TicketRecheckService.QUEUED);
        ghost.setStartedAt(T0);
        ghost.setCreatedAt(T0);
        recheckMapper.insert(ghost);
        clock.advance(11 * 60);
        service.reconcile();
        assertEquals(TicketRecheckService.FAILED, recheckMapper.findById(ghost.getId()).getStatus());
        assertEquals("复查轮次没有启动（任务创建后进程退出）", recheckMapper.findById(ghost.getId()).getFailureReason());
    }

    // ---- 基线回流 ----

    @Test
    void closingAPatrolTicketDraftsADisabledProposalInTheLeadersName() throws Exception {
        when(relationMapper.listSuperiors("agent-1")).thenReturn(List.of(relation("rel-1", "boss-1", "agent-1", "")));
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.CLOSED);
        String code = expectedCode(SIGNATURE);

        var proposal = service.backflow(ticket.getId(), null);

        assertNotNull(proposal);
        assertEquals(code, proposal.getCheckCode());
        assertEquals(LINE + "/" + ENV, proposal.getBusinessLineCode() + "/" + proposal.getEnvironmentCode());
        assertEquals("工单回流", proposal.getCategory());
        assertEquals("确认已修复的问题不再出现：支付网关回调超时", proposal.getTitle());
        assertEquals(SIGNATURE, json.readTree(proposal.getParamsJson()).path("signature").asText());
        assertEquals(ticket.getId().longValue(), json.readTree(proposal.getParamsJson()).path("ticketId").asLong());
        assertEquals(ticket.getTicketNo(), json.readTree(proposal.getParamsJson()).path("ticketNo").asText());
        assertEquals("P1", proposal.getDefaultSeverity());
        assertEquals(ticket.getId(), proposal.getSourceTicketId());
        assertEquals("巡检负责人", proposal.getProposedBy(), "记在这条业务线的巡检负责人名下");
        assertFalse(proposal.getEnabled(), "提议不自动生效");
        assertEquals("INCIDENT", proposal.getOrigin());
        assertEquals(List.of(), requiredCheckMapper.listEnabled(LINE, ENV), "确认前不计入应检清单");
        assertTrue(ticketLogs(ticket.getId()).getFirst().contains("结案后已起草应检项提议 " + code + "（停用，人在应检清单里确认后才生效）"));

        // 再关一张同签名的工单：用已有的那条，不重复起草
        IterationTicketEntity twin = patrolTicket(IterationTicketStateRules.CLOSED);
        assertEquals(proposal.getId(), service.backflow(twin.getId(), null).getId());
        assertEquals(1, count("ops_patrol_required_check"));
        assertTrue(ticketLogs(twin.getId()).getFirst().contains("结案后没有重复起草"));
        assertTrue(service.view(ticket.getId()).backflowProposed());

        // 人确认后才生效
        checks.confirm(proposal.getId(), "admin");
        assertEquals(code, requiredCheckMapper.listEnabled(LINE, ENV).getFirst().getCheckCode());
        assertEquals(proposal.getId(), requiredCheckMapper.listEnabled(LINE, ENV).getFirst().getId());
    }

    @Test
    void backflowNeedsASettledPatrolTicketAndRecordsWhoProposed() {
        when(relationMapper.listSuperiors("agent-1")).thenReturn(List.of());
        IterationTicketEntity open = patrolTicket(IterationTicketStateRules.PENDING_RELEASE);
        assertThrows(IllegalArgumentException.class, () -> service.backflow(open.getId(), "alice"), "还没结案的工单不能沉淀为应检项");
        IterationTicketEntity manual = patrolTicket(IterationTicketStateRules.CLOSED, "  ");
        assertThrows(IllegalArgumentException.class, () -> service.backflow(manual.getId(), "alice"), "没有签名不能沉淀");
        assertEquals(0, count("ops_patrol_required_check"));
        IterationTicketEntity released = patrolTicket(IterationTicketStateRules.RELEASED, "released-signature");
        assertNotNull(service.backflow(released.getId(), "alice"), "已上线的工单是终态，人可以手动沉淀");

        IterationTicketEntity closed = patrolTicket(IterationTicketStateRules.CLOSED, "second-signature");
        var proposal = service.backflow(closed.getId(), "alice");
        assertEquals("alice", proposal.getProposedBy(), "人手动发起时记操作人");
        assertTrue(ticketLogs(closed.getId()).getFirst().endsWith("，alice 发起"));

        // 没有巡检负责人的业务线：提议记在平台名下
        IterationTicketEntity orphan = patrolTicket(IterationTicketStateRules.CLOSED, "third-signature");
        var drafted = service.backflow(orphan.getId(), null);
        assertEquals("平台", drafted.getProposedBy());
        assertFalse(drafted.getEnabled());
        assertTrue(ticketLogs(orphan.getId()).getFirst().endsWith("确认后才生效）"), "自动回流不带发起人");

        recheckEnabled = false;
        TicketRecheckService off = newService();
        assertNull(off.backflow(orphan.getId(), null), "开关关闭时不自动回流");
        assertNotNull(off.backflow(orphan.getId(), "bob"), "人手动发起不受开关限制");
    }

    @Test
    void recheckPromptNamesTheBusinessLineAsGivenByTheCaller() {
        IterationTicketEntity ticket = patrolTicket(IterationTicketStateRules.PENDING_RELEASE);

        String prompt = TicketRecheckPrompt.build(ticket, IterationTicketStateRules.PENDING_RELEASE, "TEST", "测试业务线（" + LINE + "）");

        assertTrue(prompt.contains("业务线：测试业务线（" + LINE + "） / 环境：TEST"));
    }
}
