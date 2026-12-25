package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用例详情（REQ-e28a2785）。{@code modulePath} 是「模块 / 子模块」这样的显示路径，模块级才有值。
 */
public record TestCaseResponse(Long id,
                               String caseNo,
                               String businessLineCode,
                               String systemName,
                               Long moduleId,
                               String modulePath,
                               String title,
                               String preconditions,
                               List<TestCaseStep> steps,
                               String expectedResult,
                               String dataRequirements,
                               String priority,
                               String caseType,
                               String status,
                               String source,
                               String origin,
                               String ownerUserName,
                               List<TestCaseResponse.LinkedIntake> linkedIntakes,
                               Long version,
                               String createdBy,
                               LocalDateTime createdAt,
                               String updatedBy,
                               LocalDateTime updatedAt) {

    /** 用例挂着的需求。{@code title} 只有详情里带，列表里为空。 */
    public record LinkedIntake(Long intakeId, String linkType, String title) {
    }

    public TestCaseResponse {
        steps = steps == null ? List.of() : List.copyOf(steps);
        linkedIntakes = linkedIntakes == null ? List.of() : List.copyOf(linkedIntakes);
    }
}
