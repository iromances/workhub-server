package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 一轮审批里的一个节点（REQ-d4ba7da5）。
 *
 * @param seq 顺序，从 1 开始
 * @param approveMode OR 或签、AND 会签
 * @param approverSource FIXED 固定成员、DEV_OWNER 这张单的开发负责人
 * @param status WAITING 未轮到、APPROVING 审批中、APPROVED 已通过、REJECTED 已驳回、CANCELLED 已取消
 * @param approvers 这个节点的审批人快照；DEV_OWNER 节点就是提交时填的开发负责人
 */
public record IntakeRequestNodeResponse(Integer seq,
                                        String name,
                                        String approveMode,
                                        String approverSource,
                                        String status,
                                        LocalDateTime startedAt,
                                        LocalDateTime finishedAt,
                                        List<IntakeUserRef> approvers) {
}
