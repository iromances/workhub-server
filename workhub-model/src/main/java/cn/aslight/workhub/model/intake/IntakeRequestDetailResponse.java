package cn.aslight.workhub.model.intake;

import cn.aslight.workhub.model.attachment.AttachmentResponse;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 需求单详情（REQ-d4ba7da5，Design 3.2）。前面是与列表相同的字段，后面是详情独有的。
 *
 * @param rounds 全部审批轮次，新的在前；每一轮带节点快照和处理记录
 * @param progress 研发进度：审批通过并生成需求后才有，只读，只含过程信息，不含需求正文和别的附件
 * @param allowedActions 当前登录人现在能做的：WITHDRAW（提出人撤回审批中的单）、RESUBMIT（提出人修改后重新提交已驳回、已撤回的单）、
 *                      APPROVE、REJECT（当前节点审批人）
 */
public record IntakeRequestDetailResponse(Long id,
                                          String requestNo,
                                          String requirementType,
                                          String title,
                                          String summary,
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
                                          String remark,
                                          String applicantUserName,
                                          String applicantName,
                                          String status,
                                          Integer roundCount,
                                          Integer currentNodeSeq,
                                          String currentNodeName,
                                          Long intakeId,
                                          LocalDateTime submittedAt,
                                          LocalDateTime updatedAt,
                                          List<AttachmentResponse> attachments,
                                          List<IntakeRequestRoundResponse> rounds,
                                          IntakeRequestProgress progress,
                                          List<String> allowedActions) {
}
