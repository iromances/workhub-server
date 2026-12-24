package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/**
 * 需求单的一条处理记录（REQ-d4ba7da5）。
 *
 * @param nodeSeq 在哪个节点处理的；提交、重新提交、撤回是 null
 * @param nodeName 节点名；提交、重新提交、撤回是 null
 * @param action SUBMIT 提交、RESUBMIT 重新提交、APPROVE 同意、REJECT 驳回、WITHDRAW 撤回
 * @param opinion 意见；驳回时一定有
 */
public record IntakeRequestDecisionResponse(Long id,
                                            Integer nodeSeq,
                                            String nodeName,
                                            String userName,
                                            String displayName,
                                            String action,
                                            String opinion,
                                            LocalDateTime createdAt) {
}
