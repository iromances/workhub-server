package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpPersonalTokenMapper;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.model.mcp.McpPersonalTokenContextResponse;
import cn.aslight.workhub.model.mcp.McpPersonalTokenCreateRequest;
import cn.aslight.workhub.model.mcp.McpPersonalTokenCreateResponse;
import cn.aslight.workhub.model.mcp.McpPersonalTokenEntity;
import cn.aslight.workhub.model.mcp.McpPersonalTokenResponse;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.system.SystemAuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 可选个人访问令牌（PAT）兜底服务（默认关闭，仅用于不支持 OAuth 2.1 的极少数脚本或旧版 CLI）。
 */
@Service
public class McpPersonalTokenService {

    public static final String PAT_PREFIX = "wh_pat_";

    private final McpPersonalTokenMapper patMapper;
    private final SysUserMapper sysUserMapper;
    private final SysRoleMapper sysRoleMapper;
    private final McpGovernanceConfigService governanceConfigService;
    private final McpRolePolicyService rolePolicyService;
    private final SystemAuditService auditService;

    @Autowired
    public McpPersonalTokenService(McpPersonalTokenMapper patMapper,
                                   SysUserMapper sysUserMapper,
                                   SysRoleMapper sysRoleMapper,
                                   McpGovernanceConfigService governanceConfigService,
                                   McpRolePolicyService rolePolicyService,
                                   @Autowired(required = false) SystemAuditService auditService) {
        this.patMapper = patMapper;
        this.sysUserMapper = sysUserMapper;
        this.sysRoleMapper = sysRoleMapper;
        this.governanceConfigService = governanceConfigService;
        this.rolePolicyService = rolePolicyService;
        this.auditService = auditService;
    }

    @Transactional(readOnly = true)
    public McpPersonalTokenContextResponse myContext(String userName, HttpServletRequest request) {
        SysUserEntity user = requireUser(userName);
        McpGovernanceConfigEntity config = governanceConfigService.getEntity();
        List<String> tiers = Arrays.stream(McpCallerContext.ClientTier.values())
                .filter(tier -> rolePolicyService.evaluateForUser(user.getId(), user.getUserName(), tier).authorized())
                .map(Enum::name)
                .toList();
        return new McpPersonalTokenContextResponse(
                tiers, patMapper.existsByUserId(user.getId()),
                Boolean.TRUE.equals(config.getExternalMcpEnabled()), Boolean.TRUE.equals(config.getPatEnabled()),
                governanceConfigService.resolveBaseUrl(request) + McpAccessService.RUNTIME_PATH);
    }

    public List<McpPersonalTokenResponse> listMyTokens(String userName) {
        SysUserEntity user = requireUser(userName);
        LocalDateTime now = LocalDateTime.now();
        return patMapper.findByUserId(user.getId()).stream()
                .map(item -> toResponse(item, now))
                .toList();
    }

