package cn.aslight.workhub.model.intake;

/**
 * 提出人在需求单里看到的研发进度（REQ-d4ba7da5，Design 3.2）。审批通过并生成需求后才有。
 * 各字段取自关联需求的过程信息，口径与需求列表相同；没有的为空。
 */
public record IntakeRequestProgress(String demandStatus,
                                    String requirementType,
                                    String requirementName,
                                    String developmentOwnerUserName,
                                    String developmentOwnerName,
                                    String testOwnerUserName,
                                    String testOwnerName,
                                    String totalEstimatedEffort,
                                    String actualEffort,
                                    String developmentStartedDate,
                                    String actualCompletedTime,
                                    String releasedTime) {
}
