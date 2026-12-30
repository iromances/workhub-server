package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 用例修改记录的返回（REQ-e28a2785）。{@code changes} 是字段名到「前值 → 后值」的说明。 */
public record TestCaseHistoryResponse(Long id,
                                      Long caseId,
                                      String actionType,
                                      String changeSummary,
                                      List<TestCaseHistoryResponse.FieldChange> changes,
                                      String operatorUserName,
                                      LocalDateTime createdAt) {

    /** 一个字段的前后值。 */
    public record FieldChange(String field, String label, Object before, Object after) {
    }

    public TestCaseHistoryResponse {
        changes = changes == null ? List.of() : List.copyOf(changes);
    }

    public static TestCaseHistoryResponse of(TestCaseHistoryEntity entity, List<FieldChange> changes) {
        return new TestCaseHistoryResponse(entity.getId(), entity.getCaseId(), entity.getActionType(),
                entity.getChangeSummary(), changes, entity.getOperatorUserName(), entity.getCreatedAt());
    }

    /** 字段的显示名；不在表里的字段原样显示。 */
    public static final Map<String, String> FIELD_LABELS = labels(
            "title", "标题", "preconditions", "前置条件", "steps", "操作步骤", "expectedResult", "整体预期",
            "dataRequirements", "测试数据要求", "priority", "优先级", "caseType", "类型", "status", "状态",
            "ownerUserName", "维护人", "moduleId", "所属模块", "systemName", "所属系统");

    private static Map<String, String> labels(String... pairs) {
        Map<String, String> labels = new java.util.LinkedHashMap<>();
        for (int index = 0; index + 1 < pairs.length; index += 2) {
            labels.put(pairs[index], pairs[index + 1]);
        }
        return Map.copyOf(labels);
    }
}
