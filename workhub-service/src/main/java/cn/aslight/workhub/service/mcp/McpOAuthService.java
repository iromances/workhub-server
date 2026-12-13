package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpOAuthMapper;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpOAuthAuthCodeEntity;
import cn.aslight.workhub.model.mcp.McpOAuthAuthorizeContextResponse;
import cn.aslight.workhub.model.mcp.McpOAuthClientEntity;
import cn.aslight.workhub.model.mcp.McpOAuthClientResponse;
import cn.aslight.workhub.model.mcp.McpOAuthClientUpdateRequest;
import cn.aslight.workhub.model.mcp.McpOAuthSessionResponse;
import cn.aslight.workhub.model.mcp.McpOAuthTokenEntity;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.system.SystemAuditService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * WorkHub 自建 MCP 标准 OAuth 2.1 认证与令牌服务（PKCE S256、DCR/CIMD、刷新轮换、实时吊销）。
 */
@Service
public class McpOAuthService {

    public static final String ACCESS_TOKEN_PREFIX = "wh_at_";
    public static final String REFRESH_TOKEN_PREFIX = "wh_rt_";
    public static final int ACCESS_TOKEN_TTL_SECONDS = 3600;
    public static final int REFRESH_TOKEN_TTL_DAYS = 30;
    public static final int AUTH_CODE_TTL_SECONDS = 300;

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final Set<String> VALID_TIERS = Set.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI");

    private final McpOAuthMapper oauthMapper;
    private final SysUserMapper sysUserMapper;
    private final SysRoleMapper sysRoleMapper;
    private final McpGovernanceConfigService governanceConfigService;
    private final McpRolePolicyService rolePolicyService;
    private final SystemAuditService auditService;
    private final ObjectMapper objectMapper;

    @Autowired
    public McpOAuthService(McpOAuthMapper oauthMapper,
                           SysUserMapper sysUserMapper,
                           SysRoleMapper sysRoleMapper,
                           McpGovernanceConfigService governanceConfigService,
                           McpRolePolicyService rolePolicyService,
                           @Autowired(required = false) SystemAuditService auditService) {
        this.oauthMapper = oauthMapper;
        this.sysUserMapper = sysUserMapper;
        this.sysRoleMapper = sysRoleMapper;
        this.governanceConfigService = governanceConfigService;
        this.rolePolicyService = rolePolicyService;
        this.auditService = auditService;
        this.objectMapper = new ObjectMapper();
    }

    /**
     * RFC 9728 受保护资源元数据。
     */
    public Map<String, Object> protectedResourceMetadata(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resource", normalized + "/api/mcp/runtime");
        result.put("authorization_servers", List.of(normalized));
        result.put("bearer_methods_supported", List.of("header"));
        result.put("scopes_supported", List.of("mcp:read"));
        result.put("resource_name", "WorkHub MCP Open Gateway");
        return result;
    }

    /**
     * RFC 8414 OAuth 2.1 授权服务器元数据（兼容 DCR 与 CIMD）。
     */
    public Map<String, Object> authorizationServerMetadata(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("issuer", normalized);
        result.put("authorization_endpoint", normalized + "/oauth2/authorize");
        result.put("token_endpoint", normalized + "/oauth2/token");
        result.put("registration_endpoint", normalized + "/oauth2/register");
        result.put("revocation_endpoint", normalized + "/oauth2/revoke");
        result.put("response_types_supported", List.of("code"));
        result.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
        result.put("code_challenge_methods_supported", List.of("S256"));
        result.put("token_endpoint_auth_methods_supported", List.of("none", "client_secret_post"));
        result.put("scopes_supported", List.of("mcp:read"));
        result.put("client_id_metadata_document_supported", true);
        return result;
    }

