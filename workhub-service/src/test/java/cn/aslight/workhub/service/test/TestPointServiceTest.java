package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestPointMapper;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestPointCreateRequest;
import cn.aslight.workhub.model.test.TestPointEntity;
import cn.aslight.workhub.model.test.TestPointResponse;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-07：测试点的覆盖口径、新增校验、批量确认和 AI 生成的批量落库。 */
class TestPointServiceTest {
    private final TestPointMapper points = mock(TestPointMapper.class);
    private final TestCaseMapper cases = mock(TestCaseMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final IntakeHistoryMapper histories = mock(IntakeHistoryMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final TestPointService service = new TestPointService(points, cases, intakes, histories, permissions);

    @Test
    void coverageCountsConfirmedPointsThatHaveCases() {
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
        when(points.countByStatus(303L)).thenReturn(List.of(
                status(TestPointEntity.PENDING, 2L), status(TestPointEntity.CONFIRMED, 5L), status(TestPointEntity.IGNORED, 1L)));
        when(points.countCovered(303L)).thenReturn(2L);

        TestPointResponse.Coverage coverage = service.coverage(303L);

        assertEquals(2L, coverage.pending());
        assertEquals(5L, coverage.confirmed());
        assertEquals(1L, coverage.ignored());
        assertEquals(2L, coverage.covered());
        assertEquals(40.0, coverage.coverageRate());

        // 没有已确认的测试点：覆盖率是空值，不是 0
        when(points.countByStatus(303L)).thenReturn(List.of(status(TestPointEntity.PENDING, 3L)));
        assertNull(service.coverage(303L).coverageRate());
    }

    @Test
    void createValidatesEnumAndAppendsAfterExistingPoints() {
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
        when(points.maxSortOrder(303L)).thenReturn(7);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.create(303L, new TestPointCreateRequest("标题", null, null, null, "奇怪的场景", null), "tester"));
        assertTrue(ex.getMessage().contains("场景类型"));

        ArgumentCaptor<TestPointEntity> inserted = ArgumentCaptor.forClass(TestPointEntity.class);
        service.create(303L, new TestPointCreateRequest(" 通汇并列对账单 ", " 出账 ", "对账单", "需求 3.2", "ABNORMAL", null), "tester");
        verify(points).insert(inserted.capture());
        assertEquals("通汇并列对账单", inserted.getValue().getTitle());
        assertEquals("对账单", inserted.getValue().getModuleName());
        assertEquals("ABNORMAL", inserted.getValue().getSceneType());
        assertEquals(TestPointEntity.RISK_UNKNOWN, inserted.getValue().getRiskLevel(), "风险等级留空取「未知」");
        assertEquals(TestPointEntity.PENDING, inserted.getValue().getStatus());
        assertEquals(TestPointEntity.SOURCE_MANUAL, inserted.getValue().getSource());
        assertEquals(8, inserted.getValue().getSortOrder(), "排在已有的最后一条之后");

        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(histories).insert(history.capture());
        assertEquals("TEST_POINT", history.getValue().getActionType());
        assertTrue(history.getValue().getActionSummary().contains("通汇并列对账单"));
        assertEquals("tester", history.getValue().getOperatorUserName());
    }

    @Test
    void changeStatusOnlyTouchesPointsOfThisIntakeAndRecordsHistoryOnce() {
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
        when(points.updateStatus(1L, 303L, "CONFIRMED")).thenReturn(1);
        when(points.updateStatus(2L, 303L, "CONFIRMED")).thenReturn(0);

        int changed = service.changeStatus(303L, List.of(1L, 2L, 1L), "CONFIRMED", "tester", "确认测试点 1 条");

        assertEquals(1, changed);
        // 重复的编号只处理一次：三条里只有 1 和 2 两个不同的编号
        verify(points, times(2)).updateStatus(anyLong(), eq(303L), eq("CONFIRMED"));
        verify(histories, times(1)).insert(any(IntakeHistoryEntity.class));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.changeStatus(303L, List.of(1L), "DONE", "tester", "x"));
        assertTrue(ex.getMessage().contains("测试点状态"));
    }

    @Test
    void createDraftsSkipsBlankTitlesDefaultsUnknownEnumsAndLandsConfirmed() {
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
        when(points.maxSortOrder(303L)).thenReturn(0);

        int inserted = service.createDrafts(303L, java.util.Arrays.asList(
                new TestPointResponse.Draft("验证通汇渠道生成并列对账单", "出账后两列并列", "对账单", "需求 3.2", "NORMAL", "HIGH", "AI", "task-9:0"),
                new TestPointResponse.Draft("验证金额边界", null, null, null, "未知场景", null, null, null),
                new TestPointResponse.Draft("  ", null, null, null, null, null, null, null),
                null), "CONFIRMED", "tester", "AI 生成测试点 2 条");

        ArgumentCaptor<TestPointEntity> rows = ArgumentCaptor.forClass(TestPointEntity.class);
        verify(points, times(2)).insert(rows.capture());
        assertEquals(2, inserted, "空标题和空元素跳过");
        assertEquals(TestPointEntity.CONFIRMED, rows.getAllValues().get(0).getStatus(), "AI 生成的确认后直接是已确认");
        assertEquals("AI", rows.getAllValues().get(0).getSource());
        assertEquals(1, rows.getAllValues().get(0).getSortOrder());
        assertEquals(2, rows.getAllValues().get(1).getSortOrder());
        assertEquals(TestPointEntity.SCENE_NORMAL, rows.getAllValues().get(1).getSceneType(), "不认识的场景取默认值");
        assertEquals(TestPointEntity.RISK_UNKNOWN, rows.getAllValues().get(1).getRiskLevel());
        assertEquals(TestPointEntity.SOURCE_AI, rows.getAllValues().get(1).getSource());
        verify(histories).insert(any(IntakeHistoryEntity.class));
    }

    @Test
    void listShowsLinkedCaseAndRejectsUnknownIntake() {
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
        TestPointEntity point = new TestPointEntity();
        point.setId(1L);
        point.setIntakeId(303L);
        point.setTitle("标题");
        point.setStatus(TestPointEntity.CONFIRMED);
        point.setCaseId(77L);
        when(points.findByIntakeId(303L)).thenReturn(List.of(point));
        TestCaseEntity linked = new TestCaseEntity();
        linked.setId(77L);
        linked.setCaseNo("TC2026120007");
        linked.setTitle("用例标题");
        when(cases.findById(77L)).thenReturn(linked);

        List<TestPointResponse> result = service.list(303L);

        assertEquals("TC2026120007", result.get(0).caseNo());
        assertEquals("用例标题", result.get(0).caseTitle());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.list(404L));
        assertTrue(ex.getMessage().contains("需求不存在"));
    }

    private static StatusCount status(String status, long total) {
        StatusCount count = new StatusCount();
        count.setStatus(status);
        count.setTotal(total);
        return count;
    }
}
