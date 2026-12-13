package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpToolMetadata;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * MCP 运行时鉴权服务：按调用者角色聚合权限裁剪工具清单、复核业务线与生产环境数据隔离。
 */
@Service
public class McpAuthorizationService {

    private final McpGovernanceConfigService governanceConfigService;
    private final McpRolePolicyService rolePolicyService;
    private final McpCapabilityCatalog capabilityCatalog;

    @Autowired
    public McpAuthorizationService(McpGovernanceConfigService governanceConfigService,
                                   McpRolePolicyService rolePolicyService,
                                   McpCapabilityCatalog capabilityCatalog) {
        this.governanceConfigService = governanceConfigService;
        this.rolePolicyService = rolePolicyService;
        this.capabilityCatalog = capabilityCatalog;
    }

    public McpRolePolicyService.EffectiveRoleGrant grantFor(McpCallerContext caller) {
        if (caller == null || !caller.isExternal()) {
            return null;
        }
        return rolePolicyService.evaluateForUser(caller.userId(), caller.userName(), caller.clientTier());
    }

    public boolean isToolVisible(McpCallerContext caller, String toolName) {
        if (caller == null || !caller.isExternal()) {
            return true;
        }
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())) {
            return false;
        }
        McpRolePolicyService.EffectiveRoleGrant grant = grantFor(caller);
        return grant != null && grant.authorized() && grant.allowedTools().contains(toolName);
    }

    /**
     * 执行 tools/call 前的完整权限校验，并解析本次调用涉及的业务线与环境信息。
     */
    public AuthorizedScope authorizeToolCall(McpCallerContext caller,
                                             String toolName,
                                             JsonNode arguments,
                                             McpResourceCatalog catalog) {
        McpToolMetadata meta = capabilityCatalog.resolveOrDefault(toolName);
        if (caller == null || !caller.isExternal()) {
            return resolveScope(toolName, arguments, catalog, meta);
        }
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())) {
            throw new AccessDeniedException("外部 MCP 开放总开关已关闭，禁止外部 AI 调用");
        }
        if (meta.internalAgentOnly()) {
            throw new AccessDeniedException("工具 " + toolName + " 仅限 WorkHub 数字员工内部调用");
        }
        if (meta.writeOperation() && !Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalWriteEnabled())) {
            throw new AccessDeniedException("当前已关闭外部 AI 写操作能力，禁止调用 " + toolName);
        }
        McpRolePolicyService.EffectiveRoleGrant grant = grantFor(caller);
        if (grant == null || !grant.authorized() || !grant.allowedTools().contains(toolName)) {
            throw new AccessDeniedException("当前账号所属角色未获授 MCP 工具权限: " + toolName);
        }

        AuthorizedScope scope = resolveScope(toolName, arguments, catalog, meta);
        enforceDataScope(grant, toolName, arguments, catalog, scope);
        return scope;
    }

    /**
     * 为外部调用者过滤 list_mcp_targets 目录，确保不可见业务线与未授权生产资源不暴露。
     */
    public McpResourceCatalog filterCatalogForCaller(McpCallerContext caller, McpResourceCatalog fullCatalog) {
        if (caller == null || !caller.isExternal() || fullCatalog == null) {
            return fullCatalog;
        }
        McpRolePolicyService.EffectiveRoleGrant grant = grantFor(caller);
        if (grant == null || !grant.authorized()) {
            return new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
        }
        List<McpResourceCatalog.BusinessLine> lines = fullCatalog.businessLines().stream()
                .filter(line -> grant.allowsBusinessLine(line.code()))
                .toList();
        List<McpResourceCatalog.Environment> envs = fullCatalog.environments().stream()
                .filter(env -> grant.allowsEnvironment(env.code()))
                .toList();
        List<McpResourceCatalog.DatabaseTarget> dbs = fullCatalog.databaseTargets().stream()
                .filter(db -> allowsTarget(grant, db.publicResource(), db.businessLineCodes(), db.environmentCode()))
                .toList();
        List<McpResourceCatalog.ServerTarget> servers = fullCatalog.serverTargets().stream()
                .filter(server -> allowsTarget(grant, server.publicResource(), server.businessLineCodes(), server.environmentCode()))
                .toList();
        return new McpResourceCatalog(lines, envs, dbs, servers, fullCatalog.knowledge(), fullCatalog.gitlab());
    }

    private void enforceDataScope(McpRolePolicyService.EffectiveRoleGrant grant,
                                  String toolName,
                                  JsonNode arguments,
                                  McpResourceCatalog catalog,
                                  AuthorizedScope scope) {
        if (!grant.allowsEnvironment(scope.environmentCode())) {
            throw new AccessDeniedException("当前角色未获授生产环境访问权限（环境: " + scope.environmentCode() + "）");
        }
        if (catalog == null) {
            return;
        }
        String targetKey = textArg(arguments, "targetKey");
        if (StringUtils.hasText(targetKey)) {
            McpResourceCatalog.DatabaseTarget db = catalog.databaseTargets().stream()
                    .filter(item -> item.key().equals(targetKey))
                    .findFirst()
                    .orElse(null);
            if (db != null) {
                if (!allowsTarget(grant, db.publicResource(), db.businessLineCodes(), db.environmentCode())) {
                    throw new AccessDeniedException("当前角色无权访问数据库目标: " + targetKey);
                }
                return;
            }
            McpResourceCatalog.ServerTarget server = catalog.serverTargets().stream()
                    .filter(item -> item.key().equals(targetKey))
                    .findFirst()
                    .orElse(null);
            if (server != null) {
                if (!allowsTarget(grant, server.publicResource(), server.businessLineCodes(), server.environmentCode())) {
                    throw new AccessDeniedException("当前角色无权访问服务器目标: " + targetKey);
                }
                return;
            }
        }
        if (StringUtils.hasText(scope.businessLineCode()) && !grant.allowsBusinessLine(scope.businessLineCode())) {
            throw new AccessDeniedException("当前角色无权访问业务线: " + scope.businessLineCode());
        }
    }

    private boolean allowsTarget(McpRolePolicyService.EffectiveRoleGrant grant,
                                 boolean publicResource,
                                 List<String> targetBusinessLines,
                                 String environment) {
        if (!grant.allowsEnvironment(environment)) {
            return false;
        }
        if (publicResource || grant.allowAllBusinessLines()) {
            return true;
        }
        if (targetBusinessLines == null || targetBusinessLines.isEmpty()) {
            return false;
        }
        for (String code : targetBusinessLines) {
            if (grant.allowsBusinessLine(code)) {
                return true;
            }
        }
        return false;
    }

    private AuthorizedScope resolveScope(String toolName,
                                         JsonNode arguments,
                                         McpResourceCatalog catalog,
                                         McpToolMetadata meta) {
        String businessLineCode = null;
        String environmentCode = null;

        String rawLine = textArg(arguments, "businessLine");
        if (!StringUtils.hasText(rawLine)) {
            rawLine = textArg(arguments, "businessLineCode");
        }
        if (StringUtils.hasText(rawLine) && catalog != null) {
            businessLineCode = resolveBusinessLineCode(catalog, rawLine);
        } else if (StringUtils.hasText(rawLine)) {
            businessLineCode = rawLine.trim().toUpperCase(Locale.ROOT);
        }

        String rawEnv = textArg(arguments, "environment");
        if (!StringUtils.hasText(rawEnv)) {
            rawEnv = textArg(arguments, "environmentCode");
        }
        if (StringUtils.hasText(rawEnv)) {
            environmentCode = rawEnv.trim().toUpperCase(Locale.ROOT);
        }

        String targetKey = textArg(arguments, "targetKey");
        if (StringUtils.hasText(targetKey) && catalog != null) {
            McpResourceCatalog.DatabaseTarget db = catalog.databaseTargets().stream()
                    .filter(item -> item.key().equals(targetKey))
                    .findFirst()
                    .orElse(null);
            if (db != null) {
                if (environmentCode == null) {
                    environmentCode = db.environmentCode();
                }
                if (businessLineCode == null && db.businessLineCodes() != null && !db.businessLineCodes().isEmpty()) {
                    businessLineCode = db.businessLineCodes().get(0);
                }
            } else {
                McpResourceCatalog.ServerTarget server = catalog.serverTargets().stream()
                        .filter(item -> item.key().equals(targetKey))
                        .findFirst()
                        .orElse(null);
                if (server != null) {
                    if (environmentCode == null) {
                        environmentCode = server.environmentCode();
                    }
                    if (businessLineCode == null && server.businessLineCodes() != null && !server.businessLineCodes().isEmpty()) {
                        businessLineCode = server.businessLineCodes().get(0);
                    }
                }
            }
        }
        return new AuthorizedScope(meta.capabilityGroup().name(), businessLineCode, environmentCode);
    }

    private String resolveBusinessLineCode(McpResourceCatalog catalog, String input) {
        String normalized = input.trim();
        for (McpResourceCatalog.BusinessLine line : catalog.businessLines()) {
            if (normalized.equalsIgnoreCase(line.code())
                    || normalized.equalsIgnoreCase(line.name())
                    || (line.gitlabGroupName() != null && normalized.equalsIgnoreCase(line.gitlabGroupName()))) {
                return line.code();
            }
        }
        return normalized.toUpperCase(Locale.ROOT);
    }

    private static String textArg(JsonNode arguments, String field) {
        if (arguments == null || !arguments.isObject()) {
            return null;
        }
        JsonNode value = arguments.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text == null || text.isBlank() ? null : text.trim();
    }

    public record AuthorizedScope(
            String capabilityGroup,
            String businessLineCode,
            String environmentCode
    ) {
    }
}
