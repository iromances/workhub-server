package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * 硬性风控规则响应。
 */
public record McpRiskRuleResponse(
        Long id,
        String ruleCode,
        String ruleName,
        boolean enabled,
        int priority,
        String toolPattern,
        String environmentPattern,
        String clientTier,
        String argumentRegex,
        String action,
        String approvalMode,
        String reasonTemplate,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