    /**
     * RFC 7591 动态客户端注册（DCR）。
     */
    @Transactional
    public Map<String, Object> registerClient(Map<String, Object> body) {
        if (body == null) {
            throw new IllegalArgumentException("客户端注册请求不能为空");
        }
        String clientName = stringField(body.get("client_name"));
        if (!StringUtils.hasText(clientName)) {
            clientName = "MCP Client";
        }
        List<String> redirectUris = parseRedirectUris(body.get("redirect_uris"));
        if (redirectUris.isEmpty()) {
            throw new IllegalArgumentException("redirect_uris 不能为空且必须包含合法回调地址");
        }
        for (String uri : redirectUris) {
            validateRedirectUriFormat(uri);
        }
        String authMethod = stringField(body.get("token_endpoint_auth_method"));
        if (!StringUtils.hasText(authMethod)) {
            authMethod = "none";
        }
        if (!"none".equals(authMethod) && !"client_secret_post".equals(authMethod)) {
            authMethod = "none";
        }

        String clientId = McpCryptoSupport.randomToken("wh_cli_", 18);
        String rawSecret = "client_secret_post".equals(authMethod) ? McpCryptoSupport.randomToken("wh_cs_", 24) : null;
        String tier = inferClientTier(clientName, redirectUris);

        McpOAuthClientEntity entity = new McpOAuthClientEntity();
        entity.setClientId(clientId);
        entity.setClientName(clientName.length() > 120 ? clientName.substring(0, 120) : clientName);
        entity.setClientSecretHash(rawSecret == null ? null : McpCryptoSupport.sha256Hex(rawSecret));
        entity.setRedirectUrisJson(writeList(redirectUris));
        entity.setGrantTypesJson(writeList(List.of("authorization_code", "refresh_token")));
        entity.setTokenEndpointAuthMethod(authMethod);
        entity.setClientTier(tier);
        entity.setRegistrationSource("DCR");
        entity.setEnabled(true);
        oauthMapper.insertClient(entity);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("client_id", clientId);
        response.put("client_name", entity.getClientName());
        if (rawSecret != null) {
            response.put("client_secret", rawSecret);
            response.put("client_secret_expires_at", 0);
        }
        response.put("redirect_uris", redirectUris);
        response.put("grant_types", List.of("authorization_code", "refresh_token"));
        response.put("response_types", List.of("code"));
        response.put("token_endpoint_auth_method", authMethod);
        return response;
    }

    /**
     * 解析并校验客户端及 redirect_uri（支持预置客户端、DCR 注册客户端与 CIMD URL 客户端）。
     */
    @Transactional
    public McpOAuthClientEntity resolveAndValidateClient(String clientId, String redirectUri) {
        if (!StringUtils.hasText(clientId)) {
            throw new IllegalArgumentException("缺少 client_id");
        }
        if (!StringUtils.hasText(redirectUri)) {
            throw new IllegalArgumentException("缺少 redirect_uri");
        }
        validateRedirectUriFormat(redirectUri);

        McpOAuthClientEntity client = oauthMapper.findClientByClientId(clientId.trim());
        if (client == null && isCimdClientId(clientId.trim())) {
            // CIMD 客户端按规范以 HTTPS URL 作为 client_id，首次接入自动登记记录便于后台管控
            McpOAuthClientEntity cimd = new McpOAuthClientEntity();
            cimd.setClientId(clientId.trim());
            cimd.setClientName(extractHostName(clientId.trim()));
            cimd.setRedirectUrisJson(writeList(List.of(redirectUri.trim())));
            cimd.setGrantTypesJson(writeList(List.of("authorization_code", "refresh_token")));
            cimd.setTokenEndpointAuthMethod("none");
            cimd.setClientTier(inferClientTier(cimd.getClientName(), List.of(redirectUri.trim())));
            cimd.setRegistrationSource("CIMD");
            cimd.setEnabled(true);
            oauthMapper.insertClient(cimd);
            client = cimd;
        }
        if (client == null) {
            throw new IllegalArgumentException("未注册的 OAuth 客户端: " + clientId);
        }
        if (!Boolean.TRUE.equals(client.getEnabled())) {
            throw new IllegalArgumentException("该 OAuth 客户端已被管理员停用: " + client.getClientName());
        }
        List<String> registered = readList(client.getRedirectUrisJson());
        if (!matchesAnyRedirectUri(registered, redirectUri.trim())) {
            throw new IllegalArgumentException("redirect_uri 未在客户端登记白名单内");
        }
        return client;
    }

    /**
     * 构造授权确认上下文（供前端 Vue 授权页及后端直出 HTML 授权页使用）。
     */
    public McpOAuthAuthorizeContextResponse buildAuthorizeContext(String clientId,
                                                                  String redirectUri,
                                                                  String scope,
                                                                  String state,
                                                                  String userName) {
        McpOAuthClientEntity client = resolveAndValidateClient(clientId, redirectUri);
        boolean externalEnabled = Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled());
        boolean forceMask = governanceConfigService.getEntity().getForceMaskExternal() == null
                || governanceConfigService.getEntity().getForceMaskExternal();
        String providerCode = governanceConfigService.getEntity().getIdentityProvider();

