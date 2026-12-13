package cn.aslight.workhub.model.mcp;

/**
 * 新增或更新硬性风控规则请求。
 */
public record McpRiskRuleSaveRequest(
        String ruleCode,
        String ruleName,
        Boolean enabled,
        Integer priority,
        String toolPattern,
        String environmentPattern,
        String clientTier,
        String argumentRegex,
        String action,
        String approvalMode,
        String reasonTemplate
) {
}
