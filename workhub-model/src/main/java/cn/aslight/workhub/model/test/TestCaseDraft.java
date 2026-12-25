package cn.aslight.workhub.model.test;

import java.util.List;

/**
 * 建用例的内部数据（REQ-e28a2785）：Excel 导入、TestHub 桥接、AI 生成确认都走它，
 * 所以带着来源、原始编号和初始状态。字段不做表单校验，由用例服务统一规范化。
 */
public record TestCaseDraft(String businessLineCode,
                             String systemName,
                             Long moduleId,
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
                             String ownerUserName) {
}
