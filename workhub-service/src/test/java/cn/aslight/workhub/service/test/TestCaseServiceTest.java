package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.test.TestCaseHistoryMapper;
import cn.aslight.workhub.dao.test.TestCaseLinkMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestCaseSeqMapper;
import cn.aslight.workhub.dao.test.TestModuleMapper;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.test.IdCount;
import cn.aslight.workhub.model.test.TestCaseBatchLinkRequest;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseForm;
import cn.aslight.workhub.model.test.TestCaseHistoryEntity;
import cn.aslight.workhub.model.test.TestCaseImportResult;
import cn.aslight.workhub.model.test.TestCaseLinkRequest;
import cn.aslight.workhub.model.test.TestCaseLinkRow;
import cn.aslight.workhub.model.test.TestCaseReuseResponse;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStep;
import cn.aslight.workhub.model.test.TestCaseUpdateRequest;
import cn.aslight.workhub.model.test.TestModuleEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-05：用例的编号、归属、修改记录、状态流转、挂需求、Excel 导入和按系统复用。 */
class TestCaseServiceTest {
    private static final String LINE = "BL000001";
    private static final String OPERATOR = "tester";

    private final TestCaseMapper cases = mock(TestCaseMapper.class);
    private final TestCaseLinkMapper links = mock(TestCaseLinkMapper.class);
    private final TestCaseHistoryMapper histories = mock(TestCaseHistoryMapper.class);
    private final TestCaseSeqMapper seqs = mock(TestCaseSeqMapper.class);
    private final TestModuleMapper modules = mock(TestModuleMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final DevelopmentAnalysisMapper analyses = mock(DevelopmentAnalysisMapper.class);
    private final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final TestCaseExcelService excel = mock(TestCaseExcelService.class);
    private final TestCaseService service = new TestCaseService(cases, links, histories, seqs, modules, intakes, analyses,
            lines, new ObjectMapper(), permissions, excel);

    @Test
    void createTakesOwnershipFromModuleRenumbersStepsAndRecordsHistory() {
        enableLine();
        when(modules.findById(3L)).thenReturn(module(3L, 1L, "/1/", 2, "对账单", TestModuleEntity.ENABLED));
        when(modules.findById(1L)).thenReturn(module(1L, 0L, "/", 1, "对账单管理", TestModuleEntity.ENABLED));
        AtomicReference<TestCaseEntity> stored = captureInsert();

        TestCaseResponse created = service.create(form("别的系统", 3L, " 通汇并列对账单 ", "高", "API"), OPERATOR);

        assertEquals("saps", stored.get().getSystemName(), "选了模块就按模块的系统，不信任前端传的");
        assertEquals(3L, stored.get().getModuleId());
        assertEquals("通汇并列对账单", stored.get().getTitle());
        assertEquals("P1", stored.get().getPriority(), "「高」映射成 P1");
        assertEquals("API", stored.get().getCaseType());
        assertEquals(TestCaseEntity.DRAFT, stored.get().getStatus());
        assertEquals(TestCaseEntity.SOURCE_MANUAL, stored.get().getSource());
        assertEquals(OPERATOR, stored.get().getOwnerUserName());
        assertEquals("TC" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMM")) + "0001", stored.get().getCaseNo());
        assertEquals("[{\"no\":1,\"action\":\"进入对账单页面\",\"expected\":\"页面打开\"},{\"no\":2,\"action\":\"选渠道通汇\",\"expected\":\"\"}]",
                stored.get().getStepsJson(), "步骤按顺序重新编号，缺的预期补空串");
        assertEquals("saps", created.systemName());
        assertEquals("对账单管理 / 对账单", created.modulePath(), "显示路径是「上级 / 自己」");

        ArgumentCaptor<TestCaseHistoryEntity> history = ArgumentCaptor.forClass(TestCaseHistoryEntity.class);
        verify(histories).insert(history.capture());
        assertEquals(TestCaseHistoryEntity.ACTION_CREATE, history.getValue().getActionType());
        assertEquals(OPERATOR, history.getValue().getOperatorUserName());
    }

    @Test
    void createRejectsBlankStepUnknownPriorityAndDisabledModule() {
        enableLine();
        IllegalArgumentException noSteps = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestCaseForm(LINE, "", null, "标题", null, List.of(), null, null, null, null, null), OPERATOR));
        assertTrue(noSteps.getMessage().contains("至少要有一步"));

        IllegalArgumentException priority = assertThrows(IllegalArgumentException.class,
                () -> service.create(form("", null, "标题", "很高", null), OPERATOR));
        assertTrue(priority.getMessage().contains("优先级"));

        when(modules.findById(3L)).thenReturn(module(3L, 0L, "/", 1, "对账单", TestModuleEntity.DISABLED));
        IllegalArgumentException disabled = assertThrows(IllegalArgumentException.class,
                () -> service.create(form("", 3L, "标题", null, null), OPERATOR));
        assertTrue(disabled.getMessage().contains("已停用"));
        verify(cases, never()).insert(any(TestCaseEntity.class));
    }

