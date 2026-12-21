package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.ops.signal.SignalConfigEntity;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.service.agent.AgentConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 事件分发（REQ-8537152e，T-07）：攒批窗口、会话位、不重复派与重派间隔、值班会话的续接与换班。
 * 该线已启用、巡检员工为 agent-1，会话服务为 mock。当前时间 2026-12-19T02:00Z。
 */
class SignalDispatchServiceTest extends PatrolSignalTestBase {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);
    /** 2026-12-19T02:00Z 所在的班次（按 24 小时一班）。 */
    private static final long SHIFT = T0.toEpochSecond(java.time.ZoneOffset.UTC) / (24 * 3600);
    private static final String REF_PREFIX = "SIGNAL:" + LINE + ":" + ENV + ":";

    @BeforeEach
    void lineIsReady() {
        enableLine(LINE, ENV, "agent-1", false);
        wireTurnStarter();
        merge.ingest(); // 第一次运行只建立水位
    }

    /** 最近一次起轮次的参数：来源引用、标题、任务文本。 */
    private String[] lastTurn() {
        ArgumentCaptor<String> ref = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(conversations, atLeastOnce()).startPatrolTurn(eq("agent-1"), eq(AgentConversationEntity.SIGNAL), ref.capture(),
                title.capture(), content.capture(), eq("owner-a"), eq(new AgentScope(LINE, ENV)));
        return new String[]{ref.getValue(), title.getValue(), content.getValue()};
    }

    @Test
    void waitsForTheBatchWindowThenSendsEverythingThatIsWaiting() {
        List<SignalIncidentEntity> pending = pendingIncidents(3);
        clock.advance(30);
        assertEquals(0, dispatch.dispatch().batches(), "攒批窗口（60 秒）没到，不发");
        verify(conversations, never()).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());

        clock.advance(31);
        SignalDispatchService.Dispatched result = dispatch.dispatch();

        assertEquals(1, result.batches());
        assertEquals(3, result.incidents());
        SignalBatchEntity batch = unfinishedBatch();
        assertEquals(SignalSupport.BATCH_QUEUED, batch.getStatus());
        assertEquals(3, batch.getIncidentCount());
        assertFalse(batch.getHasHardSignal());
        assertEquals("conv-1", batch.getConversationId());
        assertEquals("run-1", batch.getRunId(), "起轮次后批次绑到轮次上");
        assertEquals(3, batchMapper.listItems(batch.getId()).size());
        for (SignalIncidentEntity incident : pending) {
            SignalIncidentEntity stored = incidentMapper.findById(incident.getId());
            assertEquals(batch.getId(), stored.getCurrentBatchId());
            assertFalse(stored.getPendingDispatch(), "进入批次后清掉待派标记");
            assertEquals(1, stored.getDispatchCount());
        }
        PatrolTaskEntity task = taskMapper.findByBatchId(batch.getId());
        assertNotNull(task, "每个批次有一条巡检任务记录");
        assertEquals("SIGNAL", task.getTriggerType());
        assertEquals(LINE, task.getBusinessLineCode());
        assertEquals("agent-1", task.getAgentId());
        assertEquals(SignalSupport.BATCH_QUEUED, task.getStatus());
        assertEquals("run-1", task.getRunId());
        assertTrue(task.getTaskNo().matches("PT\\d{8}-\\d{4}"));

        String[] turn = lastTurn();
        assertEquals(REF_PREFIX + SHIFT + ":1", turn[0], "来源引用是 SIGNAL:业务线:环境:班次:代次");
        assertEquals("信号核实 " + LINE + " " + ENV + " #" + batch.getId(), turn[1]);
        assertTrue(turn[2].contains("共 3 个事件"));
        for (SignalIncidentEntity incident : pending) assertTrue(turn[2].contains(incident.getFingerprint()), "任务文本列出每个事件的指纹");
        verify(coordinator).drain();
        verify(audit).operation(eq("system"), anyString(), eq("SIGNAL_BATCH_CREATE"), eq("SIGNAL_BATCH"),
                eq(String.valueOf(batch.getId())), any(), any(), any(), any(), any());
    }

    @Test
    void aFullBatchIsSentWithoutWaitingForTheWindow() {
        pendingIncidents(10);

        SignalDispatchService.Dispatched result = dispatch.dispatch();

        assertEquals(1, result.batches(), "凑满批大小上限（10）立即发出");
        assertEquals(10, result.incidents());
        assertEquals(10, unfinishedBatch().getIncidentCount());
    }

    @Test
    void thirtyFingerprintsFormThreeBatchesAndOnlyOneIsOpenPerLine() {
        pendingIncidents(30);
        int batches = 0;
        for (int round = 0; round < 4; round++) {
            if (round > 0) clock.advance(61);
            SignalDispatchService.Dispatched result = dispatch.dispatch();
            assertEquals(round < 3 ? 1 : 0, result.batches(), "第 " + (round + 1) + " 轮");
            batches += result.batches();
            assertEquals(result.batches(), batchMapper.countUnfinished(LINE, ENV), "每条业务线同时只有 1 个未结束批次");
            if (result.batches() == 1) {
                SignalBatchEntity batch = unfinishedBatch();
                assertEquals(10, batch.getIncidentCount());
                reportCovering(incidentMapper.listByBatch(batch.getId()), "RESOLVED");
                batchService.settle(batch.getId(), true, null);
            }
        }
        assertEquals(3, batches, "30 个事件正好 3 批，不超过 4 批");
        assertEquals(0, incidentMapper.listPending(nowUtc().plusYears(1), 100).size());
    }

    @Test
    void anIncidentInsideAnUnfinishedBatchIsNotSentAgain() {
        List<SignalIncidentEntity> pending = pendingIncidents(3);
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches());
        Long batchId = incidentMapper.findById(pending.getFirst().getId()).getCurrentBatchId();

        // 批次还没结束，同一指纹又来了新信号
        distinctSignal(0, "订单 500 扣款失败");
        merge.ingest();
        clock.advance(120);

        assertEquals(0, dispatch.dispatch().batches(), "已在未结束批次里的事件不再进入新批次");
        SignalIncidentEntity stored = incidentMapper.findById(pending.getFirst().getId());
        assertEquals(batchId, stored.getCurrentBatchId());
        assertEquals(1, stored.getDispatchCount());
        assertEquals(2L, stored.getSignalCount(), "新信号照常累加到同一个事件");
    }

    @Test
    void anUnresolvedIncidentWaitsOutTheRedispatchIntervalAndCarriesItsConclusion() {
        List<SignalIncidentEntity> pending = pendingIncidents(1);
        long incidentId = pending.getFirst().getId();
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches());
        SignalBatchEntity batch = unfinishedBatch();
        reportCovering(incidentMapper.listByBatch(batch.getId()), "OPEN");
        batchService.settle(batch.getId(), true, null);

        SignalIncidentEntity stored = incidentMapper.findById(incidentId);
        assertTrue(stored.getPendingDispatch());
        assertEquals(SignalSupport.RESULT_UNRESOLVED, stored.getVerificationResult());
        assertEquals(nowUtc().plusMinutes(60), stored.getNextDispatchAt());

        clock.advance(59 * 60);
        assertEquals(0, dispatch.dispatch().batches(), "重派间隔（60 分钟）内不再次派出");
        clock.advance(2 * 60);
        assertEquals(1, dispatch.dispatch().batches());
        assertEquals(2, incidentMapper.findById(incidentId).getDispatchCount());
        assertTrue(lastTurn()[2].contains("上次核实结论：UNRESOLVED"), "新一批的任务文本带着上次的结论");
    }

    @Test
    void anIncidentWaitingForARedispatchKeepsWaitingWhileItsSignalsKeepComing() {
        List<SignalIncidentEntity> pending = pendingIncidents(1);
        long incidentId = pending.getFirst().getId();
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches());
        reportCovering(incidentMapper.listByBatch(unfinishedBatch().getId()), "OPEN");
        batchService.settle(unfinishedBatch().getId(), true, null);

        // 重派间隔还没到，同一指纹又来了新信号：核实过的事件不再按「新指纹」判派人，但不能因此撤掉批次收口留下的重派
        distinctSignal(0, "订单 100 扣款失败，还在发生");
        merge.ingest();

        SignalIncidentEntity stored = incidentMapper.findById(incidentId);
        assertEquals(2, stored.getSignalCount(), "新信号照常累加到同一个事件");
        assertTrue(stored.getPendingDispatch(), "还在发生的未解决事件，重派等待不能被新信号撤掉");
        assertEquals(0, dispatch.dispatch().batches(), "重派间隔内仍然不派");

        clock.advance(61 * 60);
        assertEquals(1, dispatch.dispatch().batches(), "间隔到了照常重派");
        assertEquals(2, incidentMapper.findById(incidentId).getDispatchCount());
    }

    @Test
    void consecutiveBatchesShareOneDutyConversationAndTheNextShiftOpensANewOne() {
        List<SignalIncidentEntity> pending = pendingIncidents(1);
        long incidentId = pending.getFirst().getId();
        clock.advance(61);
        dispatch.dispatch();
        String first = lastTurn()[0];
        reportCovering(incidentMapper.listByBatch(unfinishedBatch().getId()), "OPEN");
        batchService.settle(unfinishedBatch().getId(), true, null);

        clock.advance(61 * 60);
        dispatch.dispatch();
        String second = lastTurn()[0];
        assertEquals(first, second, "同一班次里两批续接同一个值班会话");
        assertTrue(lastTurn()[2].contains("上次核实结论：UNRESOLVED"), "第二批的任务文本带着仍未解决事件的历史结论");
        reportCovering(incidentMapper.listByBatch(unfinishedBatch().getId()), "OPEN");
        batchService.settle(unfinishedBatch().getId(), true, null);

        clock.advance(24 * 3600 + 120);
        assertEquals(1, dispatch.dispatch().batches(), "事件仍未解决：重派间隔过了再派");
        String third = lastTurn()[0];
        assertNotEquals(first, third, "换班后新批次进入新会话");
        assertTrue(third.startsWith(REF_PREFIX + (SHIFT + 1) + ":"));
        String content = lastTurn()[2];
        assertTrue(content.contains("上次核实结论：UNRESOLVED"), "新会话仍能看到历史结论");
        assertEquals(3, incidentMapper.findById(incidentId).getDispatchCount());
    }

    @Test
    void theDutyConversationIsReusedInsideAShiftUntilItsBatchCap() {
        SignalModels.SignalParams params = configs.effective(configMapper.find(LINE, ENV));
        String current = REF_PREFIX + SHIFT + ":1";
        when(agentMapper.findLatestConversationBySourcePrefix("agent-1", AgentConversationEntity.SIGNAL, REF_PREFIX))
                .thenReturn(conversation("conv-9", current, T0));
        assertEquals(new SignalDispatchService.Duty(current, "conv-9"), dispatch.duty("agent-1", LINE, ENV, params, T0),
                "同一班次且批次数没到上限：续接上一次的会话");

        when(agentMapper.countActiveRunsByConversation("conv-9")).thenReturn(1);
        assertEquals(new SignalDispatchService.Duty(REF_PREFIX + SHIFT + ":2", null), dispatch.duty("agent-1", LINE, ENV, params, T0),
                "上一次的会话还在回复中：不续接，换新的代次");
        when(agentMapper.countActiveRunsByConversation("conv-9")).thenReturn(0);

        when(agentMapper.findLatestConversationBySourcePrefix("agent-1", AgentConversationEntity.SIGNAL, REF_PREFIX))
                .thenReturn(conversation("conv-8", REF_PREFIX + (SHIFT - 1) + ":3", T0.minusDays(1)));
        assertEquals(new SignalDispatchService.Duty(current, null), dispatch.duty("agent-1", LINE, ENV, params, T0),
                "上一次会话属于上一班次：本班次从第 1 代开始");

        String rotated = REF_PREFIX + SHIFT + ":3";
        when(agentMapper.findLatestConversationBySourcePrefix("agent-1", AgentConversationEntity.SIGNAL, REF_PREFIX))
                .thenReturn(conversation("conv-10", rotated, T0));
        assertEquals(new SignalDispatchService.Duty(rotated, "conv-10"), dispatch.duty("agent-1", LINE, ENV, params, T0),
                "本班次换过会话后，新会话没到上限就续接它");

        // 这个会话里的批次数到了上限：换新的代次
        jdbc.update("UPDATE ops_patrol_signal_config SET shift_max_batches = 1 WHERE business_line_code = ? AND environment_code = ?", LINE, ENV);
        batchMapper.insert(finishedBatch("conv-10", rotated));
        assertEquals(new SignalDispatchService.Duty(REF_PREFIX + SHIFT + ":4", null),
                dispatch.duty("agent-1", LINE, ENV, configs.effective(configMapper.find(LINE, ENV)), T0),
                "这个会话里的批次数到了上限：换新的代次");
    }

    @Test
    void withoutAFreeSlotIncidentsWaitAndThePromptIsRebuiltWhenTheirTurnComes() {
        pendingIncidents(3);
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches());
        Long firstBatch = unfinishedBatch().getId();

        // 会话位被占着：新事件等待
        distinctSignal(9, "订单 900 扣款失败");
        merge.ingest();
        clock.advance(120);
        assertEquals(0, dispatch.dispatch().batches(), "没有空闲会话位时不建批次");
        verify(conversations, times(1)).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        // 等待期间同一指纹又来了 4 次
        for (int index = 0; index < 4; index++) distinctSignal(9, "订单 90" + index + " 扣款失败");
        merge.ingest();

        reportCovering(incidentMapper.listByBatch(firstBatch), "RESOLVED");
        batchService.settle(firstBatch, true, null);
        assertEquals(1, dispatch.dispatch().batches(), "会话位空出来后轮到它");
        String content = lastTurn()[2];
        assertTrue(content.contains("共 1 个事件"));
        assertTrue(content.contains("次数 5"), "轮到时按最新的事件内容生成任务文本");
    }

    @Test
    void theAgentComesFromTheOrgRelationWhenTheConfigNamesNone() {
        configMapper.delete(configMapper.find(LINE, ENV).getId());
        enableLine(LINE, ENV, null, false);
        AgentDefinitionEntity other = new AgentDefinitionEntity("agent-2", "巡检员工乙",
                "{\"name\":\"巡检员工乙\",\"description\":\"巡检\",\"providerConfigId\":1,"
                        + "\"scopes\":[{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"" + ENV + "\"}],"
                        + "\"maxSteps\":60,\"maxRunSeconds\":1800,\"maxConcurrentRuns\":1}", true, "owner-b",
                1, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0));
        when(agentMapper.findAgent("agent-2")).thenReturn(other);
        when(relationMapper.listByLine(LINE)).thenReturn(List.of(
                new AgentOrgRelationEntity("rel-1", "boss", "agent-2", LINE, "巡检", "boss",
                        LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0))));

        pendingIncidents(1);
        clock.advance(61);

        assertEquals(1, dispatch.dispatch().batches());
        SignalBatchEntity batch = unfinishedBatch();
        assertEquals("agent-2", batch.getAgentId());
        verify(conversations).startPatrolTurn(eq("agent-2"), anyString(), anyString(), anyString(), anyString(), eq("owner-b"), any());
    }

    /** 员工中途中不可用（停用、失去授权、被删除）：已经等着的事件退回普通的活跃事件，原因只记一次审计，不起轮次。 */
    @Test
    void aLineWithoutAnyAvailableEmployeeIsNotServedPendingIncidentsGoBackAndTheReasonIsRecordedOnce() throws Exception {
        SignalConfigEntity config = configMapper.find(LINE, ENV);
        config.setAgentId("agent-1");
        configMapper.update(config); // 建事件时员工还可用，事件进入待派
        List<SignalIncidentEntity> pending = pendingIncidents(2);
        assertEquals(2, incidentMapper.listPending(nowUtc(), 10).size());
        when(agentMapper.findAgent("agent-1")).thenReturn(null); // 之后员工被删除
        clock.advance(61);

        assertEquals(0, dispatch.dispatch().batches());
        assertEquals(0, incidentMapper.listPending(nowUtc(), 10).size(), "等着的事件不再等");
        for (SignalIncidentEntity incident : pending) {
            SignalIncidentEntity reloaded = incidentMapper.findById(incident.getId());
            assertEquals(SignalSupport.ACTIVE, reloaded.getStatus(), "事件还是活跃的，没有丢");
            assertFalse(reloaded.getPendingDispatch());
        }
        ArgumentCaptor<String> after = ArgumentCaptor.forClass(String.class);
        verify(audit).operation(eq("system"), anyString(), eq("SIGNAL_LINE_NOT_READY"), eq("SIGNAL_CONFIG"), eq(LINE + ":" + ENV),
                any(), after.capture(), any(), any(), any());
        assertTrue(after.getValue().contains("\"withdrawnIncidents\":2"), after.getValue());
        verify(conversations, never()).startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());

        // 下一轮已经没有等着的事件，不再重复记
        clock.advance(61);
        dispatch.dispatch();
        verify(audit, times(1)).operation(anyString(), anyString(), eq("SIGNAL_LINE_NOT_READY"), anyString(), anyString(), any(), any(),
                any(), any(), any());
    }

    @Test
    void aBacklogOverTheThresholdIsReported() {
        deliverToOncall();
        pendingIncidents(51);

        assertEquals(1, dispatch.dispatch().batches(), "凑满一批立即发出");
        verify(notifications).createSystemNotification(eq("member-a"), anyString(), contains("巡检积压"), contains("51 个事件"),
                eq(LINE), eq(ENV), startsWith("SIGNAL_BACKLOG:" + LINE + ":" + ENV + ":"));
    }

    @Test
    void whenTheTurnCannotStartTheBatchFailsAndTheIncidentIsTriedAgainLater() {
        jdbc.update("UPDATE ops_patrol_signal_config SET direct_notify_enabled = 1 WHERE business_line_code = ? AND environment_code = ?", LINE, ENV);
        deliverToOncall();
        List<SignalIncidentEntity> pending = pendingIncidents(2);
        clock.advance(61);
        when(conversations.startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("员工通道不可用"));

        SignalDispatchService.Dispatched result = dispatch.dispatch();

        assertEquals(1, result.batches());
        SignalBatchEntity batch = batchMapper.list(null, null, null, 1, 0).getFirst();
        assertEquals(SignalSupport.BATCH_FAILED, batch.getStatus());
        assertTrue(batch.getFailureReason().contains("员工通道不可用"));
        for (SignalIncidentEntity incident : pending) {
            SignalIncidentEntity stored = incidentMapper.findById(incident.getId());
            assertNull(stored.getCurrentBatchId());
            assertTrue(stored.getPendingDispatch(), "起轮次失败的事件隔重派间隔再入批");
            assertEquals(nowUtc().plusMinutes(60), stored.getNextDispatchAt());
        }
        assertEquals(SignalSupport.BATCH_FAILED, taskMapper.findByBatchId(batch.getId()).getStatus());
        verify(notifications).createSystemNotification(eq("oncall-a"), anyString(), contains("信号核实需要人工处理"),
                contains("员工通道不可用"), eq(LINE), eq(ENV), eq("BATCH_FALLBACK:" + batch.getId()));
    }

    @Test
    void theTaskSnapshotsTheRequiredChecksAndTheTurnCarriesTheChecklist() {
        requiredCheck(LINE, ENV, "XXL_JOB_FAILED", true, "{\"job\":\"settle\"}", "截图执行器日志");
        requiredCheck(LINE, ENV, "DISK_USAGE", true);
        requiredCheck(LINE, ENV, "RETIRED", false);
        pendingIncidents(1);
        clock.advance(61);

        assertEquals(1, dispatch.dispatch().batches());

        PatrolTaskEntity task = taskMapper.findByBatchId(unfinishedBatch().getId());
        assertTrue(task.getRequiredChecksJson().contains("\"XXL_JOB_FAILED\"") && task.getRequiredChecksJson().contains("\"DISK_USAGE\""));
        assertFalse(task.getRequiredChecksJson().contains("RETIRED"), "停用的项不进快照");
        assertEquals(nowUtc().plusMinutes(30), task.getDueAt(), "信号核实任务固定 30 分钟内交报告");
        assertNull(task.getExceptionReportedAt());
        String[] turn = lastTurn();
        assertTrue(turn[2].contains("应检清单：业务线 " + LINE + " 在 " + ENV + " 必须检查下面这些项"), "核实任务后面附应检清单");
        assertTrue(turn[2].contains("XXL_JOB_FAILED 检查 XXL_JOB_FAILED；参数：{\"job\":\"settle\"}；证据：截图执行器日志"));
        assertTrue(turn[2].contains("2. DISK_USAGE 检查 DISK_USAGE"));
        assertFalse(turn[2].contains("RETIRED"));
        assertTrue(turn[2].trim().endsWith("请开始核实，完成后提交正式报告。"), "清单在结语之前，不挤掉结语");
        assertTrue(turn[2].length() <= SignalTurnPrompt.MAX_CONTENT);
    }

    @Test
    void aLegacyRunLimitNoLongerLiftsTheDueTimeOfTheInspectionTask() {
        // 员工已没有单轮最长执行时间（REQ-09dc7a9d）：存量配置里残留的 maxRunSeconds 不再抬时限
        when(agentMapper.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "巡检员工甲",
                agent.configurationJson().replace("\"maxRunSeconds\":1800", "\"maxRunSeconds\":7200"), true, "owner-a", 1, T0, T0));
        pendingIncidents(1);
        clock.advance(61);

        dispatch.dispatch();

        assertEquals(nowUtc().plusMinutes(30), taskMapper.findByBatchId(unfinishedBatch().getId()).getDueAt());
    }

    @Test
    void withoutTheConversationServiceTheBatchFailsAtOnce() {
        List<SignalIncidentEntity> pending = pendingIncidents(1);
        clock.advance(61);
        SignalDispatchService bare = new SignalDispatchService(incidentMapper, batchMapper, taskMapper, configs, defaults, agentMapper,
                relationMapper, notifier, batchService, patrolTasks, manager, clock);

        bare.dispatch();

        SignalBatchEntity batch = batchMapper.list(null, null, null, 1, 0).getFirst();
        assertEquals(SignalSupport.BATCH_FAILED, batch.getStatus());
        assertEquals("平台未配置会话服务，无法起核实轮次", batch.getFailureReason());
        assertTrue(incidentMapper.findById(pending.getFirst().getId()).getPendingDispatch());
    }

    @Test
    void incidentsOfALineThatIsNotEnabledAreMergedButNeverDispatched() {
        configMapper.delete(configMapper.find(LINE, ENV).getId());
        long id = distinctSignal(0, "订单 100 扣款失败");
        merge.ingest();
        clock.advance(61);

        assertEquals(0, dispatch.dispatch().batches());
        SignalIncidentEntity incident = incidentMapper.findById(rowMapper.findById(id).getIncidentId());
        assertEquals(SignalSupport.REASON_NEW, incident.getReason());
        assertFalse(incident.getPendingDispatch(), "没有启用的线不派人，事件照常归并");
    }

    private SignalBatchEntity finishedBatch(String conversationId, String sourceRef) {
        SignalBatchEntity batch = new SignalBatchEntity();
        batch.setBusinessLineCode(LINE);
        batch.setEnvironmentCode(ENV);
        batch.setAgentId("agent-1");
        batch.setConversationId(conversationId);
        batch.setSourceRef(sourceRef);
        batch.setIncidentCount(1);
        batch.setStatus(SignalSupport.BATCH_REPORTED);
        batch.setHasHardSignal(false);
        batch.setCreatedAt(T0);
        batch.setUpdatedAt(T0);
        return batch;
    }

    @Test
    void theTurnAndTheBacklogNoticeNameTheBusinessLineAsNameAndCode() {
        dispatch.setBusinessLineNames(BusinessLineNames.fixed(Map.of(LINE, "测试业务线")));
        String label = "测试业务线（" + LINE + "）";
        deliverToOncall();
        pendingIncidents(51);

        assertEquals(1, dispatch.dispatch().batches(), "凑满一批立即发出");

        String[] turn = lastTurn();
        assertEquals("信号核实 " + label + " " + ENV + " #" + unfinishedBatch().getId(), turn[1]);
        assertTrue(turn[2].startsWith("【信号核实任务】业务线 " + label + "，环境 " + ENV + "，批次 #" + unfinishedBatch().getId()), turn[2]);
        verify(notifications).createSystemNotification(eq("member-a"), anyString(), contains("巡检积压"),
                contains("业务线 " + label + "在 " + ENV + " 有 51 个事件等待核实"), eq(LINE), eq(ENV),
                startsWith("SIGNAL_BACKLOG:" + LINE + ":" + ENV + ":"));
    }
}
