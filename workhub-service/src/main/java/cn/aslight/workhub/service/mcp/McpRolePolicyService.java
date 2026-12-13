package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpRolePolicyMapper;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserRoleMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpRolePolicyEntity;
import cn.aslight.workhub.model.mcp.McpRolePolicyResponse;
import cn.aslight.workhub.model.mcp.McpRolePolicySaveRequest;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.service.system.SystemAuditService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 角色级 MCP 能力授权管理与运行时多角色权限聚合服务。
 */
@Service
public class McpRolePolicyService {

    public static final String SCOPE_MEMBER_ONLY = "MEMBER_ONLY";
    public static final String SCOPE_SPECIFIED = "SPECIFIED";
    public static final String SCOPE_ALL = "ALL";
    private static final Set<String> VALID_SCOPES = Set.of(SCOPE_MEMBER_ONLY, SCOPE_SPECIFIED, SCOPE_ALL);
    private static final Set<String> VALID_TIERS = Set.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI");
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final McpRolePolicyMapper rolePolicyMapper;
    private final SysRoleMapper sysRoleMapper;
    private final SysUserRoleMapper sysUserRoleMapper;
    private final UserMapper userMapper;
    private final McpCapabilityCatalog capabilityCatalog;
    private final McpGovernanceConfigService governanceConfigService;
    private final SystemAuditService auditService;
    private final ObjectMapper objectMapper;

    @Autowired
    public McpRolePolicyService(McpRolePolicyMapper rolePolicyMapper,
                                SysRoleMapper sysRoleMapper,
                                SysUserRoleMapper sysUserRoleMapper,
                                UserMapper userMapper,
                                McpCapabilityCatalog capabilityCatalog,
                                McpGovernanceConfigService governanceConfigService,
                                @Autowired(required = false) SystemAuditService auditService) {
        this.rolePolicyMapper = rolePolicyMapper;
        this.sysRoleMapper = sysRoleMapper;
        this.sysUserRoleMapper = sysUserRoleMapper;
        this.userMapper = userMapper;
        this.capabilityCatalog = capabilityCatalog;
        this.governanceConfigService = governanceConfigService;
        this.auditService = auditService;
        this.objectMapper = new ObjectMapper();
    }

    public List<McpRolePolicyResponse> listAllRolePolicies() {
        List<SysRoleEntity> roles = sysRoleMapper.findAll(null, null);
        Map<Long, McpRolePolicyEntity> policyByRoleId = new LinkedHashMap<>();
        for (McpRolePolicyEntity entity : rolePolicyMapper.findAll()) {
            policyByRoleId.put(entity.getRoleId(), entity);
        }
        List<McpRolePolicyResponse> responses = new ArrayList<>();
        for (SysRoleEntity role : roles) {
            responses.add(toResponse(role, policyByRoleId.get(role.getId())));
        }
        return responses;
    }

    public McpRolePolicyResponse getRolePolicy(Long roleId) {
        SysRoleEntity role = requireRole(roleId);
        return toResponse(role, rolePolicyMapper.findByRoleId(roleId));
    }

