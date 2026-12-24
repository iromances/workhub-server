package cn.aslight.workhub.model.intake;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 需求单列表的一行（REQ-d4ba7da5）。三个范围（我提的、待我审批、我已处理的）共用。
 *
 * @param status APPROVING 审批中、APPROVED 已通过、REJECTED 已驳回、WITHDRAWN 已撤回
 * @param roundCount 当前是第几轮
 * @param currentNodeSeq 当前审批到第几个节点；不在审批中时为空
 * @param intakeId 审批通过后生成的需求 ID
 */
public record IntakeRequestSummaryResponse(Long id,
                                           String requestNo,
                                           String requirementType,
                                           String title,
                                           String subsidiary,
                                           String businessLineCode,
                                           String businessLineName,
                                           String devOwnerUserName,
                                           String devOwnerName,
                                           String qualityOwnerUserName,
                                           String qualityOwnerName,
                                           LocalDate expectedDate,
                                           String estimatedEffort,
                                           Boolean etcBusiness,
                                           String applicantUserName,
                                           String applicantName,
                                           String status,
                                           Integer roundCount,
                                           Integer currentNodeSeq,
                                           String currentNodeName,
                                           Long intakeId,
                                           LocalDateTime submittedAt,
                                           LocalDateTime updatedAt) {
}
