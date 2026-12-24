package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 需求单的一轮审批（REQ-d4ba7da5，Design 3.5）。
 *
 * @param roundNo 第几轮，从 1 开始
 * @param flowId 这一轮用的流程版本
 * @param status APPROVING 审批中、APPROVED 已通过、REJECTED 已驳回、WITHDRAWN 已撤回
 * @param currentNodeSeq 这一轮审批到第几个节点；不在审批中时为空
 * @param nodes 这一轮的节点快照，按顺序
 * @param decisions 这一轮的处理记录（提交、同意、驳回、撤回），按时间顺序
 */
public record IntakeRequestRoundResponse(Integer roundNo,
                                         Long flowId,
                                         String status,
                                         Integer currentNodeSeq,
                                         LocalDateTime submittedAt,
                                         LocalDateTime finishedAt,
                                         List<IntakeRequestNodeResponse> nodes,
                                         List<IntakeRequestDecisionResponse> decisions) {
}