    @Transactional
    public McpRolePolicyResponse saveRolePolicy(Long roleId, McpRolePolicySaveRequest request, String operator, String ip) {
        SysRoleEntity role = requireRole(roleId);
        if (request == null) {
            throw new IllegalArgumentException("角色 MCP 授权配置不能为空");
        }
        List<String> groups = normalizeGroups(request.capabilityGroups());
        List<String> allowedOverride = normalizeStrings(request.allowedToolsOverride());
        List<String> deniedTools = normalizeStrings(request.deniedTools());
        String scope = normalizeScope(request.businessLineScope());
        List<String> businessLines = normalizeUpperStrings(request.businessLineCodes());
        if (SCOPE_SPECIFIED.equals(scope) && businessLines.isEmpty() && Boolean.TRUE.equals(request.enabled())) {
            throw new IllegalArgumentException("业务线范围为「指定业务线」时，请至少选择一条业务线");
        }
        List<String> tiers = normalizeTiers(request.clientTiers());

        McpRolePolicyEntity existing = rolePolicyMapper.findByRoleId(roleId);
        McpRolePolicyEntity entity = existing == null ? new McpRolePolicyEntity() : existing;
        entity.setRoleId(roleId);
        entity.setEnabled(Boolean.TRUE.equals(request.enabled()));
        entity.setCapabilityGroupsJson(writeList(groups));
        entity.setAllowedToolsOverrideJson(writeList(allowedOverride));
        entity.setDeniedToolsJson(writeList(deniedTools));
        entity.setBusinessLineScope(scope);
        entity.setBusinessLineCodesJson(writeList(businessLines));
        entity.setAllowProdEnv(Boolean.TRUE.equals(request.allowProdEnv()));
        entity.setAllowWriteTools(Boolean.TRUE.equals(request.allowWriteTools()));
        entity.setClientTiersJson(writeList(tiers));
        entity.setRemark(request.remark() == null ? null : request.remark().trim());
        entity.setUpdatedBy(operator);

        if (existing == null) {
            rolePolicyMapper.insert(entity);
        } else {
            rolePolicyMapper.updateByRoleId(entity);
        }
        if (auditService != null) {
            auditService.operation(operator, "ops:mcp-governance:manage", "UPDATE", "MCP_ROLE_POLICY", String.valueOf(roleId),
                    null, "更新角色 " + role.getRoleCode() + " 的 MCP 授权策略", "SUCCESS", null, ip);
        }
        return toResponse(role, rolePolicyMapper.findByRoleId(roleId));
    }

    /**
     * 按用户当前启用中的角色聚合有效 MCP 授权视图。
     */
    public EffectiveRoleGrant evaluateForUser(Long userId, String userName, McpCallerContext.ClientTier clientTier) {
        if (userId == null) {
            return EffectiveRoleGrant.empty();
        }
        List<Long> roleIds = sysUserRoleMapper.findRoleIdsByUserId(userId);
        if (roleIds == null || roleIds.isEmpty()) {
            return EffectiveRoleGrant.empty();
        }
        List<McpRolePolicyEntity> enabledPolicies = rolePolicyMapper.findEnabledByRoleIds(roleIds);
        if (enabledPolicies == null || enabledPolicies.isEmpty()) {
            return EffectiveRoleGrant.empty();
        }
        Map<Long, String> roleCodeMap = new LinkedHashMap<>();
        List<SysRoleEntity> userRoles = sysRoleMapper.findByUserId(userId);
        if (userRoles != null) {
            for (SysRoleEntity role : userRoles) {
                if (Boolean.TRUE.equals(role.getEnabled())) {
                    roleCodeMap.put(role.getId(), role.getRoleCode());
                }
            }
        }

        String requestedTier = clientTier == null ? "INTERNAL_CLIENT" : clientTier.name();
        boolean externalWriteEnabled = Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalWriteEnabled());
        Set<String> globalExternalAllow = new LinkedHashSet<>(governanceConfigService.externalAllowedTools());
        Set<String> globalCloudAllow = new LinkedHashSet<>(governanceConfigService.cloudAiAllowedTools());

        List<String> matchedRoleCodes = new ArrayList<>();
        Set<String> mergedGroups = new LinkedHashSet<>();
        Set<String> mergedTools = new LinkedHashSet<>();
        boolean allowAllBusinessLines = false;
        boolean includeMemberBusinessLines = false;
        Set<String> specifiedBusinessLines = new LinkedHashSet<>();
        boolean allowProdEnv = false;