    @Test
    void updateWritesOnlyWhenSomethingChangedAndSendsReviewedBackToDraft() {
        enableLine();
        TestCaseEntity existing = stored(7L, 0L, "旧标题", TestCaseEntity.REVIEWED);
        when(cases.findById(7L)).thenReturn(existing);
        when(cases.update(any(TestCaseEntity.class))).thenReturn(1);

        // 内容没变：不写库、不记修改记录
        TestCaseResponse unchanged = service.update(7L, new TestCaseUpdateRequest(0L, form("", null, "旧标题", "P1", "FUNCTION")), OPERATOR);
        assertEquals(0L, unchanged.version());
        verify(cases, never()).update(any(TestCaseEntity.class));
        verify(histories, never()).insert(any(TestCaseHistoryEntity.class));

        // 改了标题：已评审的用例退回草稿，修改记录里有标题和状态两条
        service.update(7L, new TestCaseUpdateRequest(0L, form("", null, "新标题", "P1", "FUNCTION")), OPERATOR);

        ArgumentCaptor<TestCaseEntity> updated = ArgumentCaptor.forClass(TestCaseEntity.class);
        verify(cases).update(updated.capture());
        assertEquals("新标题", updated.getValue().getTitle());
        assertEquals(TestCaseEntity.DRAFT, updated.getValue().getStatus(), "已评审的用例改了内容就退回草稿");
        assertEquals(0L, updated.getValue().getVersion(), "带的是页面读到的版本，由 SQL 判断有没有被人改过");
        assertEquals("TC2026120007", updated.getValue().getCaseNo(), "编号不变");
        ArgumentCaptor<TestCaseHistoryEntity> history = ArgumentCaptor.forClass(TestCaseHistoryEntity.class);
        verify(histories).insert(history.capture());
        assertTrue(history.getValue().getChangeSummary().contains("标题") && history.getValue().getChangeSummary().contains("状态"));
    }

    @Test
    void updateRejectsStaleVersionAndDeprecatedCase() {
        enableLine();
        TestCaseEntity existing = stored(7L, 3L, "标题", TestCaseEntity.DRAFT);
        when(cases.findById(7L)).thenReturn(existing);
        when(cases.update(any(TestCaseEntity.class))).thenReturn(0);

        IllegalArgumentException stale = assertThrows(IllegalArgumentException.class,
                () -> service.update(7L, new TestCaseUpdateRequest(3L, form("", null, "新标题", "P1", "FUNCTION")), OPERATOR));
        assertTrue(stale.getMessage().contains("刚被别人改过"));

        existing.setStatus(TestCaseEntity.DEPRECATED);
        IllegalArgumentException deprecated = assertThrows(IllegalArgumentException.class,
                () -> service.update(7L, new TestCaseUpdateRequest(3L, form("", null, "再改一次", "P1", "FUNCTION")), OPERATOR));
        assertTrue(deprecated.getMessage().contains("已废弃"));
    }

