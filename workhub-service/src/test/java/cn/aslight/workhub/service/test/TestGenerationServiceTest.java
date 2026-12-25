package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeClarificationAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestGenerationTaskMapper;
import cn.aslight.workhub.dao.test.TestModuleMapper;
import cn.aslight.workhub.dao.test.TestPointMapper;
import cn.aslight.workhub.model.intake.IntakeClarificationAnalysisEntity;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.model.test.TestCaseDraft;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestGenerationModels;
import cn.aslight.workhub.model.test.TestGenerationModels.GeneratedCase;
import cn.aslight.workhub.model.test.TestGenerationModels.GenerationResult;
import cn.aslight.workhub.model.test.TestGenerationTaskEntity;
import cn.aslight.workhub.model.test.TestModuleEntity;
import cn.aslight.workhub.model.test.TestPointEntity;
import cn.aslight.workhub.model.test.TestPointResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayRequest;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.skill.SkillResolveService;
import cn.aslight.workhub.service.skill.SkillService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.access.AccessDeniedException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-22：生成任务——发起不重复、后台调 AI 场景、失败不产生数据、确认后才落库。 */
class TestGenerationServiceTest {
    private final TestGenerationTaskMapper tasks = mock(TestGenerationTaskMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final DevelopmentAnalysisMapper analyses = mock(DevelopmentAnalysisMapper.class);
    private final IntakeClarificationAnalysisMapper clarifications = mock(IntakeClarificationAnalysisMapper.class);
    private final IntakeHistoryMapper histories = mock(IntakeHistoryMapper.class);
    private final TestPointMapper pointMapper = mock(TestPointMapper.class);
    private final TestPointService pointService = mock(TestPointService.class);
    private final TestCaseService caseService = mock(TestCaseService.class);
    private final TestModuleMapper modules = mock(TestModuleMapper.class);
    private final SkillService skillService = mock(SkillService.class);
    private final SkillResolveService skillResolver = mock(SkillResolveService.class);
    private final AiGatewayClient gateway = mock(AiGatewayClient.class);
    private final TaskExecutor executor = mock(TaskExecutor.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final TestGenerationService service = new TestGenerationService(tasks, intakes, analyses, clarifications, histories,
            pointMapper, pointService, caseService, modules, skillService, skillResolver, gateway, executor, permissions, json);

    @BeforeEach
    void grantBothEditPermissions() {
        grantPermissions(1L, TestGenerationService.POINT_EDIT, TestGenerationService.CASE_EDIT);
    }

    @Test
    void caseTasksNeedTheCaseEditPermissionEvenThoughTheEndpointAdmitsEitherPermission() {
        grantPermissions(2L, TestGenerationService.POINT_EDIT);
        when(tasks.findById(7L)).thenReturn(task(7L, "TEST_CASE", TestGenerationModels.SUCCESS, null, "{\"cases\":[]}"));

        AccessDeniedException start = assertThrows(AccessDeniedException.class,
                () -> service.start(request("TEST_CASE", List.of(5L)), "tester"));
        assertTrue(start.getMessage().contains("维护用例"));
        AccessDeniedException confirm = assertThrows(AccessDeniedException.class,
                () -> service.confirm(7L, confirmRequest(indexes()), "tester"));
        assertTrue(confirm.getMessage().contains("维护用例"));
        // 只有测试点权限的人出测试点没问题
        SysUserEntity pointOnly = new SysUserEntity();
        pointOnly.setId(4L);
        when(permissions.requireActiveUser("point-only")).thenReturn(pointOnly);
        when(permissions.permissionCodes(4L)).thenReturn(List.of(TestGenerationService.POINT_EDIT));
        when(intakes.findById(303L)).thenReturn(intake());
        TestGenerationModels.TaskResponse pointTask = service.start(request("TEST_POINT", List.of()), "point-only");
        assertEquals("PENDING", pointTask.status());
        verify(executor).execute(any(Runnable.class));

        grantPermissions(3L, TestGenerationService.CASE_EDIT);
        AccessDeniedException point = assertThrows(AccessDeniedException.class,
                () -> service.start(request("TEST_POINT", List.of()), "tester"));
        assertTrue(point.getMessage().contains("维护测试点"));

        verifyNoInteractions(gateway, caseService, pointService, histories);
    }

    private void grantPermissions(Long userId, String... codes) {
        SysUserEntity user = new SysUserEntity();
        user.setId(userId);
        when(permissions.requireActiveUser("tester")).thenReturn(user);
        when(permissions.permissionCodes(userId)).thenReturn(List.of(codes));
    }

    @Test
    void caseTasksNeedConfirmedTestPointsOfThisIntakeAndTheTypeMustBeKnown() {
        when(intakes.findById(303L)).thenReturn(intake());

        IllegalArgumentException type = assertThrows(IllegalArgumentException.class,
                () -> service.start(request("UAT", List.of()), "tester"));
        assertTrue(type.getMessage().contains("任务类型"));

        IllegalArgumentException none = assertThrows(IllegalArgumentException.class,
                () -> service.start(request("TEST_CASE", List.of()), "tester"));
        assertTrue(none.getMessage().contains("先选已确认的测试点"));

        TestPointEntity pending = point(5L, 303L, TestPointEntity.PENDING);
        when(pointMapper.findById(5L)).thenReturn(pending);
        IllegalArgumentException unconfirmed = assertThrows(IllegalArgumentException.class,
                () -> service.start(request("TEST_CASE", List.of(5L)), "tester"));
        assertTrue(unconfirmed.getMessage().contains("还没确认"));

        pending.setStatus(TestPointEntity.CONFIRMED);
        pending.setIntakeId(999L);
        IllegalArgumentException foreign = assertThrows(IllegalArgumentException.class,
                () -> service.start(request("TEST_CASE", List.of(5L)), "tester"));
        assertTrue(foreign.getMessage().contains("不属于这个需求"));

        verifyNoInteractions(executor, gateway);
    }

    @Test
    void anOpenTaskIsReturnedAsIsAndANewOneRunsOnTheExecutorWithSkillsInThePrompt() {
        when(intakes.findById(303L)).thenReturn(intake());
        TestGenerationTaskEntity open = task(7L, "TEST_POINT", TestGenerationModels.RUNNING, null, null);
        when(tasks.findOpen(303L, "TEST_POINT")).thenReturn(open);

        TestGenerationModels.TaskResponse existing = service.start(request("TEST_POINT", List.of()), "tester");
        assertEquals(7L, existing.id());
        assertEquals("RUNNING", existing.status());
        verifyNoInteractions(executor);

        when(tasks.findOpen(303L, "TEST_POINT")).thenReturn(null);
        doAnswer(invocation -> {
            ((TestGenerationTaskEntity) invocation.getArgument(0)).setId(8L);
            return 1;
        }).when(tasks).insert(any(TestGenerationTaskEntity.class));
        List<Runnable> queued = new ArrayList<>();
        doAnswer(invocation -> {
            queued.add(invocation.getArgument(0));
            return null;
        }).when(executor).execute(any(Runnable.class));

        TestGenerationModels.TaskResponse started = service.start(request("TEST_POINT", List.of()), "tester");

        assertEquals("PENDING", started.status());
        assertEquals(1, queued.size());
        verifyNoInteractions(gateway);

        runQueued(queued.get(0));
        ArgumentCaptor<AiGatewayRequest> call = ArgumentCaptor.forClass(AiGatewayRequest.class);
        verify(gateway).executeStructured(call.capture());
        assertEquals(AiUseCaseDefinitions.TEST_POINT_GENERATE, call.getValue().useCaseCode());
        assertTrue(call.getValue().outputSchema().contains("\"testPoints\""));
        Map<String, Object> variables = call.getValue().variables();
        assertEquals("保费分期登录改造", variables.get("requirementTitle"));
        assertEquals("没有待办事项的支付\n\n需求摘要", variables.get("requirementSummary"));
        assertTrue(variables.get("skills").toString().contains("## 技能：需求分析与测试点提取"), "场景引用的技能正文进 skills 变量");
        assertFalse(variables.containsKey("testPoints"), "出测试点不需要测试点变量");
        assertEquals("（没有已确认的研发任务）", variables.get("workItems"));
        verify(tasks).recordSkills(8L, "[11]");
        verify(tasks).succeed(eq(8L), contains("\"testPoints\""));
        verify(tasks, never()).fail(anyLong(), anyString());
    }

    @Test
    void aFailingModelOrUnparsableOutputMarksTheTaskFailedAndProducesNothing() {
        when(intakes.findById(303L)).thenReturn(intake());
        when(tasks.start(8L)).thenReturn(1);
        when(tasks.findById(8L)).thenReturn(task(8L, "TEST_POINT", TestGenerationModels.RUNNING, "{\"testPointIds\":[],\"skillIds\":[]}", null));
        when(skillResolver.forScene(anyString(), anyList(), anyString())).thenReturn(List.of());

        when(gateway.executeStructured(any())).thenReturn(AiGatewayResult.failed("模型服务暂时不可用", "p", "m", 1));
        service.execute(8L, "tester");
        verify(tasks).fail(8L, "模型服务暂时不可用");

        when(gateway.executeStructured(any())).thenReturn(AiGatewayResult.succeeded("这不是 JSON", "p", "m", 1));
        service.execute(8L, "tester");
        verify(tasks).fail(eq(8L), argThat((String message) -> message.contains("不是约定的格式")));

        when(gateway.executeStructured(any())).thenReturn(AiGatewayResult.succeeded("{\"testPoints\":null}", "p", "m", 1));
        service.execute(8L, "tester");
        verify(tasks, times(3)).fail(anyLong(), anyString());

        // 场景没配置这类内部异常：原因给一句能看懂的，不带内部原文
        when(gateway.executeStructured(any())).thenThrow(new IllegalStateException("AI 场景配置不存在: intake.test-point.generate"));
        service.execute(8L, "tester");
        verify(tasks).fail(eq(8L), argThat((String message) ->
                message.contains("场景") && !message.contains("配置不存在") && !message.contains("intake.")));

        verify(tasks, never()).succeed(anyLong(), anyString());
        verifyNoInteractions(pointService, caseService, histories);
    }

    @Test
    void confirmingPointsLandsTheSelectedOnesAsConfirmedAndWritesTheIntakeHistory() {
        String result = """
                {"clarifyQuestions":["利息怎么算"],"hiddenRisks":[],"coverageSummary":"覆盖了主流程",
                 "testPoints":[{"title":"登录成功","description":"用正确账号密码","moduleName":"登录","riskLevel":"HIGH"},
                               {"title":"  ","description":"空的"},
                               {"title":"密码错三次锁定","sceneType":"ABNORMAL"}]}
                """;
        when(tasks.findById(7L)).thenReturn(task(7L, "TEST_POINT", TestGenerationModels.SUCCESS, "{\"testPointIds\":[],\"skillIds\":[]}", result));
        when(tasks.confirm(eq(7L), anyInt(), eq("tester"))).thenReturn(1);
        when(pointService.createDrafts(eq(303L), anyList(), eq(TestPointEntity.CONFIRMED), eq("tester"), anyString())).thenReturn(2);

        TestGenerationModels.ConfirmResult confirmed = service.confirm(7L, confirmRequest(indexes(2, 0)), "tester");

        assertEquals(2, confirmed.createdCount());
        assertEquals(2, confirmed.confirmedCount());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TestPointResponse.Draft>> drafts = ArgumentCaptor.forClass(List.class);
        verify(pointService).createDrafts(eq(303L), drafts.capture(), eq(TestPointEntity.CONFIRMED), eq("tester"),
                eq("AI 生成测试点 3 条，确认 2 条"));
        assertEquals(List.of("登录成功", "密码错三次锁定"), drafts.getValue().stream().map(TestPointResponse.Draft::title).toList(), "按升序落库");
        assertEquals("generation:7:0", drafts.getValue().get(0).origin());
        assertEquals("HIGH", drafts.getValue().get(0).riskLevel());
        assertEquals(TestPointEntity.SOURCE_AI, drafts.getValue().get(0).source());
        verifyNoInteractions(caseService, histories);
    }

    @Test
    void confirmingCasesCreatesDraftsFindsTheModuleByNameLinksTheIntakeAndFillsTheTestPoint() {
        String result = """
                {"clarifyQuestions":[],"hiddenRisks":[],"coverageSummary":null,
                 "cases":[
                   {"testPointRef":"1","title":"用正确账号登录","moduleName":"对账单","priority":"P0","caseType":"功能",
                    "preconditions":"已开通","steps":[{"action":"输入账号密码","expected":"进入首页"},{"action":"点登录","expected":"进入工作台"}]},
                   {"testPointRef":"1","title":"没有模块的用例","priority":"奇怪","caseType":"别的",
                    "steps":[{"action":"做一步"}]},
                   {"title":"  ","steps":[{"action":"x"}]},
                   {"title":"没有步骤的用例","steps":[]}]}
                ]}
                """;
        when(tasks.findById(7L)).thenReturn(task(7L, "TEST_CASE", TestGenerationModels.SUCCESS,
                "{\"testPointIds\":[5,6],\"skillIds\":[],\"systemName\":\"xxt\"}", result));
        // 需求带着研发任务草稿：涉及的系统从这里来，按模块名找归属时只在涉及系统里找
        IntakeRecordEntity withDraft = intake();
        withDraft.setLatestDevelopmentDraftJson("{\"workItems\":[{\"title\":\"登录改造\",\"moduleName\":\"登录\",\"systemTags\":[\"saps\"]}]}");
        when(intakes.findById(303L)).thenReturn(withDraft);
        TestModuleEntity module = new TestModuleEntity();
        module.setId(31L);
        module.setBusinessLineCode("BL000001");
        module.setSystemName("saps");
        module.setModuleName("对账单");
        when(modules.findEnabledByNameInSystems("BL000001", List.of("saps"), "对账单")).thenReturn(module);
        when(pointMapper.findById(5L)).thenReturn(point(5L, 303L, TestPointEntity.CONFIRMED));
        TestPointEntity taken = point(6L, 303L, TestPointEntity.CONFIRMED);
        taken.setCaseId(777L);
        when(pointMapper.findById(6L)).thenReturn(taken);
        when(caseService.createDraft(any(TestCaseDraft.class), eq("tester"))).thenAnswer(invocation -> {
            TestCaseDraft draft = invocation.getArgument(0);
            TestCaseEntity entity = new TestCaseEntity();
            entity.setId(draft.moduleId() != null && draft.moduleId() == 31L ? 901L : 902L);
            return entity;
        });
        when(tasks.confirm(eq(7L), anyInt(), eq("tester"))).thenReturn(1);

        TestGenerationModels.ConfirmResult confirmed = service.confirm(7L, confirmRequest(indexes(0, 1, 2, 3)), "tester");

        // 第 3 条没有标题、第 4 条没有步骤：不落库，但序号算在确认的 4 条里
        assertEquals(2, confirmed.createdCount());
        assertEquals(4, confirmed.confirmedCount());
        ArgumentCaptor<TestCaseDraft> drafts = ArgumentCaptor.forClass(TestCaseDraft.class);
        verify(caseService, times(2)).createDraft(drafts.capture(), eq("tester"));
        TestCaseDraft first = drafts.getAllValues().get(0);
        assertEquals("用正确账号登录", first.title());
        assertEquals("saps", first.systemName(), "模块名在涉及系统的模块树里找到了，归到那个模块的系统");
        assertEquals(31L, first.moduleId());
        assertEquals("P0", first.priority());
        assertEquals("FUNCTION", first.caseType(), "中文类型对到编码");
        assertEquals(TestCaseEntity.DRAFT, first.status());
        assertEquals(TestCaseEntity.SOURCE_AI, first.source());
        assertEquals("generation:7:0", first.origin());
        assertEquals(2, first.steps().size());
        assertEquals("进入首页", first.steps().get(0).expected());
        TestCaseDraft second = drafts.getAllValues().get(1);
        assertEquals("P1", second.priority(), "认不出的优先级按 P1");
        assertEquals("FUNCTION", second.caseType());
        assertEquals("xxt", second.systemName(), "模块找不到就归到发起时指定的兜底系统");
        assertEquals(0L, second.moduleId());

        verify(caseService).linkQuietly(901L, 303L, TestCaseEntity.LINK_NEW, "tester");
        verify(caseService).linkQuietly(902L, 303L, TestCaseEntity.LINK_NEW, "tester");
        // testPointRef 是发起时传给模型的编号：1 对应第 5 号测试点。两条用例都指向它，只连第一条
        verify(pointService, times(1)).attachCase(5L, 901L, "tester");
        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(histories).insert(history.capture());
        assertEquals(303L, history.getValue().getIntakeId());
        assertTrue(history.getValue().getDetailText().contains("AI 生成用例 4 条，确认 2 条"));
    }

    @Test
    void aMissingOrForeignFallbackModuleIsRejectedBeforeAnyCaseIsWritten() {
        String result = """
                {"cases":[{"title":"用例","steps":[{"action":"做一步"}]}]}
                """;
        when(tasks.findById(7L)).thenReturn(task(7L, "TEST_CASE", TestGenerationModels.SUCCESS,
                "{\"testPointIds\":[],\"skillIds\":[]}", result));
        when(intakes.findById(303L)).thenReturn(intake());
        TestGenerationModels.ConfirmRequest request = new TestGenerationModels.ConfirmRequest(indexes(0), null, 99L);

        when(modules.findById(99L)).thenReturn(null);
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class, () -> service.confirm(7L, request, "tester"));
        assertTrue(missing.getMessage().contains("所属模块不存在"));

        TestModuleEntity foreign = new TestModuleEntity();
        foreign.setId(99L);
        foreign.setBusinessLineCode("BL000009");
        foreign.setStatus(TestModuleEntity.ENABLED);
        when(modules.findById(99L)).thenReturn(foreign);
        IllegalArgumentException elsewhere = assertThrows(IllegalArgumentException.class, () -> service.confirm(7L, request, "tester"));
        assertTrue(elsewhere.getMessage().contains("不在需求的业务线下"));

        verifyNoInteractions(caseService, pointService);
    }

    @Test
    void confirmIsRefusedWhenTheTaskIsNotReadyAlreadyConfirmedOrAnIndexIsOutOfRange() {
        when(tasks.findById(7L)).thenReturn(task(7L, "TEST_POINT", TestGenerationModels.RUNNING, null, null));
        IllegalArgumentException running = assertThrows(IllegalArgumentException.class,
                () -> service.confirm(7L, confirmRequest(indexes(0)), "tester"));
        assertTrue(running.getMessage().contains("还没有生成成功"));

        TestGenerationTaskEntity done = task(7L, "TEST_POINT", TestGenerationModels.SUCCESS, "{\"testPointIds\":[],\"skillIds\":[]}",
                "{\"testPoints\":[{\"title\":\"一\"},{\"title\":\"二\"}]}");
        done.setConfirmedCount(2);
        when(tasks.findById(7L)).thenReturn(done);
        IllegalArgumentException twice = assertThrows(IllegalArgumentException.class,
                () -> service.confirm(7L, confirmRequest(indexes(0)), "tester"));
        assertTrue(twice.getMessage().contains("已经确认过"));

        done.setConfirmedCount(null);
        IllegalArgumentException out = assertThrows(IllegalArgumentException.class,
                () -> service.confirm(7L, confirmRequest(indexes(2)), "tester"));
        assertTrue(out.getMessage().contains("超出范围"));
        IllegalArgumentException none = assertThrows(IllegalArgumentException.class,
                () -> service.confirm(7L, confirmRequest(indexes()), "tester"));
        assertTrue(none.getMessage().contains("先勾选"));

        verifyNoInteractions(pointService, caseService);
    }

    @Test
    void helpersBuildThePromptTextAndNormalizeIndexes() {
        assertEquals(List.of(0, 2, 5), TestGenerationService.normalizeIndexes(List.of(2, 0, 2, 5), 6), "去重升序");
        assertEquals("（没有已确认的研发任务）", TestGenerationService.workItemsText(null));
        assertEquals("（没有澄清记录）", service.clarificationText(null));
        assertEquals("（没有澄清记录）", service.clarificationText(new IntakeClarificationAnalysisEntity()));

        IntakeClarificationAnalysisEntity analysis = new IntakeClarificationAnalysisEntity();
        analysis.setItemsJson("[{\"title\":\"利息怎么算\",\"responseText\":\"按日计息\",\"status\":\"RESOLVED\"},{\"title\":\"额度上限\"}]");
        assertEquals("- 利息怎么算：按日计息（状态：RESOLVED）\n- 额度上限：（还没回复）", service.clarificationText(analysis));
        analysis.setItemsJson("{坏了");
        assertEquals("（澄清记录读不出来）", service.clarificationText(analysis));
    }

    private void runQueued(Runnable runnable) {
        when(tasks.start(8L)).thenReturn(1);
        when(tasks.findById(8L)).thenReturn(task(8L, "TEST_POINT", TestGenerationModels.RUNNING,
                "{\"testPointIds\":[],\"skillIds\":[11]}", null));
        when(skillResolver.forScene(eq(AiUseCaseDefinitions.TEST_POINT_GENERATE), eq(List.of(11L)), eq("tester")))
                .thenReturn(List.of(new SkillResolveService.Resolved(11L, "requirement-analysis-and-test-points", "需求分析与测试点提取",
                        "什么时候用", "COMPANY", "正文")));
        when(gateway.executeStructured(any())).thenReturn(AiGatewayResult.succeeded(
                "{\"testPoints\":[{\"title\":\"登录成功\"}],\"clarifyQuestions\":[\"利息怎么算\"],\"hiddenRisks\":[]}", "p", "m", 1));
        runnable.run();
    }

    private static List<Integer> indexes(int... values) {
        return java.util.Arrays.stream(values).boxed().toList();
    }

    private static TestGenerationModels.StartRequest request(String type, List<Long> pointIds) {
        return new TestGenerationModels.StartRequest(303L, type, pointIds, List.of(), null, null);
    }

    private static TestGenerationModels.ConfirmRequest confirmRequest(List<Integer> indexes) {
        return new TestGenerationModels.ConfirmRequest(indexes, null, null);
    }

    private static TestGenerationTaskEntity task(Long id, String type, String status, String inputJson, String resultJson) {
        TestGenerationTaskEntity task = new TestGenerationTaskEntity();
        task.setId(id);
        task.setIntakeId(303L);
        task.setTaskType(type);
        task.setStatus(status);
        task.setInputJson(inputJson);
        task.setResultJson(resultJson);
        task.setCreatedBy("tester");
        return task;
    }

    private static IntakeRecordEntity intake() {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setBusinessLineCode("BL000001");
        intake.setRequirementName("保费分期登录改造");
        intake.setRequirementSummary("没有待办事项的支付");
        intake.setRequirementDigest("需求摘要");
        return intake;
    }

    private static TestPointEntity point(Long id, Long intakeId, String status) {
        TestPointEntity point = new TestPointEntity();
        point.setId(id);
        point.setIntakeId(intakeId);
        point.setTitle("测试点" + id);
        point.setStatus(status);
        return point;
    }
}
