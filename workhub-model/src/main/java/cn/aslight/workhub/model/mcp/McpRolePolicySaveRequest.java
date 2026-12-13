package cn.aslight.workhub.model.mcp;

import java.util.List;

/**
 * 保存角色 MCP 授权策略请求。
 */
public record McpRolePolicySaveRequest(
        Boolean enabled,
        List<String> capabilityGroups,
        List<String> allowedToolsOverride,
        List<String> deniedTools,
        String businessLineScope,
        List<String> businessLineCodes,
        Boolean allowProdEnv,
        Boolean allowWriteTools,
        List<String> clientTiers,
        String remark
) {
}