    @Test
    void statusFollowsTransitions() {
        when(cases.findById(7L)).thenReturn(stored(7L, 0L, "标题", TestCaseEntity.DRAFT));

        IllegalArgumentException jump = assertThrows(IllegalArgumentException.class,
                () -> service.changeStatus(7L, "REVIEWED", 0L, OPERATOR));
        assertTrue(jump.getMessage().contains("不能从「草稿」直接变成「已评审」"));

        when(cases.updateStatus(7L, TestCaseEntity.IN_REVIEW, OPERATOR, 0L)).thenReturn(1);
        service.changeStatus(7L, "IN_REVIEW", 0L, OPERATOR);
        verify(cases).updateStatus(7L, TestCaseEntity.IN_REVIEW, OPERATOR, 0L);
        verify(cases, times(1)).updateStatus(anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    void linkRejectsDuplicateAndBatchSkipsAlreadyLinked() {
        when(cases.findById(7L)).thenReturn(stored(7L, 0L, "标题", TestCaseEntity.DRAFT));
        when(cases.findById(8L)).thenReturn(stored(8L, 0L, "另一条", TestCaseEntity.DRAFT));
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
        when(links.find(7L, 303L)).thenReturn(new TestCaseLinkRow());

        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> service.link(7L, new TestCaseLinkRequest(303L, "REUSE"), OPERATOR));
        assertTrue(duplicate.getMessage().contains("已经挂在这个需求上"));

        when(links.findLinkedCaseIds(303L, List.of(7L, 8L))).thenReturn(List.of(7L));
        int linked = service.linkBatch(new TestCaseBatchLinkRequest(303L, List.of(7L, 8L), "REUSE"), OPERATOR);

        assertEquals(1, linked, "已经挂过的 7 跳过，只新挂 8");
        ArgumentCaptor<TestCaseLinkRow> row = ArgumentCaptor.forClass(TestCaseLinkRow.class);
        verify(links).insert(row.capture());
        assertEquals(8L, row.getValue().getCaseId());
        assertEquals("REUSE", row.getValue().getLinkType());
    }

    @Test
    void importKeepsGoodRowsAndReportsBadOnesWithRowNumbers() throws Exception {
        enableLine();
        captureInsert();
        Map<String, String> good = Map.of("用例标题", "通汇并列对账单", "操作步骤", "1. 进入对账单页面\n2. 选渠道", "预期结果", "并列显示",
                "优先级", "低", "测试类型", "集成测试");
        Map<String, String> bad = Map.of("用例标题", "没有步骤", "操作步骤", "", "预期结果", "x");
        when(excel.read(any())).thenReturn(List.of(
                new TestCaseExcelService.ImportRow(2, good), new TestCaseExcelService.ImportRow(3, bad)));

        TestCaseImportResult result = service.importExcel(new ByteArrayInputStream(new byte[0]), LINE, "saps", null, OPERATOR);

        assertEquals(1, result.successCount());
        assertEquals(1, result.failureCount());
        assertEquals(3, result.failures().get(0).row(), "失败原因带着 Excel 里的行号");
        assertTrue(result.failures().get(0).reason().contains("至少要有一步"));
        ArgumentCaptor<TestCaseEntity> inserted = ArgumentCaptor.forClass(TestCaseEntity.class);
        verify(cases).insert(inserted.capture());
        assertEquals("P3", inserted.getValue().getPriority(), "「低」映射成 P3");
        assertEquals("FUNCTION", inserted.getValue().getCaseType(), "集成测试归到功能");
        assertEquals(TestCaseEntity.SOURCE_IMPORT, inserted.getValue().getSource());
        assertEquals("saps", inserted.getValue().getSystemName());
        List<TestCaseStep> steps = new ObjectMapper().readValue(inserted.getValue().getStepsJson(), new TypeReference<>() {
        });
        assertEquals(List.of("进入对账单页面", "选渠道"), steps.stream().map(TestCaseStep::action).toList(), "两行文字变成两步");
    }

    @Test
    void reuseCandidatesAggregatePerInvolvedSystemWithoutDescendants() {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setBusinessLineCode(LINE);
        when(intakes.findById(303L)).thenReturn(intake);
        DevelopmentAnalysisEntity analysis = new DevelopmentAnalysisEntity();
        analysis.setDraftJson("{\"workItems\":[{\"title\":\"t\",\"systemTags\":[\"saps\",\"xxt\"]}]}");
        when(analyses.findLatestByIntakeId(303L)).thenReturn(analysis);
        when(modules.findByOwner(LINE, "saps")).thenReturn(List.of(
                module(1L, 0L, "/", 1, "对账单管理", TestModuleEntity.ENABLED),
                module(2L, 1L, "/1/", 2, "对账单", TestModuleEntity.ENABLED),
                module(3L, 0L, "/", 1, "已停用", TestModuleEntity.DISABLED)));
        when(cases.countActiveByModuleIds(List.of(1L, 2L))).thenReturn(List.of(idCount(1L, 4L), idCount(2L, 10L)));
        when(cases.countRegressionByModuleIds(List.of(1L, 2L))).thenReturn(List.of(idCount(2L, 6L)));
        when(cases.countActiveAtSystemLevel(LINE, "saps")).thenReturn(3L);
        when(cases.countActiveAtSystemLevel(LINE, "")).thenReturn(2L);

        TestCaseReuseResponse result = service.reuseCandidates(303L);

        assertEquals(2L, result.businessLineLevelCount(), "业务线级的用例单独算");
        assertEquals(List.of("saps", "xxt"), result.systems().stream().map(TestCaseReuseResponse.SystemCandidates::systemName).toList());
        TestCaseReuseResponse.SystemCandidates saps = result.systems().get(0);
        assertEquals(3L, saps.systemLevelCount());
        assertEquals(List.of("对账单管理", "对账单"), saps.modules().stream().map(TestCaseReuseResponse.ModuleCandidates::moduleName).toList(),
                "停用的模块不出现");
        TestCaseReuseResponse.ModuleCandidates bill = saps.modules().get(1);
        assertEquals("对账单管理 / 对账单", bill.path());
        assertEquals(10L, bill.total(), "只算直接挂在模块下的，不含下级");
        assertEquals(6L, bill.regression());
        assertEquals(4L, saps.modules().get(0).total());
        assertEquals(0L, saps.modules().get(0).regression());
        assertTrue(result.systems().get(1).modules().isEmpty());
    }

    private void enableLine() {
        BusinessLineEntity line = new BusinessLineEntity();
        line.setEnabled(Boolean.TRUE);
        when(lines.findByCode(LINE)).thenReturn(line);
    }

    /** 插入时发编号，并让之后的查询能读到这条用例。 */
    private AtomicReference<TestCaseEntity> captureInsert() {
        AtomicReference<TestCaseEntity> stored = new AtomicReference<>();
        doAnswer(invocation -> {
            TestCaseEntity entity = invocation.getArgument(0);
            entity.setId(7L);
            stored.set(entity);
            return 1;
        }).when(cases).insert(any(TestCaseEntity.class));
        when(cases.findById(7L)).thenAnswer(invocation -> stored.get());
        return stored;
    }

    private static TestCaseForm form(String system, Long moduleId, String title, String priority, String type) {
        return new TestCaseForm(LINE, system, moduleId, title, "已有出账记录",
                List.of(new TestCaseStep(5, "进入对账单页面", "页面打开"), new TestCaseStep(9, "选渠道通汇", null)),
                "并列显示", null, priority, type, null);
    }

    /** 和 {@link #form} 的内容完全一致的一条存量用例。 */
    private static TestCaseEntity stored(Long id, Long version, String title, String status) {
        TestCaseEntity entity = new TestCaseEntity();
        entity.setId(id);
        entity.setCaseNo("TC202612000" + id);
        entity.setBusinessLineCode(LINE);
        entity.setSystemName("");
        entity.setModuleId(0L);
        entity.setTitle(title);
        entity.setPreconditions("已有出账记录");
        entity.setStepsJson("[{\"no\":1,\"action\":\"进入对账单页面\",\"expected\":\"页面打开\"},{\"no\":2,\"action\":\"选渠道通汇\",\"expected\":\"\"}]");
        entity.setExpectedResult("并列显示");
        entity.setPriority("P1");
        entity.setCaseType("FUNCTION");
        entity.setStatus(status);
        entity.setSource(TestCaseEntity.SOURCE_MANUAL);
        entity.setOwnerUserName(OPERATOR);
        entity.setVersion(version);
        return entity;
    }

    private static TestModuleEntity module(Long id, Long parentId, String path, int depth, String name, String status) {
        TestModuleEntity entity = new TestModuleEntity();
        entity.setId(id);
        entity.setBusinessLineCode(LINE);
        entity.setSystemName("saps");
        entity.setParentId(parentId);
        entity.setPath(path);
        entity.setDepth(depth);
        entity.setModuleName(name);
        entity.setStatus(status);
        return entity;
    }

    private static IdCount idCount(Long id, Long total) {
        IdCount count = new IdCount();
        count.setId(id);
        count.setTotal(total);
        return count;
    }
}
