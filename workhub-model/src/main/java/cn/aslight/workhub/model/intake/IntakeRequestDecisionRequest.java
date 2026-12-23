package cn.aslight.workhub.model.intake;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 审批人对当前节点的处理（REQ-d4ba7da5）。驳回时意见必填，由服务校验。 */
public record IntakeRequestDecisionRequest(
        @NotBlank(message = "请选择处理动作")
        @Pattern(regexp = "APPROVE|REJECT", message = "处理动作只支持同意或驳回")
        String action,
        @Size(max = 1000, message = "意见最长 1000 个字符")
        String opinion) {
}
