package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseLinkMapper;
import cn.aslight.workhub.dao.test.TestPointMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseLinkRow;
import cn.aslight.workhub.model.test.TestOverviewResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 需求「测试」页签的汇总（REQ-e28a2785 T-02）。只读：把需求上的测试字段、涉及的系统、测试点覆盖和挂着的用例数一次取齐。
 */
@Service
public class TestOverviewService {
    private final IntakeMapper intakes;
    private final DevelopmentAnalysisMapper analyses;
    private final TestCaseLinkMapper links;
    private final TestPointService points;
    private final ObjectMapper objectMapper;

    public TestOverviewService(IntakeMapper intakes, DevelopmentAnalysisMapper analyses, TestCaseLinkMapper links,
                               TestPointService points, ObjectMapper objectMapper) {
        this.intakes = intakes;
        this.analyses = analyses;
        this.links = links;
        this.points = points;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public TestOverviewResponse overview(Long intakeId) {
        TestIntakeContext.Snapshot snapshot = TestIntakeContext.load(intakes, analyses, objectMapper, intakeId);
        IntakeRecordEntity intake = snapshot.intake();
        long newCases = 0;
        long reused = 0;
        for (TestCaseLinkRow row : links.findByIntakeId(intakeId)) {
            if (TestCaseEntity.LINK_REUSE.equals(row.getLinkType())) {
                reused++;
            } else {
                newCases++;
            }
        }
        return new TestOverviewResponse(intakeId, intake.getRequirementName(), intake.getRequirementType(),
                intake.getBusinessLineCode(), intake.getDemandStatus(), intake.getTestOwnerUserName(),
                intake.getPlannedTestingStartDate(), intake.getTestingStartedDate(), intake.getActualTestingCompletedDate(),
                intake.getTestingEstimatedEffort(), intake.getActualTestingEffort(), snapshot.involvedSystems(),
                points.coverage(intakeId), newCases, reused);
    }
}