        for (McpRolePolicyEntity policy : enabledPolicies) {
            List<String> policyTiers = readList(policy.getClientTiersJson());
            if (!policyTiers.isEmpty() && !policyTiers.contains(requestedTier)) {
                continue;
            }
            String roleCode = roleCodeMap.get(policy.getRoleId());
            if (roleCode != null) {
                matchedRoleCodes.add(roleCode);
            }
            List<String> groups = readList(policy.getCapabilityGroupsJson());
            mergedGroups.addAll(groups);

            Set<String> roleTools = new LinkedHashSet<>(capabilityCatalog.toolsInGroups(groups));
            List<String> overrideTools = readList(policy.getAllowedToolsOverrideJson());
            if (!overrideTools.isEmpty()) {
                roleTools.addAll(overrideTools);
            }
            Set<String> denied = new LinkedHashSet<>(readList(policy.getDeniedToolsJson()));
            roleTools.removeAll(denied);

            boolean roleCanWrite = externalWriteEnabled && Boolean.TRUE.equals(policy.getAllowWriteTools());
            for (String tool : roleTools) {
                if (capabilityCatalog.isInternalOnly(tool)) {
                    continue;
                }
                if (capabilityCatalog.isWriteTool(tool) && !roleCanWrite) {
                    continue;
                }
                mergedTools.add(tool);
            }

            if (Boolean.TRUE.equals(policy.getAllowProdEnv())) {
                allowProdEnv = true;
            }
            String scope = normalizeScope(policy.getBusinessLineScope());
            if (SCOPE_ALL.equals(scope)) {
                allowAllBusinessLines = true;
            } else if (SCOPE_SPECIFIED.equals(scope)) {
                specifiedBusinessLines.addAll(readList(policy.getBusinessLineCodesJson()));
            } else {
                includeMemberBusinessLines = true;
            }
        }

        if (matchedRoleCodes.isEmpty() && mergedTools.isEmpty()) {
            return EffectiveRoleGrant.empty();
        }

        // 叠加全局外部放行清单（空表示默认放行所有允许的非写只读工具）
        if (!globalExternalAllow.isEmpty()) {
            mergedTools.retainAll(globalExternalAllow);
        }
        if (clientTier == McpCallerContext.ClientTier.EXTERNAL_CLOUD_AI && !globalCloudAllow.isEmpty()) {
            mergedTools.retainAll(globalCloudAllow);
        }
        // 已获授至少一个工具的用户，自动允许调用二次授权结果只读回查工具
        if (!mergedTools.isEmpty()) {
            mergedTools.add(McpCapabilityCatalog.APPROVAL_RESULT_TOOL);
        }

        Set<String> allowedBusinessLines = new LinkedHashSet<>(specifiedBusinessLines);
        if (!allowAllBusinessLines && includeMemberBusinessLines && StringUtils.hasText(userName)) {
            List<String> memberLines = userMapper.findEnabledBusinessLineCodesByUserName(userName);
            if (memberLines != null) {
                for (String code : memberLines) {
                    if (StringUtils.hasText(code)) {
                        allowedBusinessLines.add(code.trim().toUpperCase(Locale.ROOT));
                    }
                }
            }
        }

