package cn.aslight.workhub.model.intake;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 立项审批通过后自动收录的入参（REQ-d4ba7da5）：需求单上已经校验过的内容，由需求单服务组装。
 * 预估工时只进正文和结构化字段，不写进需求的过程信息——那里是评估后的正式数字。
 */
public record IntakeRequestSource(Long requestId,
                                  String requestNo,
                                  String requirementType,
                                  String title,
                                  String summary,
                                  String subsidiary,
                                  String businessLineCode,
                                  String devOwnerUserName,
                                  String qualityOwnerUserName,
                                  LocalDate expectedDate,
                                  String estimatedEffort,
                                  Boolean etcBusiness,
                                  String remark,
                                  String applicantUserName,
                                  String applicantDisplayName,
                                  LocalDateTime submittedAt) {
}
