package cn.aslight.workhub.controller.mcp;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.mcp.McpOAuthAuthorizeContextResponse;
import cn.aslight.workhub.model.mcp.McpOAuthAuthorizeDecisionRequest;
import cn.aslight.workhub.model.mcp.McpOAuthAuthorizeDecisionResponse;
import cn.aslight.workhub.service.mcp.McpGovernanceConfigService;
import cn.aslight.workhub.service.mcp.McpIdentityProvider;
import cn.aslight.workhub.service.mcp.McpOAuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WorkHub 自建 MCP 标准 OAuth 2.1 授权端点（RFC 9728 / RFC 8414 / RFC 7591 / PKCE S256）。
 *
 * <p>默认内置自适应同源 HTML 授权登录页：内网仅暴露 8080 IP+端口、不经前端反代时也能完成完整浏览器登录授权；
 * 同时支持前端已登录用户通过 /api/mcp/oauth/authorize/* 免输密码一键同意。</p>
 */
@RestController
public class McpOAuthController {

    private final McpOAuthService oauthService;
    private final McpGovernanceConfigService governanceConfigService;
    private final String externalAuthorizePageUrl;

    @Autowired
    public McpOAuthController(McpOAuthService oauthService,
                              McpGovernanceConfigService governanceConfigService,
                              @Value("${workhub.mcp.oauth.authorize-page-url:}") String externalAuthorizePageUrl) {
        this.oauthService = oauthService;
        this.governanceConfigService = governanceConfigService;
        this.externalAuthorizePageUrl = externalAuthorizePageUrl == null ? "" : externalAuthorizePageUrl.trim();
    }

    @GetMapping(value = {"/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/**"},
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> protectedResourceMetadata(HttpServletRequest request) {
        return oauthService.protectedResourceMetadata(governanceConfigService.resolveBaseUrl(request));
    }

    @GetMapping(value = "/.well-known/oauth-authorization-server", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> authorizationServerMetadata(HttpServletRequest request) {
        return oauthService.authorizationServerMetadata(governanceConfigService.resolveBaseUrl(request));
    }

    @PostMapping(value = "/oauth2/register", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> registerClient(@RequestBody Map<String, Object> body) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(oauthService.registerClient(body));
        } catch (IllegalArgumentException ex) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_client_metadata", ex.getMessage());
        }
    }

