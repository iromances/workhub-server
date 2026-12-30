package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseLinkMapper;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseLinkRow;
import cn.aslight.workhub.model.test.TestOverviewResponse;
import cn.aslight.workhub.model.test.TestPointResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-02：「测试」页签的汇总把需求上的测试字段、涉及系统、覆盖和用例数一次取齐。 */
class TestOverviewServiceTest {
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final DevelopmentAnalysisMapper analyses = mock(DevelopmentAnalysisMapper.class);
    private final TestCaseLinkMapper links = mock(TestCaseLinkMapper.class);
    private final TestPointService points = mock(TestPointService.class);
    private final TestOverviewService service = new TestOverviewService(intakes, analyses, links, points, new ObjectMapper());

    @Test
    void overviewCollectsTestFieldsSystemsCoverageAndCaseCounts() {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setRequirementName("合作方对账单优化");
        intake.setBusinessLineCode("BL000001");
        intake.setDemandStatus("测试中");
        intake.setTestOwnerUserName("wang");
        intake.setPlannedTestingStartDate(LocalDate.of(2026, 12, 20));
        intake.setTestingStartedDate(LocalDate.of(2026, 12, 22));
        intake.setTestingEstimatedEffort("16");
        when(intakes.findById(303L)).thenReturn(intake);
        DevelopmentAnalysisEntity analysis = new DevelopmentAnalysisEntity();
        analysis.setDraftJson("{\"workItems\":[{\"title\":\"t\",\"systemTags\":[\"saps\",\"xxt\"]}]}");
        when(analyses.findLatestByIntakeId(303L)).thenReturn(analysis);
        when(links.findByIntakeId(303L)).thenReturn(List.of(link(1L, "NEW"), link(2L, "NEW"), link(3L, "REUSE")));
        TestPointResponse.Coverage coverage = new TestPointResponse.Coverage(303L, 0, 4, 1, 3, 75.0);
        when(points.coverage(303L)).thenReturn(coverage);

        TestOverviewResponse overview = service.overview(303L);

        assertEquals("合作方对账单优化", overview.requirementName());
        assertEquals("wang", overview.testOwnerUserName());
        assertEquals(LocalDate.of(2026, 12, 20), overview.plannedTestingStartDate());
        assertEquals(LocalDate.of(2026, 12, 22), overview.testingStartedDate());
        assertNull(overview.actualTestingCompletedDate(), "还没填的实际完成日期是空值");
        assertEquals("16", overview.testingEstimatedEffort());
        assertEquals(List.of("saps", "xxt"), overview.involvedSystems());
        assertSame(coverage, overview.pointCoverage());
        assertEquals(2L, overview.newCaseCount());
        assertEquals(1L, overview.reuseCaseCount());
    }

    @Test
    void overviewRejectsUnknownIntake() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.overview(404L));
        assertTrue(ex.getMessage().contains("需求不存在"));
        verifyNoInteractions(links);
    }

    private static TestCaseLinkRow link(Long caseId, String type) {
        TestCaseLinkRow row = new TestCaseLinkRow();
        row.setCaseId(caseId);
        row.setIntakeId(303L);
        row.setLinkType(type);
        return row;
    }
}