        return new EffectiveRoleGrant(
                !mergedTools.isEmpty(),
                List.copyOf(matchedRoleCodes),
                List.copyOf(mergedGroups),
                Set.copyOf(mergedTools),
                allowAllBusinessLines,
                Set.copyOf(allowedBusinessLines),
                allowProdEnv
        );
    }

    private SysRoleEntity requireRole(Long roleId) {
        if (roleId == null) {
            throw new IllegalArgumentException("角色 ID 不能为空");
        }
        SysRoleEntity role = sysRoleMapper.findById(roleId);
        if (role == null) {
            throw new IllegalArgumentException("角色不存在: " + roleId);
        }
        return role;
    }

    private McpRolePolicyResponse toResponse(SysRoleEntity role, McpRolePolicyEntity policy) {
        if (policy == null) {
            return new McpRolePolicyResponse(
                    role.getId(),
                    role.getRoleCode(),
                    role.getRoleName(),
                    Boolean.TRUE.equals(role.getEnabled()),
                    false,
                    List.of(),
                    List.of(),
                    List.of(),
                    SCOPE_MEMBER_ONLY,
                    List.of(),
                    false,
                    false,
                    List.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI"),
                    null,
                    null,
                    null
            );
        }
        List<String> tiers = readList(policy.getClientTiersJson());
        return new McpRolePolicyResponse(
                role.getId(),
                role.getRoleCode(),
                role.getRoleName(),
                Boolean.TRUE.equals(role.getEnabled()),
                Boolean.TRUE.equals(policy.getEnabled()),
                readList(policy.getCapabilityGroupsJson()),
                readList(policy.getAllowedToolsOverrideJson()),
                readList(policy.getDeniedToolsJson()),
                normalizeScope(policy.getBusinessLineScope()),
                readList(policy.getBusinessLineCodesJson()),
                Boolean.TRUE.equals(policy.getAllowProdEnv()),
                Boolean.TRUE.equals(policy.getAllowWriteTools()),
                tiers.isEmpty() ? List.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI") : tiers,
                policy.getRemark(),
                policy.getUpdatedBy(),
                policy.getUpdatedAt()
        );
    }

    private List<String> normalizeGroups(List<String> groups) {
        if (groups == null || groups.isEmpty()) {
            return List.of();
        }
        Set<String> valid = new LinkedHashSet<>();
        for (String code : groups) {
            if (!StringUtils.hasText(code)) {
                continue;
            }
            String normalized = code.trim().toUpperCase(Locale.ROOT);
            McpCapabilityGroup group;
            try {
                group = McpCapabilityGroup.valueOf(normalized);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("不支持的能力分组: " + code);
            }
            if (group.isInternalAgentOnly()) {
                throw new IllegalArgumentException("数字员工内部专用分组不允许授予外部角色: " + code);
            }
            valid.add(group.name());
        }
        return new ArrayList<>(valid);
    }

    private String normalizeScope(String scope) {
        if (!StringUtils.hasText(scope)) {
            return SCOPE_MEMBER_ONLY;
        }
        String normalized = scope.trim().toUpperCase(Locale.ROOT);
        if (!VALID_SCOPES.contains(normalized)) {
            throw new IllegalArgumentException("不支持的业务线范围: " + scope);
        }
        return normalized;
    }

    private List<String> normalizeTiers(List<String> tiers) {
        if (tiers == null || tiers.isEmpty()) {
            return List.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI");
        }
        Set<String> set = new LinkedHashSet<>();
        for (String tier : tiers) {
            if (!StringUtils.hasText(tier)) {
                continue;
            }
            String normalized = tier.trim().toUpperCase(Locale.ROOT);
            if (!VALID_TIERS.contains(normalized)) {
                throw new IllegalArgumentException("不支持的客户端等级: " + tier);
            }
            set.add(normalized);
        }
        return set.isEmpty() ? List.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI") : new ArrayList<>(set);
    }

    private List<String> normalizeStrings(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String item : values) {
            if (StringUtils.hasText(item)) {
                set.add(item.trim());
            }
        }
        return new ArrayList<>(set);
    }

    private List<String> normalizeUpperStrings(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String item : values) {
            if (StringUtils.hasText(item)) {
                set.add(item.trim().toUpperCase(Locale.ROOT));
            }
        }
        return new ArrayList<>(set);
    }

    private List<String> readList(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return normalizeStrings(objectMapper.readValue(json, STRING_LIST_TYPE));
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String writeList(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化角色 MCP 策略列表失败", ex);
        }
    }

    public record EffectiveRoleGrant(
            boolean authorized,
            List<String> effectiveRoles,
            List<String> allowedCapabilityGroups,
            Set<String> allowedTools,
            boolean allowAllBusinessLines,
            Set<String> allowedBusinessLineCodes,
            boolean allowProdEnv
    ) {
        public static EffectiveRoleGrant empty() {
            return new EffectiveRoleGrant(false, List.of(), List.of(), Set.of(), false, Set.of(), false);
        }

        public boolean allowsBusinessLine(String businessLineCode) {
            if (allowAllBusinessLines) {
                return true;
            }
            if (!StringUtils.hasText(businessLineCode)) {
                return false;
            }
            return allowedBusinessLineCodes.contains(businessLineCode.trim().toUpperCase(Locale.ROOT));
        }

        public boolean allowsEnvironment(String environmentCode) {
            if (!StringUtils.hasText(environmentCode)) {
                return true;
            }
            String upper = environmentCode.trim().toUpperCase(Locale.ROOT);
            if ("PROD".equals(upper) || "PRODUCTION".equals(upper)) {
                return allowProdEnv;
            }
            return true;
        }
    }
}