    @GetMapping(value = "/oauth2/authorize", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> authorizePage(
            @RequestParam(name = "client_id") String clientId,
            @RequestParam(name = "redirect_uri") String redirectUri,
            @RequestParam(name = "response_type", defaultValue = "code") String responseType,
            @RequestParam(name = "scope", required = false, defaultValue = "mcp:read") String scope,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "code_challenge") String codeChallenge,
            @RequestParam(name = "code_challenge_method", required = false, defaultValue = "S256") String codeChallengeMethod,
            @RequestParam(name = "resource", required = false) String resource) {
        if (!"code".equals(responseType)) {
            return ResponseEntity.badRequest().contentType(MediaType.TEXT_HTML)
                    .body(renderSimpleErrorPage("仅支持 response_type=code 的 OAuth 2.1 授权码流程"));
        }
        try {
            McpOAuthAuthorizeContextResponse context = oauthService.buildAuthorizeContext(clientId, redirectUri, scope, state, null);
            if (StringUtils.hasText(externalAuthorizePageUrl)) {
                String target = buildFrontendAuthorizeUrl(externalAuthorizePageUrl, clientId, redirectUri, scope, state,
                        codeChallenge, codeChallengeMethod, resource);
                return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target)).build();
            }
            String html = renderAuthorizeHtml(context, codeChallenge, codeChallengeMethod, resource, null);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(html);
        } catch (Exception ex) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .body(renderSimpleErrorPage(ex.getMessage()));
        }
    }

    @PostMapping(value = "/oauth2/authorize/decision", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<String> submitAuthorizeForm(
            @RequestParam(name = "client_id") String clientId,
            @RequestParam(name = "redirect_uri") String redirectUri,
            @RequestParam(name = "scope", required = false, defaultValue = "mcp:read") String scope,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "code_challenge") String codeChallenge,
            @RequestParam(name = "code_challenge_method", required = false, defaultValue = "S256") String codeChallengeMethod,
            @RequestParam(name = "resource", required = false) String resource,
            @RequestParam(name = "decision", defaultValue = "approve") String decision,
            @RequestParam(name = "username", required = false) String username,
            @RequestParam(name = "password", required = false) String password,
            HttpServletRequest request) {
        boolean approved = "approve".equalsIgnoreCase(decision);
        try {
            String redirect = oauthService.authenticateAndAuthorize(
                    clientId, redirectUri, scope, state, codeChallenge, codeChallengeMethod, resource,
                    approved,
                    new McpIdentityProvider.AuthCredentials(username, password, null),
                    clientIp(request),
                    request.getHeader("User-Agent")
            );
            return ResponseEntity.status(HttpStatus.FOUND)
                    .cacheControl(CacheControl.noStore())
                    .location(URI.create(redirect))
                    .build();
        } catch (Exception ex) {
            try {
                McpOAuthAuthorizeContextResponse context = oauthService.buildAuthorizeContext(clientId, redirectUri, scope, state, null);
                String html = renderAuthorizeHtml(context, codeChallenge, codeChallengeMethod, resource, ex.getMessage());
                return ResponseEntity.status(HttpStatus.OK)
                        .cacheControl(CacheControl.noStore())
                        .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                        .body(html);
            } catch (Exception fatal) {
                return ResponseEntity.badRequest()
                        .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                        .body(renderSimpleErrorPage(ex.getMessage()));
            }
        }
    }

    @PostMapping(value = "/oauth2/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> tokenForm(
            @RequestParam(name = "grant_type") String grantType,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "redirect_uri", required = false) String redirectUri,
            @RequestParam(name = "client_id", required = false) String clientId,
            @RequestParam(name = "client_secret", required = false) String clientSecret,
            @RequestParam(name = "code_verifier", required = false) String codeVerifier,
            @RequestParam(name = "refresh_token", required = false) String refreshToken,
            HttpServletRequest request) {
        return handleTokenExchange(grantType, code, redirectUri, clientId, clientSecret, codeVerifier, refreshToken, request);
    }

    @PostMapping(value = "/oauth2/token", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> tokenJson(@RequestBody Map<String, Object> body,
                                                         HttpServletRequest request) {
        return handleTokenExchange(
                str(body.get("grant_type")),
                str(body.get("code")),
                str(body.get("redirect_uri")),
                str(body.get("client_id")),
                str(body.get("client_secret")),
                str(body.get("code_verifier")),
                str(body.get("refresh_token")),
                request
        );
    }

    @PostMapping(value = "/oauth2/revoke", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> revokeForm(@RequestParam(name = "token", required = false) String token) {
        oauthService.revokeRawToken(token);
        return ResponseEntity.ok().build();
    }

    @PostMapping(value = "/oauth2/revoke", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> revokeJson(@RequestBody Map<String, Object> body) {
        oauthService.revokeRawToken(body == null ? null : str(body.get("token")));
        return ResponseEntity.ok().build();
    }

    /** 前端已登录用户的授权确认页上下文。 */
    @GetMapping("/api/mcp/oauth/authorize/context")
    public ApiResponse<McpOAuthAuthorizeContextResponse> authorizeContext(
            @RequestParam(name = "client_id") String clientId,
            @RequestParam(name = "redirect_uri") String redirectUri,
            @RequestParam(name = "scope", required = false, defaultValue = "mcp:read") String scope,
            @RequestParam(name = "state", required = false) String state,
            Authentication authentication) {
        return ApiResponse.success(oauthService.buildAuthorizeContext(
                clientId, redirectUri, scope, state, authentication == null ? null : authentication.getName()));
    }

    /** 前端已登录用户一键同意或拒绝 OAuth 授权。 */
    @PostMapping("/api/mcp/oauth/authorize/decision")
    public ApiResponse<McpOAuthAuthorizeDecisionResponse> authorizeDecision(
            @RequestBody McpOAuthAuthorizeDecisionRequest request,
            Authentication authentication,
            HttpServletRequest servletRequest) {
        String redirect = oauthService.authorizeLoggedInUser(
                authentication == null ? null : authentication.getName(),
                request.clientId(),
                request.redirectUri(),
                request.scope(),
                request.state(),
                request.codeChallenge(),
                request.codeChallengeMethod(),
                request.resource(),
                request.approved(),
                clientIp(servletRequest)
        );
        return ApiResponse.success(new McpOAuthAuthorizeDecisionResponse(redirect));
    }

    private ResponseEntity<Map<String, Object>> handleTokenExchange(String grantType,
                                                                    String code,
                                                                    String redirectUri,
                                                                    String clientId,
                                                                    String clientSecret,
                                                                    String codeVerifier,
                                                                    String refreshToken,
                                                                    HttpServletRequest request) {
        try {
            Map<String, Object> payload = oauthService.exchangeToken(
                    grantType, code, redirectUri, clientId, clientSecret, codeVerifier, refreshToken, clientIp(request));
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.PRAGMA, "no-cache")
                    .body(payload);
        } catch (McpOAuthService.OAuthErrorException ex) {
            return oauthError(HttpStatus.BAD_REQUEST, ex.getError(), ex.getMessage());
        } catch (Exception ex) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_request", ex.getMessage());
        }
    }

    private ResponseEntity<Map<String, Object>> oauthError(HttpStatus status, String error, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("error_description", description == null ? error : description);
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    private String renderAuthorizeHtml(McpOAuthAuthorizeContextResponse ctx,
                                       String codeChallenge,
                                       String codeChallengeMethod,
                                       String resource,
                                       String errorMessage) {
        String clientName = HtmlUtils.htmlEscape(ctx.clientName() == null ? ctx.clientId() : ctx.clientName());
        String clientTierLabel = "EXTERNAL_CLOUD_AI".equals(ctx.clientTier())
                ? "外部云端 AI（将强制应用响应脱敏与云端放行清单）"
                : "内网 / 本地 AI 客户端（将应用角色只读权限与强制脱敏）";
        String banner = !ctx.externalMcpEnabled()
                ? "<div class=\"alert error\">管理员尚未开启「外部 MCP 开放总开关」，当前无法完成授权。</div>"
                : (StringUtils.hasText(errorMessage)
                ? "<div class=\"alert error\">" + HtmlUtils.htmlEscape(errorMessage) + "</div>"
                : "");
        String disabledAttr = ctx.externalMcpEnabled() ? "" : " disabled";
        return """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>WorkHub MCP 授权登录</title>
                  <style>
                    * { box-sizing: border-box; }
                    body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", sans-serif;
                           background: linear-gradient(180deg, #ecfeff 0%%, #eff6ff 100%%); min-height: 100vh;
                           display: flex; align-items: center; justify-content: center; padding: 20px; color: #0f172a; }
                    .card { width: 100%%; max-width: 460px; background: #fff; border-radius: 16px;
                            box-shadow: 0 12px 32px rgba(15, 23, 42, 0.08); padding: 28px; }
                    .badge { display: inline-block; padding: 4px 10px; border-radius: 999px;
                             background: rgba(15, 118, 110, 0.1); color: #0f766e; font-size: 12px; font-weight: 700; }
                    h1 { margin: 14px 0 6px; font-size: 22px; }
                    .desc { color: #475569; font-size: 14px; line-height: 1.6; margin: 0 0 16px; }
                    .scope-box { background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 10px; padding: 12px 14px; margin-bottom: 16px; font-size: 13px; }
                    .scope-box div { margin: 4px 0; }
                    .alert.error { background: #fef2f2; border: 1px solid #fecaca; color: #b91c1c; border-radius: 10px;
                                   padding: 10px 12px; font-size: 13px; margin-bottom: 14px; }
                    label { display: block; font-size: 13px; font-weight: 600; margin: 10px 0 6px; color: #334155; }
                    input[type="text"], input[type="password"] {
                      width: 100%%; padding: 10px 12px; border: 1px solid #cbd5e1; border-radius: 8px; font-size: 14px;
                    }
                    .actions { display: flex; gap: 10px; margin-top: 18px; }
                    button { flex: 1; padding: 11px 14px; border-radius: 8px; font-size: 14px; font-weight: 600; cursor: pointer; border: none; }
                    .btn-primary { background: #0f766e; color: #fff; }
                    .btn-primary:disabled { background: #94a3b8; cursor: not-allowed; }
                    .btn-cancel { background: #f1f5f9; color: #334155; }
                    .wecom-hint { margin-top: 14px; text-align: center; font-size: 12px; color: #64748b; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <span class="badge">WORKHUB OAUTH 2.1</span>
                    <h1>授权 AI 访问企业能力</h1>
                    <p class="desc">AI 客户端 <strong>%s</strong> 申请以你的 WorkHub 身份访问受控只读能力。</p>
                    <div class="scope-box">
                      <div><strong>客户端等级：</strong>%s</div>
                      <div><strong>权限策略：</strong>按你所属角色在后台配置的 MCP 能力分组与业务线范围自动收敛</div>
                      <div><strong>安全保障：</strong>默认关闭写操作、外部响应强制脱敏、高风险动作需独立人工二次确认</div>
                    </div>
                    %s
                    <form method="post" action="/oauth2/authorize/decision">
                      <input type="hidden" name="client_id" value="%s" />
                      <input type="hidden" name="redirect_uri" value="%s" />
                      <input type="hidden" name="scope" value="%s" />
                      <input type="hidden" name="state" value="%s" />
                      <input type="hidden" name="code_challenge" value="%s" />
                      <input type="hidden" name="code_challenge_method" value="%s" />
                      <input type="hidden" name="resource" value="%s" />
                      <label for="username">WorkHub 用户名</label>
                      <input id="username" name="username" type="text" autocomplete="username" placeholder="请输入 WorkHub 账号" required />
                      <label for="password">密码</label>
                      <input id="password" name="password" type="password" autocomplete="current-password" placeholder="请输入密码" required />
                      <div class="actions">
                        <button type="submit" name="decision" value="deny" class="btn-cancel" formnovalidate>拒绝</button>
                        <button type="submit" name="decision" value="approve" class="btn-primary"%s>登录并同意授权</button>
                      </div>
                    </form>
                    <div class="wecom-hint">当前登录源：WorkHub 账号密码（已预留企业微信自建应用扫码平替接口）</div>
                  </div>
                </body>
                </html>
                """.formatted(
                clientName,
                HtmlUtils.htmlEscape(clientTierLabel),
                banner,
                HtmlUtils.htmlEscape(ctx.clientId()),
                HtmlUtils.htmlEscape(ctx.redirectUri()),
                HtmlUtils.htmlEscape(ctx.scope() == null ? "mcp:read" : ctx.scope()),
                HtmlUtils.htmlEscape(ctx.state() == null ? "" : ctx.state()),
                HtmlUtils.htmlEscape(codeChallenge == null ? "" : codeChallenge),
                HtmlUtils.htmlEscape(codeChallengeMethod == null ? "S256" : codeChallengeMethod),
                HtmlUtils.htmlEscape(resource == null ? "" : resource),
                disabledAttr
        );
    }

    private String renderSimpleErrorPage(String message) {
        return """
                <!DOCTYPE html><html lang="zh-CN"><head><meta charset="UTF-8"><title>授权失败</title></head>
                <body style="font-family:sans-serif;padding:40px;color:#0f172a;">
                <h2>WorkHub MCP 授权请求无效</h2>
                <p style="color:#b91c1c;">%s</p>
                </body></html>
                """.formatted(HtmlUtils.htmlEscape(message == null ? "参数错误" : message));
    }

    private String buildFrontendAuthorizeUrl(String basePage,
                                             String clientId,
                                             String redirectUri,
                                             String scope,
                                             String state,
                                             String codeChallenge,
                                             String codeChallengeMethod,
                                             String resource) {
        StringBuilder sb = new StringBuilder(basePage);
        sb.append(basePage.contains("?") ? "&" : "?")
                .append("client_id=").append(urlEncode(clientId))
                .append("&redirect_uri=").append(urlEncode(redirectUri))
                .append("&scope=").append(urlEncode(scope == null ? "mcp:read" : scope))
                .append("&code_challenge=").append(urlEncode(codeChallenge))
                .append("&code_challenge_method=").append(urlEncode(codeChallengeMethod == null ? "S256" : codeChallengeMethod));
        if (StringUtils.hasText(state)) {
            sb.append("&state=").append(urlEncode(state));
        }
        if (StringUtils.hasText(resource)) {
            sb.append("&resource=").append(urlEncode(resource));
        }
        return sb.toString();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private String clientIp(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
