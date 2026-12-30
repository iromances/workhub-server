package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStep;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.agent.TestCaseResultPort;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.skill.SkillService;
import cn.aslight.workhub.service.system.SysConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-19：自动执行——两个开关、能交给谁、任务消息、启动、员工回写、技能编号。 */
class TestAutoExecuteServiceTest {
    private static final String P = TestRoundCaseEntity.PASS;
    private static final String F = TestRoundCaseEntity.FAIL;
    private static final String N = TestRoundCaseEntity.PENDING;
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 12, 25, 9, 0);

    private final TestRoundMapper rounds = mock(TestRoundMapper.class);
    private final TestRoundCaseMapper roundCases = mock(TestRoundCaseMapper.class);
    private final TestCaseMapper cases = mock(TestCaseMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final TestCaseService caseService = mock(TestCaseService.class);
    private final TestRoundService roundService = mock(TestRoundService.class);
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final SkillService skillService = mock(SkillService.class);
    private final SysConfigService configs = mock(SysConfigService.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final AgentAccessService access = mock(AgentAccessService.class);
    private final AgentWorkbenchService workbench = mock(AgentWorkbenchService.class);
    private final AgentConversationService conversations = mock(AgentConversationService.class);
    private final AgentExecutionCoordinator coordinator = mock(AgentExecutionCoordinator.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final TestAutoExecuteService service = new TestAutoExecuteService(rounds, roundCases, cases, intakes, caseService,
            roundService, attachments, skillService, configs, agents, access, workbench, conversations, coordinator,
            permissions, json);

    @Test
    void theGlobalSwitchFollowsTheConfigItemAndMissingMeansOff() {
        when(configs.findPlainValue("test.autoExecute", "enabled")).thenReturn("true", "TRUE", "false", null);

        assertTrue(service.enabled());
        assertTrue(service.enabled());
        assertFalse(service.enabled());
        assertFalse(service.enabled(), "配置项不存在或被停用时按关处理");
    }

    @Test
    void roundSwitchCannotBeTurnedOnWhileThePlatformSwitchIsOff() {
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, false, null));

        IllegalArgumentException off = assertThrows(IllegalArgumentException.class,
                () -> service.setSwitch(5L, true, 3L, "tester"));
        assertEquals(TestAutoExecuteService.GLOBALLY_OFF, off.getMessage());
        verify(rounds, never()).updateSwitch(anyLong(), anyBoolean(), anyLong());

        when(configs.findPlainValue("test.autoExecute", "enabled")).thenReturn("true");
        when(rounds.updateSwitch(5L, true, 3L)).thenReturn(1);
        service.setSwitch(5L, true, 3L, "tester");
        verify(roundService).summaryOf(5L, "tester");

        when(rounds.updateSwitch(5L, false, 9L)).thenReturn(0);
        IllegalArgumentException stale = assertThrows(IllegalArgumentException.class,
                () -> service.setSwitch(5L, false, 9L, "tester"));
        assertTrue(stale.getMessage().contains("刷新后重试"));

        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.CLOSED, true, null));
        IllegalArgumentException closed = assertThrows(IllegalArgumentException.class,
                () -> service.setSwitch(5L, false, 3L, "tester"));
        assertTrue(closed.getMessage().contains("已关闭"));
    }

    @Test
    void executionOffersOnlyEnabledTestAgentsThatCoverTheLineAndBelongToTheOperator() {
        switchesOn();
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, true, TestRoundEntity.EXEC_COMPLETED));
        when(intakes.findById(303L)).thenReturn(intake());
        when(access.actor("tester")).thenReturn(new AgentAccessService.Actor("tester", Set.of("test:auto-execute", "agent:task:operate")));
        when(agents.listAgents(null, 0, 500)).thenReturn(List.of(
                agent("a-mine", "tester", true, "TEST", "BL000001"),
                agent("a-theirs", "other", true, "TEST", "BL000001"),
                agent("a-dev", "tester", true, "BACKEND", "BL000001"),
                agent("a-off", "tester", false, "TEST", "BL000001"),
                agent("a-otherline", "tester", true, "TEST", "BL000009"),
                agent("a-unlimited", "tester", true, "TEST", null),
                new AgentDefinitionEntity("a-broken", "配置坏了", "{not json", true, "tester", 0, null, null)));
        when(roundCases.countByRoundId(5L)).thenReturn(5);
        when(roundCases.countByResult(5L)).thenReturn(List.of(status(P, 3), status(F, 1), status(N, 1)));

        TestRoundModels.ExecutionProgress progress = service.execution(5L, "tester");

        assertEquals(List.of("a-mine", "a-unlimited"), ids(progress.agents()),
                "只列启用的、岗位是测试的、授权了这条业务线的（不限范围的也算）、并且是我的员工");
        assertNull(progress.hint());
        assertEquals("a-mine", progress.agentId(), "上次用的不在列表里就用第一个");
        assertEquals("COMPLETED", progress.executeStatus());
        assertEquals(5, progress.totalCount());
        assertEquals(4, progress.reportedCount(), "除了待执行的都算已回写");
        assertEquals(1, progress.pendingCount());
        assertTrue(progress.roundEnabled());
        assertTrue(progress.globallyEnabled());
    }

    @Test
    void executionExplainsWhyThereIsNoAgentToHandTheRoundTo() {
        switchesOn();
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, true, null));
        when(intakes.findById(303L)).thenReturn(intake());
        when(agents.listAgents(null, 0, 500)).thenReturn(List.of(agent("a-theirs", "owner", true, "TEST", "BL000001")));

        when(access.actor("tester")).thenReturn(new AgentAccessService.Actor("tester", Set.of("test:auto-execute")));
        assertTrue(service.execution(5L, "tester").hint().contains("agent:task:operate"));

        when(access.actor("tester")).thenReturn(new AgentAccessService.Actor("tester", Set.of("agent:task:operate")));
        assertTrue(service.execution(5L, "tester").hint().contains("没有你能用的"), "测试员工是别人的");
        assertTrue(service.execution(5L, "tester").agents().isEmpty());

        when(access.actor("boss")).thenReturn(new AgentAccessService.Actor("boss", Set.of("agent:task:operate", "agent:manage")));
        assertEquals(List.of("a-theirs"), ids(service.execution(5L, "boss").agents()), "有数字员工管理权限的人可以用别人的员工");

        when(agents.listAgents(null, 0, 500)).thenReturn(List.of(agent("a-dev", "tester", true, "DEV", "BL000001")));
        assertTrue(service.execution(5L, "tester").hint().contains("岗位是「测试」"));
    }

    @Test
    void startNeedsBothSwitchesAnIdleOpenRoundAndPendingCases() {
        when(configs.findPlainValue("test.autoExecute", "enabled")).thenReturn("false");
        IllegalArgumentException off = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", null), "tester"));
        assertEquals(TestAutoExecuteService.GLOBALLY_OFF, off.getMessage());

        switchesOn();
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, false, null));
        IllegalArgumentException switchOff = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", null), "tester"));
        assertTrue(switchOff.getMessage().contains("开关没有打开"));

        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, true, TestRoundEntity.EXEC_RUNNING));
        IllegalArgumentException running = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", null), "tester"));
        assertTrue(running.getMessage().contains("不能重复启动"));

        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.CLOSED, true, null));
        IllegalArgumentException closed = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", null), "tester"));
        assertTrue(closed.getMessage().contains("已关闭"));

        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, true, null));
        when(intakes.findById(303L)).thenReturn(intake());
        when(roundCases.findByRoundId(5L)).thenReturn(List.of(row(77L, 11L, P), row(78L, 12L, F)));
        IllegalArgumentException nothing = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", null), "tester"));
        assertTrue(nothing.getMessage().contains("没有待执行的用例"));

        verifyNoInteractions(conversations, workbench, coordinator, skillService);
    }

    @Test
    void startHandsThePendingCasesToTheAgentAsATestExecuteTurnAndRecordsTheRun() {
        switchesOn();
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, true, null));
        when(intakes.findById(303L)).thenReturn(intake());
        when(roundCases.findByRoundId(5L)).thenReturn(List.of(row(77L, 11L, N), row(78L, 12L, P)));
        when(cases.findByIds(List.of(11L))).thenReturn(List.of(aCase(11L, TestCaseEntity.REVIEWED)));
        when(caseService.toResponse(any(TestCaseEntity.class))).thenReturn(item(11L, "TC2026120011", "登录", 3, 5));
        SkillModels.Detail enabledSkill = skill(3L, "ENABLED");
        when(skillService.detail(3L, "tester")).thenReturn(enabledSkill);
        when(conversations.startSystemTurn(eq("agent-1"), eq(AgentConversationEntity.TEST_EXECUTE), eq("TR2026120001"),
                anyString(), anyString(), eq("tester"))).thenReturn(new AgentConversationService.SystemTurn("conversation-1", "message-1", run("run-1")));
        when(rounds.startExecution(5L, "agent-1", "run-1", "[3]", 3L)).thenReturn(1);
        TestRoundModels.Summary summary = summary();
        when(roundService.summaryOf(5L, "tester")).thenReturn(summary);

        TestRoundModels.Summary started = service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", List.of(3L, 3L)), "tester");

        assertSame(summary, started);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(conversations).startSystemTurn(eq("agent-1"), eq(AgentConversationEntity.TEST_EXECUTE), eq("TR2026120001"),
                eq("测试执行 TR2026120001 · 第一轮"), message.capture(), eq("tester"));
        String text = message.getValue();
        assertTrue(text.contains("需求：保费分期登录改造（#303）"));
        assertTrue(text.contains("测试轮次：TR2026120001 第一轮（功能），环境：TEST"));
        assertTrue(text.contains("【caseId=11】TC2026120011 登录（优先级 P1，FUNCTION）"));
        assertTrue(text.contains("1. 第1步：做做做做做"), "步骤要写给员工");
        assertFalse(text.contains("caseId=12"), "已经出结果的用例不再交给员工");
        assertTrue(text.contains("report_test_case_results"), "要告诉员工用哪个工具回写");
        assertTrue(text.length() < 12000);
        verify(workbench).requireAssignable(eq("agent-1"), eq(List.of(new AgentScope("BL000001", "TEST"))), eq("tester"));
        verify(coordinator).drain();
    }

    @Test
    void aStaleRoundCancelsTheStartSoNoRunIsLeftBehind() {
        switchesOn();
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, true, null));
        when(intakes.findById(303L)).thenReturn(intake());
        when(roundCases.findByRoundId(5L)).thenReturn(List.of(row(77L, 11L, N)));
        when(cases.findByIds(List.of(11L))).thenReturn(List.of(aCase(11L, TestCaseEntity.REVIEWED)));
        when(caseService.toResponse(any(TestCaseEntity.class))).thenReturn(item(11L, "TC2026120011", "登录", 1, 5));
        when(conversations.startSystemTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new AgentConversationService.SystemTurn("conversation-1", "message-1", run("run-1")));
        when(rounds.startExecution(anyLong(), anyString(), anyString(), anyString(), anyLong())).thenReturn(0);

        IllegalArgumentException stale = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", null), "tester"));

        assertTrue(stale.getMessage().contains("刷新后重试"));
        verify(coordinator, never()).drain();
    }

    @Test
    void startRejectsDisabledOrInvisibleSkillsBeforeAnyTurnIsCreated() {
        switchesOn();
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN, true, null));
        when(intakes.findById(303L)).thenReturn(intake());
        when(roundCases.findByRoundId(5L)).thenReturn(List.of(row(77L, 11L, N)));
        when(cases.findByIds(List.of(11L))).thenReturn(List.of(aCase(11L, TestCaseEntity.REVIEWED)));
        when(caseService.toResponse(any(TestCaseEntity.class))).thenReturn(item(11L, "TC2026120011", "登录", 1, 5));
        SkillModels.Detail disabledSkill = skill(3L, "DISABLED");
        when(skillService.detail(3L, "tester")).thenReturn(disabledSkill);

        IllegalArgumentException disabled = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", List.of(3L)), "tester"));
        assertTrue(disabled.getMessage().contains("没有启用"));

        when(skillService.detail(4L, "tester")).thenThrow(new IllegalArgumentException("技能不存在"));
        IllegalArgumentException invisible = assertThrows(IllegalArgumentException.class,
                () -> service.start(5L, new TestRoundModels.AutoExecuteRequest("agent-1", List.of(4L)), "tester"));
        assertEquals("技能不存在", invisible.getMessage(), "别人的私人技能在这里就被拒");

        verifyNoInteractions(conversations);
    }

    @Test
    void messageKeepsWhatFitsAndNamesWhatItLeftForHumans() {
        List<TestCaseResponse> items = new ArrayList<>();
        items.add(item(11L, "TC2026120011", "登录", 3, 5));
        items.add(item(12L, "TC2026120012", "步骤特别多的用例", 8, 1000));
        for (long id = 100; id < 160; id++) items.add(item(id, "TC2026120" + id, "用例" + id, 6, 200));

        TestAutoExecuteService.Task task = TestAutoExecuteService.message(intake(), round(TestRoundEntity.OPEN, true, null), items);

        assertTrue(task.assigned() < items.size(), "装不下的不硬塞");
        assertEquals(items.size(), task.assigned() + task.omitted());
        assertTrue(task.text().length() <= 12000, "整条消息不超上限，实际 " + task.text().length());
        assertTrue(task.text().contains("另有 " + task.omitted() + " 条用例这次没有交给你"));
        // 短的在、单条太长的留给人工、其余按顺序装到装不下为止
        List<Long> expected = new ArrayList<>(List.of(11L));
        for (long id = 100; id < 100 + task.assigned() - 1; id++) expected.add(id);
        assertEquals(expected, caseIdsIn(task.text()));
        assertFalse(task.text().contains("caseId=12"));
    }

    private static List<Long> caseIdsIn(String text) {
        List<Long> ids = new ArrayList<>();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("【caseId=(\\d+)】").matcher(text);
        while (matcher.find()) ids.add(Long.parseLong(matcher.group(1)));
        return ids;
    }

    @Test
    void reportWritesEachPendingCaseOnceAndRefusesEverythingElse() {
        TestRoundEntity round = round(TestRoundEntity.OPEN, true, TestRoundEntity.EXEC_RUNNING);
        round.setExecuteRunId("run-1");
        when(rounds.findByExecuteRunId("run-1")).thenReturn(round);
        when(roundCases.find(5L, 11L)).thenReturn(row(77L, 11L, N));
        when(roundCases.find(5L, 12L)).thenReturn(row(78L, 12L, N));
        when(roundCases.find(5L, 99L)).thenReturn(null);
        when(roundCases.reportByAgent(eq(77L), eq(P), eq(""), eq("run-1"), eq("tester"))).thenReturn(1);
        when(roundCases.reportByAgent(eq(78L), eq(F), eq("按钮没反应"), eq("run-1"), eq("tester"))).thenReturn(0);
        when(roundCases.countByResult(5L)).thenReturn(List.of(status(N, 1)));
        when(attachments.listTestRoundEvidence(77L)).thenReturn(List.of());

        Map<String, Object> outcome = service.report(run("run-1"), List.of(
                new TestCaseResultPort.Result(11L, P, null, "shot.png", "image/png", new byte[]{1}),
                new TestCaseResultPort.Result(12L, F, "按钮没反应", null, null, null),
                new TestCaseResultPort.Result(99L, TestRoundCaseEntity.ERROR, "没有账号", null, null, null)));

        assertEquals("TR2026120001", outcome.get("roundNo"));
        assertEquals(1, outcome.get("accepted"));
        List<?> rejected = (List<?>) outcome.get("rejected");
        assertEquals(2, rejected.size());
        assertTrue(rejected.get(0).toString().contains("已经回写过"));
        assertTrue(rejected.get(1).toString().contains("不在本轮任务里"));
        assertTrue(outcome.get("message").toString().contains("还有 1 条"));
        verify(attachments).appendTestRoundEvidence(eq(77L), eq("shot.png"), eq("image/png"), any(byte[].class));
        verify(attachments, never()).appendTestRoundEvidence(eq(78L), anyString(), anyString(), any(byte[].class));
    }

    @Test
    void reportCutsLongReasonsAndDropsScreenshotsOverTheLimitWithoutFailingTheResult() {
        TestRoundEntity round = round(TestRoundEntity.OPEN, true, TestRoundEntity.EXEC_RUNNING);
        when(rounds.findByExecuteRunId("run-1")).thenReturn(round);
        when(roundCases.find(5L, 11L)).thenReturn(row(77L, 11L, N));
        when(roundCases.reportByAgent(eq(77L), eq(F), eq("因".repeat(1000)), eq("run-1"), eq("tester"))).thenReturn(1);
        when(attachments.listTestRoundEvidence(77L)).thenReturn(List.copyOf(Collections.nCopies(6, mock(AttachmentResponse.class))));
        when(roundCases.countByResult(5L)).thenReturn(List.of());

        Map<String, Object> outcome = service.report(run("run-1"), List.of(
                new TestCaseResultPort.Result(11L, F, "因".repeat(3000), "shot.png", "image/png", new byte[]{1})));

        assertEquals(1, outcome.get("accepted"));
        assertEquals(1, outcome.get("evidenceDropped"), "截图满了只丢截图，结果照收");
        verify(attachments, never()).appendTestRoundEvidence(anyLong(), anyString(), anyString(), any(byte[].class));
        assertTrue(outcome.get("message").toString().contains("已全部回写"));
    }

    @Test
    void reportIsOnlyForTheRunningTestRound() {
        when(rounds.findByExecuteRunId("run-1")).thenReturn(null);
        AccessDeniedException outsider = assertThrows(AccessDeniedException.class,
                () -> service.report(run("run-1"), List.of(new TestCaseResultPort.Result(11L, P, null, null, null, null))));
        assertTrue(outsider.getMessage().contains("不属于任何测试轮次"));

        when(rounds.findByExecuteRunId("run-1")).thenReturn(round(TestRoundEntity.OPEN, true, TestRoundEntity.EXEC_COMPLETED));
        assertThrows(IllegalStateException.class,
                () -> service.report(run("run-1"), List.of(new TestCaseResultPort.Result(11L, P, null, null, null, null))));
        verify(roundCases, never()).reportByAgent(anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void skillIdsComeFromWhatTheRoundRecordedAndGarbageMeansNone() {
        when(rounds.findByRoundNo("TR2026120001")).thenReturn(round(TestRoundEntity.OPEN, true, null));
        assertTrue(service.supports(AgentConversationEntity.TEST_EXECUTE));
        assertFalse(service.supports(AgentConversationEntity.USER));

        TestRoundEntity withSkills = round(TestRoundEntity.OPEN, true, null);
        when(rounds.findByRoundNo("TR2026120002")).thenReturn(withSkills);
        assertTrue(service.skillIds("TR2026120002").isEmpty(), "没记过技能");
        withSkills.setSkillIdsJson("[3,4]");
        assertEquals(List.of(3L, 4L), service.skillIds("TR2026120002"));
        withSkills.setSkillIdsJson("{坏了");
        assertTrue(service.skillIds("TR2026120002").isEmpty(), "读不出来按没有技能处理");
        when(rounds.findByRoundNo("TR2026120003")).thenReturn(null);
        assertTrue(service.skillIds("TR2026120003").isEmpty());
    }

    private void switchesOn() {
        when(configs.findPlainValue("test.autoExecute", "enabled")).thenReturn("true");
    }

    private static TestRoundEntity round(String status, boolean enabled, String executeStatus) {
        TestRoundEntity round = new TestRoundEntity();
        round.setId(5L);
        round.setRoundNo("TR2026120001");
        round.setIntakeId(303L);
        round.setSeqNo(1);
        round.setTitle("第一轮");
        round.setRoundType(TestRoundEntity.FUNCTION);
        round.setEnvironmentCode("TEST");
        round.setStatus(status);
        round.setAutoExecuteEnabled(enabled);
        round.setExecuteStatus(executeStatus);
        round.setExecuteAgentId("a-retired");
        round.setVersion(3L);
        return round;
    }

    private static TestRoundCaseEntity row(Long id, Long caseId, String result) {
        TestRoundCaseEntity row = new TestRoundCaseEntity();
        row.setId(id);
        row.setRoundId(5L);
        row.setCaseId(caseId);
        row.setResult(result);
        return row;
    }

    private static TestCaseEntity aCase(Long id, String status) {
        TestCaseEntity entity = new TestCaseEntity();
        entity.setId(id);
        entity.setCaseNo("TC20261200" + id);
        entity.setTitle("用例" + id);
        entity.setStatus(status);
        return entity;
    }

    private static TestCaseResponse item(Long id, String caseNo, String title, int steps, int stepChars) {
        List<TestCaseStep> list = new ArrayList<>();
        for (int i = 1; i <= steps; i++) list.add(new TestCaseStep(i, "第" + i + "步：" + "做".repeat(stepChars), "看到结果"));
        return new TestCaseResponse(id, caseNo, "BL000001", "saps", 0L, "订单/下单", title, "已登录", list, "下单成功", null,
                "P1", "FUNCTION", "REVIEWED", "MANUAL", null, "tester", List.of(), 0L, "tester", null, null, null);
    }

    private static IntakeRecordEntity intake() {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setBusinessLineCode("BL000001");
        intake.setRequirementName("保费分期登录改造");
        return intake;
    }

    private static AgentDefinitionEntity agent(String id, String owner, boolean enabled, String position, String line) {
        String scopes = line == null ? "[]" : "[{\"businessLineCode\":\"" + line + "\",\"environmentCode\":\"TEST\"}]";
        String configuration = "{\"name\":\"员工" + id + "\",\"description\":\"测试\",\"providerConfigId\":1,\"scopes\":" + scopes
                + ",\"position\":\"" + position + "\"}";
        return new AgentDefinitionEntity(id, "员工" + id, configuration, enabled, owner, 0, null, null);
    }

    private static AgentRunEntity run(String id) {
        return new AgentRunEntity(id, "agent-1", "trigger", "tester", "{}", "{}", "{}", "QUEUED", 0, 0, false, null, null,
                null, null, null, 0, CREATED, CREATED, "conversation-1", "message-1", null);
    }

    private static SkillModels.Detail skill(Long id, String status) {
        // 先把桩打完再交给外层的 when：在 when 的参数里打桩会被 Mockito 当成没打完
        SkillModels.Detail skill = mock(SkillModels.Detail.class);
        when(skill.status()).thenReturn(status);
        when(skill.name()).thenReturn("登录");
        return skill;
    }

    private static StatusCount status(String status, long total) {
        StatusCount count = new StatusCount();
        count.setStatus(status);
        count.setTotal(total);
        return count;
    }

    private static TestRoundModels.Summary summary() {
        return new TestRoundModels.Summary(5L, "TR2026120001", 303L, "BL000001", 1, "第一轮", "FUNCTION", "TEST", "OPEN", true,
                TestRoundEntity.EXEC_RUNNING, "agent-1", "run-1", null, null, null, null, "tester", null, 4L,
                new TestRoundModels.Counts(2, 0, 0, 0, 0, 0, 2, 0));
    }

    private static List<String> ids(List<TestRoundModels.ExecuteAgent> agents) {
        return agents.stream().map(TestRoundModels.ExecuteAgent::id).toList();
    }
}