        if (!StringUtils.hasText(userName)) {
            return new McpOAuthAuthorizeContextResponse(
                    externalEnabled,
                    providerCode,
                    client.getClientId(),
                    client.getClientName(),
                    client.getClientTier(),
                    redirectUri,
                    StringUtils.hasText(scope) ? scope : "mcp:read",
                    state,
                    null,
                    null,
                    false,
                    externalEnabled ? null : "管理员尚未开启外部 MCP 开放总开关",
                    List.of(),
                    List.of(),
                    List.of(),
                    false,
                    forceMask
            );
        }

        SysUserEntity user = sysUserMapper.findByUserName(userName);
        if (user == null || Boolean.TRUE.equals(user.getDeleted()) || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            return new McpOAuthAuthorizeContextResponse(
                    externalEnabled, providerCode, client.getClientId(), client.getClientName(),
                    client.getClientTier(), redirectUri, StringUtils.hasText(scope) ? scope : "mcp:read", state,
                    userName, null, false, "当前账号不可用或已停用",
                    List.of(), List.of(), List.of(), false, forceMask
            );
        }
        McpCallerContext.ClientTier tier = parseTier(client.getClientTier());
        McpRolePolicyService.EffectiveRoleGrant grant = rolePolicyService.evaluateForUser(user.getId(), user.getUserName(), tier);
        String reason = null;
        if (!externalEnabled) {
            reason = "管理员尚未开启外部 MCP 开放总开关";
        } else if (!grant.authorized()) {
            reason = "当前账号所属角色尚未配置可用的外部 MCP 能力，请联系管理员在角色管理中开启";
        }
        return new McpOAuthAuthorizeContextResponse(
                externalEnabled,
                providerCode,
                client.getClientId(),
                client.getClientName(),
                client.getClientTier(),
                redirectUri,
                StringUtils.hasText(scope) ? scope : "mcp:read",
                state,
                user.getUserName(),
                user.getDisplayName(),
                externalEnabled && grant.authorized(),
                reason,
                grant.effectiveRoles(),
                grant.allowedCapabilityGroups(),
                new ArrayList<>(grant.allowedTools()),
                grant.allowProdEnv(),
                forceMask
        );
    }

    /**
     * 通过可插拔身份源认证后签发一次性授权码。
     */
    @Transactional
    public String authenticateAndAuthorize(String clientId,
                                           String redirectUri,
                                           String scope,
                                           String state,
                                           String codeChallenge,
                                           String codeChallengeMethod,
                                           String resource,
                                           boolean approved,
                                           McpIdentityProvider.AuthCredentials credentials,
                                           String ip,
                                           String userAgent) {
        McpOAuthClientEntity client = resolveAndValidateClient(clientId, redirectUri);
        if (!approved) {
            return buildErrorRedirect(redirectUri, "access_denied", "用户拒绝授权", state);
        }
        McpIdentityProvider provider = governanceConfigService.activeIdentityProvider();
        SysUserEntity user = provider.authenticate(credentials, ip, userAgent);
        return issueCodeForAuthenticatedUser(client, user, redirectUri, scope, state, codeChallenge, codeChallengeMethod, resource, ip);
    }

    /**
     * 为已登录 WorkHub 前端会话的用户签发一次性授权码。
     */
    @Transactional
    public String authorizeLoggedInUser(String userName,
                                        String clientId,
                                        String redirectUri,
                                        String scope,
                                        String state,
                                        String codeChallenge,
                                        String codeChallengeMethod,
                                        String resource,
                                        boolean approved,
                                        String ip) {
        McpOAuthClientEntity client = resolveAndValidateClient(clientId, redirectUri);
        if (!approved) {
            return buildErrorRedirect(redirectUri, "access_denied", "用户拒绝授权", state);
        }
        SysUserEntity user = sysUserMapper.findByUserName(userName);
        if (user == null || Boolean.TRUE.equals(user.getDeleted()) || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            throw new IllegalArgumentException("当前登录账号不可用");
        }
        return issueCodeForAuthenticatedUser(client, user, redirectUri, scope, state, codeChallenge, codeChallengeMethod, resource, ip);
    }

    private String issueCodeForAuthenticatedUser(McpOAuthClientEntity client,
                                                 SysUserEntity user,
                                                 String redirectUri,
                                                 String scope,
                                                 String state,
                                                 String codeChallenge,
                                                 String codeChallengeMethod,
                                                 String resource,
                                                 String ip) {
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())) {
            throw new IllegalStateException("外部 MCP 开放总开关尚未开启，暂不允许授权");
        }
        validatePkceParams(codeChallenge, codeChallengeMethod);

        McpCallerContext.ClientTier tier = parseTier(client.getClientTier());
        McpRolePolicyService.EffectiveRoleGrant grant = rolePolicyService.evaluateForUser(user.getId(), user.getUserName(), tier);
        if (!grant.authorized()) {
            throw new IllegalStateException("当前账号所属角色尚未配置外部 MCP 权限，请联系管理员在角色管理中开启");
        }

        String rawCode = McpCryptoSupport.randomToken("wh_code_", 24);
        McpOAuthAuthCodeEntity codeEntity = new McpOAuthAuthCodeEntity();
        codeEntity.setCodeHash(McpCryptoSupport.sha256Hex(rawCode));
        codeEntity.setClientId(client.getClientId());
        codeEntity.setUserId(user.getId());
        codeEntity.setUserName(user.getUserName());
        codeEntity.setRedirectUri(redirectUri.trim());
        codeEntity.setScope(StringUtils.hasText(scope) ? scope.trim() : "mcp:read");
        codeEntity.setCodeChallenge(codeChallenge.trim());
        codeEntity.setCodeChallengeMethod("S256");
        codeEntity.setResource(resource == null ? null : resource.trim());
        codeEntity.setExpiresAt(LocalDateTime.now().plusSeconds(AUTH_CODE_TTL_SECONDS));
        oauthMapper.insertAuthCode(codeEntity);

        if (auditService != null) {
            auditService.operation(user.getUserName(), "mcp:oauth:authorize", "AUTHORIZE", "MCP_OAUTH_CLIENT",
                    client.getClientId(), null, "同意授权客户端 " + client.getClientName(), "SUCCESS", null, ip);
        }
        return buildSuccessRedirect(redirectUri.trim(), rawCode, state);
    }

    /**
     * OAuth 2.1 /oauth2/token 端点：authorization_code 与 refresh_token 交换（轮换刷新令牌）。
     */
    @Transactional
    public Map<String, Object> exchangeToken(String grantType,
                                             String code,
                                             String redirectUri,
                                             String clientId,
                                             String clientSecret,
                                             String codeVerifier,
                                             String refreshToken,
                                             String ip) {
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())) {
            throw new OAuthErrorException("access_denied", "外部 MCP 开放总开关已关闭");
        }
        if ("authorization_code".equals(grantType)) {
            return exchangeAuthorizationCode(code, redirectUri, clientId, clientSecret, codeVerifier, ip);
        }
        if ("refresh_token".equals(grantType)) {
            return exchangeRefreshToken(refreshToken, clientId, clientSecret, ip);
        }
        throw new OAuthErrorException("unsupported_grant_type", "仅支持 authorization_code 与 refresh_token");
    }

    private Map<String, Object> exchangeAuthorizationCode(String code,
                                                          String redirectUri,
                                                          String clientId,
                                                          String clientSecret,
                                                          String codeVerifier,
                                                          String ip) {
        if (!StringUtils.hasText(code) || !StringUtils.hasText(codeVerifier)) {
            throw new OAuthErrorException("invalid_request", "缺少 code 或 code_verifier");
        }
        McpOAuthAuthCodeEntity codeEntity = oauthMapper.findAuthCodeByHash(McpCryptoSupport.sha256Hex(code.trim()));
        if (codeEntity == null) {
            throw new OAuthErrorException("invalid_grant", "授权码无效");
        }
        LocalDateTime now = LocalDateTime.now();
        if (codeEntity.getConsumedAt() != null) {
            throw new OAuthErrorException("invalid_grant", "授权码已被使用");
        }
        if (codeEntity.getExpiresAt() == null || !codeEntity.getExpiresAt().isAfter(now)) {
            throw new OAuthErrorException("invalid_grant", "授权码已过期");
        }
        // 兼容公开客户端（部分连接器如 ChatGPT 可能不在 token 请求中重复传 client_id）
        if (StringUtils.hasText(clientId) && !codeEntity.getClientId().equals(clientId.trim())) {
            throw new OAuthErrorException("invalid_grant", "client_id 与授权码不匹配");
        }
        if (StringUtils.hasText(redirectUri) && !codeEntity.getRedirectUri().equals(redirectUri.trim())) {
            throw new OAuthErrorException("invalid_grant", "redirect_uri 与授权码不匹配");
        }
        if (!McpCryptoSupport.verifyPkceS256(codeVerifier.trim(), codeEntity.getCodeChallenge())) {
            throw new OAuthErrorException("invalid_grant", "PKCE code_verifier 校验失败");
        }

        McpOAuthClientEntity client = oauthMapper.findClientByClientId(codeEntity.getClientId());
        if (client == null || !Boolean.TRUE.equals(client.getEnabled())) {
            throw new OAuthErrorException("invalid_client", "OAuth 客户端不存在或已停用");
        }
        verifyClientSecretIfRequired(client, clientSecret);

        SysUserEntity user = requireActiveUser(codeEntity.getUserId());
        int updated = oauthMapper.consumeAuthCode(codeEntity.getId(), now);
        if (updated == 0) {
            throw new OAuthErrorException("invalid_grant", "授权码已失效或重复提交");
        }

        return issueTokenPair(client, user, codeEntity.getScope(), ip);
    }

    private Map<String, Object> exchangeRefreshToken(String refreshToken,
                                                     String clientId,
                                                     String clientSecret,
                                                     String ip) {
        if (!StringUtils.hasText(refreshToken)) {
            throw new OAuthErrorException("invalid_request", "缺少 refresh_token");
        }
        McpOAuthTokenEntity existing = oauthMapper.findTokenByRefreshHash(McpCryptoSupport.sha256Hex(refreshToken.trim()));
        if (existing == null || existing.getRevokedAt() != null) {
            throw new OAuthErrorException("invalid_grant", "refresh_token 无效或已吊销");
        }
        LocalDateTime now = LocalDateTime.now();
        if (existing.getRefreshExpiresAt() == null || !existing.getRefreshExpiresAt().isAfter(now)) {
            throw new OAuthErrorException("invalid_grant", "refresh_token 已过期");
        }
        if (StringUtils.hasText(clientId) && !existing.getClientId().equals(clientId.trim())) {
            throw new OAuthErrorException("invalid_grant", "client_id 不匹配");
        }
        McpOAuthClientEntity client = oauthMapper.findClientByClientId(existing.getClientId());
        if (client == null || !Boolean.TRUE.equals(client.getEnabled())) {
            throw new OAuthErrorException("invalid_client", "OAuth 客户端已停用");
        }
        verifyClientSecretIfRequired(client, clientSecret);

        SysUserEntity user = requireActiveUser(existing.getUserId());
        McpRolePolicyService.EffectiveRoleGrant grant = rolePolicyService.evaluateForUser(
                user.getId(), user.getUserName(), parseTier(client.getClientTier()));
        if (!grant.authorized()) {
            oauthMapper.revokeTokenById(existing.getId(), now);
            throw new OAuthErrorException("access_denied", "账号所属角色已无外部 MCP 权限");
        }
        // 令牌轮换：吊销旧会话并签发全新一对令牌
        oauthMapper.revokeTokenById(existing.getId(), now);
        return issueTokenPair(client, user, existing.getScope(), ip);
    }

    private Map<String, Object> issueTokenPair(McpOAuthClientEntity client,
                                               SysUserEntity user,
                                               String scope,
                                               String ip) {
        String rawAccess = McpCryptoSupport.randomToken(ACCESS_TOKEN_PREFIX, 32);
        String rawRefresh = McpCryptoSupport.randomToken(REFRESH_TOKEN_PREFIX, 32);
        LocalDateTime now = LocalDateTime.now();

        McpOAuthTokenEntity tokenEntity = new McpOAuthTokenEntity();
        tokenEntity.setClientId(client.getClientId());
        tokenEntity.setClientName(client.getClientName());
        tokenEntity.setClientTier(client.getClientTier());
        tokenEntity.setUserId(user.getId());
        tokenEntity.setUserName(user.getUserName());
        tokenEntity.setScope(StringUtils.hasText(scope) ? scope : "mcp:read");
        tokenEntity.setAccessTokenHash(McpCryptoSupport.sha256Hex(rawAccess));
        tokenEntity.setRefreshTokenHash(McpCryptoSupport.sha256Hex(rawRefresh));
        tokenEntity.setAccessExpiresAt(now.plusSeconds(ACCESS_TOKEN_TTL_SECONDS));
        tokenEntity.setRefreshExpiresAt(now.plusDays(REFRESH_TOKEN_TTL_DAYS));
        tokenEntity.setCreatedIp(ip);
        oauthMapper.insertToken(tokenEntity);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("access_token", rawAccess);
        response.put("token_type", "Bearer");
        response.put("expires_in", ACCESS_TOKEN_TTL_SECONDS);
        response.put("refresh_token", rawRefresh);
        response.put("scope", tokenEntity.getScope());
        return response;
    }

    @Transactional
    public void revokeRawToken(String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            return;
        }
        String hash = McpCryptoSupport.sha256Hex(rawToken.trim());
        McpOAuthTokenEntity token = oauthMapper.findTokenByAccessHash(hash);
        if (token == null) {
            token = oauthMapper.findTokenByRefreshHash(hash);
        }
        if (token != null && token.getRevokedAt() == null) {
            oauthMapper.revokeTokenById(token.getId(), LocalDateTime.now());
        }
    }

    /**
     * 运行时校验 OAuth Access Token 并解析为 McpCallerContext。
     */
    public McpCallerContext authenticateAccessToken(String rawToken) {
        if (!StringUtils.hasText(rawToken) || !rawToken.startsWith(ACCESS_TOKEN_PREFIX)) {
            return null;
        }
        if (!Boolean.TRUE.equals(governanceConfigService.getEntity().getExternalMcpEnabled())) {
            return null;
        }
        McpOAuthTokenEntity token = oauthMapper.findTokenByAccessHash(McpCryptoSupport.sha256Hex(rawToken));
        LocalDateTime now = LocalDateTime.now();
        if (token == null || token.getRevokedAt() != null
                || token.getAccessExpiresAt() == null || !token.getAccessExpiresAt().isAfter(now)) {
            return null;
        }
        McpOAuthClientEntity client = oauthMapper.findClientByClientId(token.getClientId());
        if (client != null && !Boolean.TRUE.equals(client.getEnabled())) {
            return null;
        }
        SysUserEntity user = sysUserMapper.findById(token.getUserId());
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
        oauthMapper.touchToken(token.getId(), now);
        String effectiveTier = client != null ? client.getClientTier() : token.getClientTier();
        return new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH,
                parseTier(effectiveTier),
                user.getId(),
                user.getUserName(),
                user.getDisplayName(),
                List.copyOf(roleIds),
                List.copyOf(roleCodes),
                token.getClientId(),
                client != null ? client.getClientName() : token.getClientName(),
                token.getId()
        );
    }

    public List<McpOAuthSessionResponse> listSessions(String userName, boolean activeOnly) {
        LocalDateTime now = LocalDateTime.now();
        return oauthMapper.findTokens(userName, activeOnly).stream()
                .map(item -> new McpOAuthSessionResponse(
                        item.getId(),
                        item.getClientId(),
                        item.getClientName(),
                        item.getClientTier(),
                        item.getUserId(),
                        item.getUserName(),
                        item.getScope(),
                        item.getAccessExpiresAt(),
                        item.getRefreshExpiresAt(),
                        item.getRevokedAt(),
                        item.getLastUsedAt(),
                        item.getCreatedIp(),
                        item.getCreatedAt(),
                        item.getRevokedAt() == null && item.getRefreshExpiresAt() != null && item.getRefreshExpiresAt().isAfter(now)
                ))
                .toList();
    }

    @Transactional
    public void revokeSession(Long id, String operator, String ip) {
        McpOAuthTokenEntity token = oauthMapper.findTokenById(id);
        if (token == null) {
            throw new IllegalArgumentException("OAuth 会话不存在: " + id);
        }
        oauthMapper.revokeTokenById(id, LocalDateTime.now());
        if (auditService != null) {
            auditService.operation(operator, "ops:mcp-governance:manage", "REVOKE", "MCP_OAUTH_TOKEN", String.valueOf(id),
                    null, "吊销用户 " + token.getUserName() + " 的客户端 " + token.getClientName() + " 令牌", "SUCCESS", null, ip);
        }
    }

    public List<McpOAuthClientResponse> listClients() {
        return oauthMapper.findAllClients().stream().map(this::toClientResponse).toList();
    }

    @Transactional
    public McpOAuthClientResponse updateClient(Long id, McpOAuthClientUpdateRequest request, String operator, String ip) {
        McpOAuthClientEntity existing = oauthMapper.findClientById(id);
        if (existing == null) {
            throw new IllegalArgumentException("OAuth 客户端不存在: " + id);
        }
        if (request != null) {
            if (StringUtils.hasText(request.clientName())) {
                existing.setClientName(request.clientName().trim());
            }
            if (StringUtils.hasText(request.clientTier())) {
                String tier = request.clientTier().trim().toUpperCase(Locale.ROOT);
                if (!VALID_TIERS.contains(tier)) {
                    throw new IllegalArgumentException("不支持的客户端等级: " + tier);
                }
                existing.setClientTier(tier);
            }
            if (request.enabled() != null) {
                existing.setEnabled(request.enabled());
            }
        }
        oauthMapper.updateClient(existing);
        if (auditService != null) {
            auditService.operation(operator, "ops:mcp-governance:manage", "UPDATE", "MCP_OAUTH_CLIENT",
                    existing.getClientId(), null, "更新 OAuth 客户端 " + existing.getClientName(), "SUCCESS", null, ip);
        }
        return toClientResponse(oauthMapper.findClientById(id));
    }

    private McpOAuthClientResponse toClientResponse(McpOAuthClientEntity entity) {
        return new McpOAuthClientResponse(
                entity.getId(),
                entity.getClientId(),
                entity.getClientName(),
                readList(entity.getRedirectUrisJson()),
                readList(entity.getGrantTypesJson()),
                entity.getTokenEndpointAuthMethod(),
                entity.getClientTier(),
                entity.getRegistrationSource(),
                Boolean.TRUE.equals(entity.getEnabled()),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    private SysUserEntity requireActiveUser(Long userId) {
        SysUserEntity user = sysUserMapper.findById(userId);
        if (user == null || Boolean.TRUE.equals(user.getDeleted()) || !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            throw new OAuthErrorException("access_denied", "账号不存在或已停用");
        }
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now())) {
            throw new OAuthErrorException("access_denied", "账号锁定中");
        }
        return user;
    }

    private void verifyClientSecretIfRequired(McpOAuthClientEntity client, String providedSecret) {
        if ("client_secret_post".equals(client.getTokenEndpointAuthMethod()) && StringUtils.hasText(client.getClientSecretHash())) {
            if (!StringUtils.hasText(providedSecret)
                    || !McpCryptoSupport.constantTimeEquals(McpCryptoSupport.sha256Hex(providedSecret), client.getClientSecretHash())) {
                throw new OAuthErrorException("invalid_client", "client_secret 校验失败");
            }
        }
    }

    private void validatePkceParams(String codeChallenge, String codeChallengeMethod) {
        if (!StringUtils.hasText(codeChallenge)) {
            throw new IllegalArgumentException("OAuth 2.1 要求必须提供 PKCE code_challenge");
        }
        String method = StringUtils.hasText(codeChallengeMethod) ? codeChallengeMethod.trim() : "S256";
        if (!"S256".equalsIgnoreCase(method)) {
            throw new IllegalArgumentException("仅支持 S256 方式的 PKCE 校验");
        }
    }

    private boolean isCimdClientId(String clientId) {
        try {
            URI uri = URI.create(clientId);
            return "https".equalsIgnoreCase(uri.getScheme()) && StringUtils.hasText(uri.getHost());
        } catch (Exception ignored) {
            return false;
        }
    }

    private String extractHostName(String url) {
        try {
            URI uri = URI.create(url);
            return StringUtils.hasText(uri.getHost()) ? uri.getHost() : "CIMD Client";
        } catch (Exception ignored) {
            return "CIMD Client";
        }
    }

    private void validateRedirectUriFormat(String uriString) {
        URI uri;
        try {
            uri = URI.create(uriString.trim());
        } catch (Exception ex) {
            throw new IllegalArgumentException("非法的 redirect_uri: " + uriString);
        }
        String scheme = uri.getScheme();
        if (!StringUtils.hasText(scheme)) {
            throw new IllegalArgumentException("redirect_uri 缺少协议头: " + uriString);
        }
        String lower = scheme.toLowerCase(Locale.ROOT);
        if ("javascript".equals(lower) || "data".equals(lower) || "file".equals(lower)) {
            throw new IllegalArgumentException("不允许的 redirect_uri 协议: " + scheme);
        }
        if ("http".equals(lower)) {
            String host = uri.getHost();
            if (!isAllowedHttpRedirectHost(host)) {
                throw new IllegalArgumentException("HTTP 回调仅允许本机回环或公司内网地址: " + uriString);
            }
        }
    }

    private boolean isAllowedHttpRedirectHost(String host) {
        if (!StringUtils.hasText(host)) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        return "localhost".equals(lower)
                || "127.0.0.1".equals(lower)
                || "::1".equals(lower)
                || lower.startsWith("10.")
                || lower.startsWith("192.168.")
                || lower.matches("^172\\.(1[6-9]|2\\d|3[0-1])\\..*");
    }

    /**
     * 按 RFC 8252 §7.3：对 127.0.0.1 / localhost 环回回调允许任意随机本地端口，其余要求精确匹配。
     */
    private boolean matchesAnyRedirectUri(List<String> registered, String actual) {
        for (String expected : registered) {
            if (actual.equals(expected)) {
                return true;
            }
            if (loopbackUriMatchesIgnoringPort(expected, actual)) {
                return true;
            }
        }
        return false;
    }

    private boolean loopbackUriMatchesIgnoringPort(String expected, String actual) {
        try {
            URI e = URI.create(expected);
            URI a = URI.create(actual);
            if (!"http".equalsIgnoreCase(e.getScheme()) || !"http".equalsIgnoreCase(a.getScheme())) {
                return false;
            }
            boolean eLoop = "127.0.0.1".equals(e.getHost()) || "localhost".equalsIgnoreCase(e.getHost());
            boolean aLoop = "127.0.0.1".equals(a.getHost()) || "localhost".equalsIgnoreCase(a.getHost());
            if (!eLoop || !aLoop) {
                return false;
            }
            String ePath = e.getPath() == null ? "" : e.getPath();
            String aPath = a.getPath() == null ? "" : a.getPath();
            return ePath.isEmpty() || "/".equals(ePath) || ePath.equals(aPath);
        } catch (Exception ignored) {
            return false;
        }
    }

    private String inferClientTier(String clientName, List<String> redirectUris) {
        String combined = (clientName == null ? "" : clientName.toLowerCase(Locale.ROOT)) + " "
                + String.join(" ", redirectUris).toLowerCase(Locale.ROOT);
        if (combined.contains("chatgpt.com") || combined.contains("openai.com")
                || combined.contains("claude.ai") || combined.contains("claude.com")
                || combined.contains("anthropic.com")) {
            return "EXTERNAL_CLOUD_AI";
        }
        return "INTERNAL_CLIENT";
    }

    private McpCallerContext.ClientTier parseTier(String raw) {
        if ("EXTERNAL_CLOUD_AI".equalsIgnoreCase(raw)) {
            return McpCallerContext.ClientTier.EXTERNAL_CLOUD_AI;
        }
        return McpCallerContext.ClientTier.INTERNAL_CLIENT;
    }

    private String buildSuccessRedirect(String redirectUri, String code, String state) {
        String sep = redirectUri.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(redirectUri)
                .append(sep).append("code=").append(urlEncode(code));
        if (StringUtils.hasText(state)) {
            sb.append("&state=").append(urlEncode(state));
        }
        return sb.toString();
    }

    private String buildErrorRedirect(String redirectUri, String error, String description, String state) {
        String sep = redirectUri.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(redirectUri)
                .append(sep).append("error=").append(urlEncode(error))
                .append("&error_description=").append(urlEncode(description));
        if (StringUtils.hasText(state)) {
            sb.append("&state=").append(urlEncode(state));
        }
        return sb.toString();
    }

    private List<String> parseRedirectUris(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object item : list) {
            String value = stringField(item);
            if (StringUtils.hasText(value)) {
                result.add(value.trim());
            }
        }
        return new ArrayList<>(result);
    }

    private List<String> readList(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String writeList(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化 OAuth 列表失败", ex);
        }
    }

    private static String normalizeBaseUrl(String baseUrl) {
        return baseUrl == null ? "http://127.0.0.1:8080" : baseUrl.trim().replaceAll("/+$", "");
    }

    private static String stringField(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public static class OAuthErrorException extends RuntimeException {
        private final String error;

        public OAuthErrorException(String error, String description) {
            super(description);
            this.error = error;
        }

        public String getError() {
            return error;
        }
    }
}
