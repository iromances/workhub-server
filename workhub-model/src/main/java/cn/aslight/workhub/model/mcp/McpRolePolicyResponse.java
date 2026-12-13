package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 角色 MCP 授权策略响应。
 */
public record McpRolePolicyResponse(
        Long roleId,
        String roleCode,
        String roleName,
        boolean roleEnabled,
        boolean enabled,
        List<String> capabilityGroups,
        List<String> allowedToolsOverride,
        List<String> deniedTools,
        String businessLineScope,
        List<String> businessLineCodes,
        boolean allowProdEnv,
        boolean allowWriteTools,
        List<String> clientTiers,
        String remark,
        String updatedBy,
        LocalDateTime updatedAt
) {
}
