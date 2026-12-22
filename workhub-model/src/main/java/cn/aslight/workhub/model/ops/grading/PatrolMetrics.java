package cn.aslight.workhub.model.ops.grading;

/** 可见范围内按业务线、环境、最近一次判级规则版本聚合。耗时仅统计已成功投递的记录。 */
public record PatrolMetrics(String businessLineCode, String environmentCode, String ruleVersion, long active,
                            long pending, long responseOverdue, long missedStarts, long undelivered,
                            long unknownReceipts, long drift, long returned, long recurrences, Double firstAlertSeconds) {}
