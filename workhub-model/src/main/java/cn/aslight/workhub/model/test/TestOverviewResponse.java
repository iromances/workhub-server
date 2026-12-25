package cn.aslight.workhub.model.test;

import java.time.LocalDate;
import java.util.List;

/**
 * 需求「测试」页签的汇总（REQ-e28a2785，AC-02）：需求上的测试字段、涉及的系统、测试点覆盖、挂着的用例数。
 *
 * <p>提测审核结论和测试发版记录由页面用已有的接口取，这里不重复。</p>
 */
public record TestOverviewResponse(Long intakeId,
                                   String requirementName,
                                   String requirementType,
                                   String businessLineCode,
                                   String demandStatus,
                                   String testOwnerUserName,
                                   LocalDate plannedTestingStartDate,
                                   LocalDate testingStartedDate,
                                   LocalDate actualTestingCompletedDate,
                                   String testingEstimatedEffort,
                                   String actualTestingEffort,
                                   List<String> involvedSystems,
                                   TestPointResponse.Coverage pointCoverage,
                                   long newCaseCount,
                                   long reuseCaseCount) {

    public TestOverviewResponse {
        involvedSystems = involvedSystems == null ? List.of() : List.copyOf(involvedSystems);
    }
}