    @Transactional
    public McpPersonalTokenCreateResponse createToken(String userName, McpPersonalTokenCreateRequest request, String ip) {
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())
                || !Boolean.TRUE.equals(governanceConfigService.getEntity().getPatEnabled())) {
            throw new IllegalStateException("管理员尚未开启个人访问令牌（PAT）兜底开关");
        }
        SysUserEntity user = requireUser(userName);
        String label = request != null && StringUtils.hasText(request.label()) ? request.label().trim() : "个人 MCP 令牌";
        int expireDays = request == null || request.expireDays() == null ? 30 : request.expireDays();
        if (expireDays < 1 || expireDays > 365) {
            throw new IllegalArgumentException("令牌有效期需在 1 到 365 天之间");
        }
        McpCallerContext.ClientTier tier = McpCallerContext.ClientTier.INTERNAL_CLIENT;
        if (request != null && StringUtils.hasText(request.clientTier())) {
            try {
                tier = McpCallerContext.ClientTier.valueOf(request.clientTier().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("不支持的客户端等级", ex);
            }
        }

        McpRolePolicyService.EffectiveRoleGrant grant = rolePolicyService.evaluateForUser(
                user.getId(), user.getUserName(), tier);
        if (!grant.authorized()) {
            throw new IllegalStateException("当前账号所属角色未获授外部 MCP 权限，无法创建令牌");
        }

        String rawToken = McpCryptoSupport.randomToken(PAT_PREFIX, 32);
        McpPersonalTokenEntity entity = new McpPersonalTokenEntity();
        entity.setUserId(user.getId());
        entity.setUserName(user.getUserName());
        entity.setLabel(label.length() > 120 ? label.substring(0, 120) : label);
        entity.setTokenPrefix(rawToken.substring(0, Math.min(14, rawToken.length())) + "...");
        entity.setTokenHash(McpCryptoSupport.sha256Hex(rawToken));
        entity.setClientTier(tier.name());
        entity.setExpiresAt(LocalDateTime.now().plusDays(expireDays));
        patMapper.insert(entity);

        if (auditService != null) {
            auditService.operation(user.getUserName(), "mcp:pat:create", "CREATE", "MCP_PERSONAL_TOKEN",
                    String.valueOf(entity.getId()), null, "创建个人 MCP 令牌 " + entity.getLabel(), "SUCCESS", null, ip);
        }
        McpPersonalTokenEntity saved = patMapper.findById(entity.getId());
        return new McpPersonalTokenCreateResponse(toResponse(saved == null ? entity : saved, LocalDateTime.now()), rawToken);
    }

    @Transactional
    public void revokeMyToken(String userName, Long id, boolean isAdmin, String ip) {
        SysUserEntity operator = requireUser(userName);
        McpPersonalTokenEntity entity = patMapper.findById(id);
        if (entity == null) {
            throw new IllegalArgumentException("个人令牌不存在: " + id);
        }
        if (!isAdmin && !operator.getId().equals(entity.getUserId())) {
            throw new IllegalArgumentException("无权吊销他人的个人令牌");
        }
        int revoked = patMapper.revokeById(id, entity.getUserId(), LocalDateTime.now());
        if (revoked > 0 && auditService != null) {
            auditService.operation(userName, "mcp:pat:revoke", "REVOKE", "MCP_PERSONAL_TOKEN",
                    String.valueOf(id), null, "吊销个人 MCP 令牌 " + entity.getLabel(), "SUCCESS", null, ip);
        }
    }

    public McpCallerContext authenticatePat(String rawToken) {
        if (!StringUtils.hasText(rawToken) || !rawToken.startsWith(PAT_PREFIX)) {
            return null;
        }
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())
                || !Boolean.TRUE.equals(governanceConfigService.getEntity().getPatEnabled())) {
            return null;
        }
        McpPersonalTokenEntity entity = patMapper.findByTokenHash(McpCryptoSupport.sha256Hex(rawToken));
        LocalDateTime now = LocalDateTime.now();
        if (entity == null || entity.getRevokedAt() != null
                || (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(now))) {
            return null;
        }
        SysUserEntity user = sysUserMapper.findById(entity.getUserId());
        if (user == null || Boolean.TRUE.equals(user.getDeleted()) || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            return null;
        }
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            return null;
        }
        List<SysRoleEntity> roles = sysRoleMapper.findByUserId(user.getId());
        List<Long> roleIds = new ArrayList<>();
        List<String> roleCodes = new ArrayList<>();
        if (roles != null) {
            for (SysRoleEntity role : roles) {
                if (Boolean.TRUE.equals(role.getEnabled())) {
                    roleIds.add(role.getId());
                    roleCodes.add(role.getRoleCode());
                }
            }
        }
        patMapper.touch(entity.getId(), now);
        McpCallerContext.ClientTier tier = "EXTERNAL_CLOUD_AI".equalsIgnoreCase(entity.getClientTier())
                ? McpCallerContext.ClientTier.EXTERNAL_CLOUD_AI
                : McpCallerContext.ClientTier.INTERNAL_CLIENT;
        return new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_PAT,
                tier,
                user.getId(),
                user.getUserName(),
                user.getDisplayName(),
                List.copyOf(roleIds),
                List.copyOf(roleCodes),
                "pat:" + entity.getId(),
                "PAT(" + entity.getLabel() + ")",
                entity.getId()
        );
    }

    private SysUserEntity requireUser(String userName) {
        SysUserEntity user = sysUserMapper.findByUserName(userName);
        if (user == null || Boolean.TRUE.equals(user.getDeleted()) || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            throw new IllegalArgumentException("当前账号不可用");
        }
        return user;
    }

    private McpPersonalTokenResponse toResponse(McpPersonalTokenEntity entity, LocalDateTime now) {
        boolean active = entity.getRevokedAt() == null
                && (entity.getExpiresAt() == null || entity.getExpiresAt().isAfter(now));
        return new McpPersonalTokenResponse(
                entity.getId(),
                entity.getUserName(),
                entity.getLabel(),
                entity.getTokenPrefix(),
                entity.getClientTier() == null ? "INTERNAL_CLIENT" : entity.getClientTier().toUpperCase(Locale.ROOT),
                entity.getExpiresAt(),
                entity.getRevokedAt(),
                entity.getLastUsedAt(),
                entity.getCreatedAt(),
                active
        );
    }
}
