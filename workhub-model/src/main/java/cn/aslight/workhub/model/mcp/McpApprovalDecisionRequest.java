package cn.aslight.workhub.model.mcp;

/**
 * 审批同意或拒绝请求。
 */
public record McpApprovalDecisionRequest(
        String comment
) {
}
