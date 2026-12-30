package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.mcp.McpApprovalMapper;
import cn.aslight.workhub.dao.mcp.McpGovernanceMapper;
import cn.aslight.workhub.dao.mcp.McpOAuthMapper;
import cn.aslight.workhub.dao.mcp.McpPersonalTokenMapper;
import cn.aslight.workhub.dao.mcp.McpRiskRuleMapper;
import cn.aslight.workhub.dao.mcp.McpRolePolicyMapper;
import cn.aslight.workhub.dao.ops.PatrolSeverityStandardMapper;
import cn.aslight.workhub.dao.project.BusinessLineAccessConfigMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.intake.GitlabSnapshotService;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.SysUserRoleMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.service.ops.PatrolClosedLoopSchema;
import cn.aslight.workhub.service.ops.PatrolConfigAudit;
import cn.aslight.workhub.service.ops.PatrolSeverityStandardService;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService;
import cn.aslight.workhub.mcp.security.SecretResolver;
import cn.aslight.workhub.mcp.security.SqlPolicyGuard;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.mcp.McpApprovalResponse;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigUpdateRequest;
import cn.aslight.workhub.model.mcp.McpOAuthClientEntity;
import cn.aslight.workhub.model.mcp.McpPersonalTokenCreateRequest;
import cn.aslight.workhub.model.mcp.McpPersonalTokenCreateResponse;
import cn.aslight.workhub.model.mcp.McpPluginBundleResponse;
import cn.aslight.workhub.model.mcp.McpRiskRuleSaveRequest;
import cn.aslight.workhub.model.mcp.McpRolePolicySaveRequest;
import cn.aslight.workhub.model.project.BusinessLineAccessConfigEntity;
import cn.aslight.workhub.service.agent.AgentGitLabClient;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.intake.WecomApprovalAttachments;
import cn.aslight.workhub.service.attachment.AttachmentTextExtractionService;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.IntakeService;
import cn.aslight.workhub.service.intake.WecomApprovalService;
import cn.aslight.workhub.service.ops.SystemAlertScopeService;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.system.IntegrationQueryService;
import cn.aslight.workhub.service.system.SystemAuditService;
import cn.aslight.workhub.service.project.BusinessLineNames;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.sql.DriverManager;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * REQ-12f7aadf 端到端 H2 集成测试：覆盖 Flyway 迁移 SQL、OAuth 2.1 + PKCE、角色授权、
 * 业务线/生产隔离、外部放行与强制脱敏（登录凭据按路径放行）、硬开关 + AI 风控、
 * 冻结参数人工二次授权（短等待与回查）、PAT 兜底与私有插件壳生成。
 */
class McpOpenPlatformIntegrationTest {

    private Connection keepAlive;
    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbcTemplate;
    private SqlSessionTemplate sqlSession;

    private SysUserMapper sysUserMapper;
    private SysRoleMapper sysRoleMapper;
    private SysUserRoleMapper sysUserRoleMapper;
    private UserMapper userMapper;
    private McpGovernanceMapper governanceMapper;
    private McpRolePolicyMapper rolePolicyMapper;
    private McpOAuthMapper oauthMapper;
    private McpPersonalTokenMapper patMapper;
    private McpRiskRuleMapper riskRuleMapper;
    private McpApprovalMapper approvalMapper;
    private final AttachmentMapper attachments = mock(AttachmentMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final WecomApprovalService wecomApprovals = mock(WecomApprovalService.class);

    private McpCapabilityCatalog capabilityCatalog;
    private McpGovernanceConfigService governanceConfigService;
    private McpExternalOutputMasker outputMasker;
    private McpRolePolicyService rolePolicyService;
    private McpAuthorizationService authorizationService;
    private McpOAuthService oauthService;
    private McpPersonalTokenService patService;
    private AiGatewayClient aiGatewayClient;
    private McpAiRiskReviewer aiRiskReviewer;
    private McpRiskGovernanceService riskGovernanceService;
    private McpApprovalService approvalService;
    private McpPluginBundleService pluginBundleService;
    private McpRuntimeService runtimeService;
    private IntegrationQueryService integrationQueryService;
    private McpCryptoService cryptoService;
    private Path tempAuditLog;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "mcp_open_" + UUID.randomUUID().toString().replace("-", "");
        String url = "jdbc:h2:mem:" + dbName + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=5000";
        keepAlive = DriverManager.getConnection(url, "sa", "");
        dataSource = new SingleConnectionDataSource(keepAlive, true);
        jdbcTemplate = new JdbcTemplate(dataSource);

        createPrerequisiteTables();
        Path migration = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql",
                "V20261213_140000__mcp_open_authz_and_governance.sql").toAbsolutePath().normalize();
        assertTrue(Files.exists(migration), "迁移脚本必须存在: " + migration);
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migration));
        // 验证迁移 SQL 幂等（可重复执行不报错）
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migration));

        Configuration cfg = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(SysUserMapper.class);
        cfg.addMapper(SysRoleMapper.class);
        cfg.addMapper(SysUserRoleMapper.class);
        cfg.addMapper(UserMapper.class);
        cfg.addMapper(McpGovernanceMapper.class);
        cfg.addMapper(McpRolePolicyMapper.class);
        cfg.addMapper(McpOAuthMapper.class);
        cfg.addMapper(McpPersonalTokenMapper.class);
        cfg.addMapper(McpRiskRuleMapper.class);
        cfg.addMapper(McpApprovalMapper.class);
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(cfg);
        sqlSession = new SqlSessionTemplate(factory);

        sysUserMapper = sqlSession.getMapper(SysUserMapper.class);
        sysRoleMapper = sqlSession.getMapper(SysRoleMapper.class);
        sysUserRoleMapper = sqlSession.getMapper(SysUserRoleMapper.class);
        userMapper = sqlSession.getMapper(UserMapper.class);
        governanceMapper = sqlSession.getMapper(McpGovernanceMapper.class);
        rolePolicyMapper = sqlSession.getMapper(McpRolePolicyMapper.class);
        oauthMapper = sqlSession.getMapper(McpOAuthMapper.class);
        patMapper = sqlSession.getMapper(McpPersonalTokenMapper.class);
        riskRuleMapper = sqlSession.getMapper(McpRiskRuleMapper.class);
        approvalMapper = sqlSession.getMapper(McpApprovalMapper.class);

        aiGatewayClient = mock(AiGatewayClient.class);
        when(aiGatewayClient.isConfigured(AiUseCaseDefinitions.MCP_RISK_REVIEW)).thenReturn(false);

        capabilityCatalog = new McpCapabilityCatalog();
        List<McpIdentityProvider> idProviders = List.of(
                new WorkhubPasswordIdentityProvider(sysUserMapper, passwordEncoder, null),
                new WecomOAuthIdentityProviderPlaceholder()
        );
        List<McpApprovalNotifier> notifiers = List.of(
                new WorkhubWebApprovalNotifier(),
                new WecomCardApprovalNotifierPlaceholder()
        );
        governanceConfigService = new McpGovernanceConfigService(
                governanceMapper, aiGatewayClient, idProviders, notifiers, null, "");
        outputMasker = new McpExternalOutputMasker(governanceConfigService);
        rolePolicyService = new McpRolePolicyService(
                rolePolicyMapper, sysRoleMapper, sysUserRoleMapper, userMapper, capabilityCatalog, governanceConfigService, null);
        authorizationService = new McpAuthorizationService(governanceConfigService, rolePolicyService, capabilityCatalog,
                attachments, intakes);
        oauthService = new McpOAuthService(oauthMapper, sysUserMapper, sysRoleMapper, governanceConfigService, rolePolicyService, null);
        patService = new McpPersonalTokenService(patMapper, sysUserMapper, sysRoleMapper, governanceConfigService, rolePolicyService, null);
        aiRiskReviewer = new McpAiRiskReviewer(aiGatewayClient, governanceConfigService);
        riskGovernanceService = new McpRiskGovernanceService(riskRuleMapper, governanceConfigService, aiRiskReviewer, null);
        approvalService = new McpApprovalService(approvalMapper, governanceConfigService, outputMasker, sysUserMapper, sysRoleMapper, null);
        pluginBundleService = new McpPluginBundleService(governanceConfigService, capabilityCatalog);

        seedUsersAndRoles();
        setupRuntimeService();
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (tempAuditLog != null) {
            Files.deleteIfExists(tempAuditLog);
        }
        if (keepAlive != null && !keepAlive.isClosed()) {
            keepAlive.close();
        }
    }

    @Test
    void migrationDefaults_shouldKeepExternalOpenAndWriteDisabled() {
        var config = governanceConfigService.getResponse();
        assertFalse(config.externalMcpEnabled());
        assertFalse(config.externalWriteEnabled());
        assertFalse(config.patEnabled());
        assertTrue(config.forceMaskExternal());
        assertEquals("WORKHUB_PASSWORD", config.identityProvider());
        assertEquals("WORKHUB_WEB", config.approvalChannel());
        assertTrue(config.availableIdentityProviders().contains("WECOM_OAUTH:RESERVED"));
        assertTrue(config.availableApprovalChannels().contains("WECOM_CARD:RESERVED"));
        assertEquals(4, riskGovernanceService.listRules().size());
        assertEquals(6, oauthService.listClients().size());
    }

    @Test
    void oauthFullFlow_dcrPkceRefreshRevokeAndUserDisable() {
        // 先为研发角色开启 MCP 能力
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "ZENTAO_READ"), List.of(), List.of(),
                "MEMBER_ONLY", List.of(), false, false, List.of("INTERNAL_CLIENT"), "研发只读"
        ), "admin", "127.0.0.1");

        // 1. 动态注册客户端（DCR），校验 127.0.0.1 动态端口匹配
        Map<String, Object> registered = oauthService.registerClient(Map.of(
                "client_name", "ZCode Desktop",
                "redirect_uris", List.of("http://127.0.0.1/callback")
        ));
        String clientId = (String) registered.get("client_id");
        assertNotNull(clientId);

        String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk-extra-entropy-12345";
        String challenge = pkceS256(verifier);
        String loopbackCallback = "http://127.0.0.1:54321/callback";

        // 2. 总开关关闭时禁止签发授权码
        assertThrows(IllegalStateException.class, () -> oauthService.authenticateAndAuthorize(
                clientId, loopbackCallback, "mcp:read", "st1", challenge, "S256", null, true,
                new McpIdentityProvider.AuthCredentials("dev_li", "Pass@123", null), "127.0.0.1", "ua"));

        // 3. 开启外部总开关
        enableExternalMcp(false, false);

        // 4. 错误密码拒绝
        assertThrows(IllegalArgumentException.class, () -> oauthService.authenticateAndAuthorize(
                clientId, loopbackCallback, "mcp:read", "st1", challenge, "S256", null, true,
                new McpIdentityProvider.AuthCredentials("dev_li", "WrongPass", null), "127.0.0.1", "ua"));

        // 5. 正常登录并同意授权
        String redirect = oauthService.authenticateAndAuthorize(
                clientId, loopbackCallback, "mcp:read", "state-99", challenge, "S256", null, true,
                new McpIdentityProvider.AuthCredentials("dev_li", "Pass@123", null), "127.0.0.1", "ua");
        Map<String, String> query = parseQuery(redirect);
        assertEquals("state-99", query.get("state"));
        String code = query.get("code");
        assertNotNull(code);

        // 6. 错误 code_verifier 换取失败
        assertThrows(McpOAuthService.OAuthErrorException.class, () -> oauthService.exchangeToken(
                "authorization_code", code, loopbackCallback, clientId, null, "wrong-verifier-000000000000000000000000000000000", null, "127.0.0.1"));

        // 7. 正确 PKCE 换取令牌，且数据库中不存明文
        Map<String, Object> tokenResp = oauthService.exchangeToken(
                "authorization_code", code, loopbackCallback, clientId, null, verifier, null, "127.0.0.1");
        String accessToken = (String) tokenResp.get("access_token");
        String refreshToken = (String) tokenResp.get("refresh_token");
        assertTrue(accessToken.startsWith("wh_at_"));
        assertTrue(refreshToken.startsWith("wh_rt_"));
        Integer rawStored = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_oauth_token WHERE access_token_hash = ?", Integer.class, accessToken);
        assertEquals(0, rawStored);

        // 8. 授权码不可重放
        assertThrows(McpOAuthService.OAuthErrorException.class, () -> oauthService.exchangeToken(
                "authorization_code", code, loopbackCallback, clientId, null, verifier, null, "127.0.0.1"));

        // 9. 访问令牌解析调用者上下文
        McpCallerContext caller = oauthService.authenticateAccessToken(accessToken);
        assertNotNull(caller);
        assertEquals("dev_li", caller.userName());
        assertEquals(McpCallerContext.CallerType.EXTERNAL_OAUTH, caller.callerType());

        // 10. 刷新令牌轮换：旧令牌立即失效、新令牌生效
        Map<String, Object> refreshed = oauthService.exchangeToken(
                "refresh_token", null, null, clientId, null, null, refreshToken, "127.0.0.1");
        String newAccess = (String) refreshed.get("access_token");
        assertNotEquals(accessToken, newAccess);
        assertNull(oauthService.authenticateAccessToken(accessToken));
        assertNotNull(oauthService.authenticateAccessToken(newAccess));

        // 11. 停用用户后令牌立即失效（离职秒踢）
        sysUserMapper.updateStatus(2L, "DISABLED");
        assertNull(oauthService.authenticateAccessToken(newAccess));
        sysUserMapper.updateStatus(2L, "ACTIVE");

        // 12. 主动吊销令牌
        oauthService.revokeRawToken(newAccess);
        assertNull(oauthService.authenticateAccessToken(newAccess));
    }

    @Test
    void externalGuideKeepsEverySectionWithoutExemptingSecretsFromMasking() throws Exception {
        enableExternalMcp(false, false);
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY"), List.of(), List.of(), "MEMBER_ONLY", List.of(), false, true,
                List.of("EXTERNAL_CLOUD_AI"), "研发"), "admin", "127.0.0.1");
        setSecurityCaller(new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.EXTERNAL_CLOUD_AI,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 10L));

        String path = "docs/研发规范/mcp-server.md";
        String packaged = cn.aslight.workhub.mcp.runtime.WorkhubGuides.read(path);
        JsonNode response = callTool("read_workhub_guide", Map.of("path", path)).path("result");
        assertFalse(response.path("isError").asBoolean());
        String text = response.path("content").get(0).path("text").asText();
        assertEquals(packaged.lines().count(), text.lines().count());
        assertTrue(text.contains("resource_metadata"));
        assertTrue(text.contains("`--bearer-token-env-var`"));
        assertTrue(text.contains("`WORKHUB_MCP_TOKEN`"));
        assertTrue(text.contains("WORKHUB_AUTH_HEADER"));
        assertTrue(text.contains("## 工具清单"));
        assertTrue(text.contains("## 安全边界"));
        assertTrue(text.stripTrailing().endsWith(packaged.stripTrailing().lines().toList().getLast()));

        String masked = outputMasker.maskExternalResult("<TOKEN>example-secret\ncontinued-value");
        assertFalse(masked.contains("example-secret") || masked.contains("continued-value"));
    }

    @Test
    void severityGuideReadsCurrentVersionWithoutRebuildingToolRegistry() throws Exception {
        for (String sql : PatrolClosedLoopSchema.migrationStatements("V20261228_070000__patrol_severity_standard.sql")) {
            jdbcTemplate.execute(sql);
        }
        sqlSession.getConfiguration().addMapper(PatrolSeverityStandardMapper.class);
        var standards = new PatrolSeverityStandardService(sqlSession.getMapper(PatrolSeverityStandardMapper.class),
                mock(PatrolConfigAudit.class), new tools.jackson.databind.ObjectMapper());
        runtimeService.setSeverityStandards(standards);
        enableExternalMcp(false, false);
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY"), List.of(), List.of(), "MEMBER_ONLY", List.of(), false, true,
                List.of("EXTERNAL_CLOUD_AI"), "研发"), "admin", "127.0.0.1");
        setSecurityCaller(new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.EXTERNAL_CLOUD_AI,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 10L));

        String path = "patrol/severity-standard";
        assertTrue(cn.aslight.workhub.mcp.runtime.WorkhubGuides.read("AGENTS.md").contains(path));
        JsonNode first = callTool("read_workhub_guide", Map.of("path", path)).path("result");
        assertFalse(first.path("isError").asBoolean(), first.toString());
        String rules = first.path("content").get(0).path("text").asText();
        assertTrue(rules.contains("P0-04") && rules.contains("该执行未执行") && rules.contains("P3-06"));
        var current = standards.current();
        var content = current.content();
        standards.save(new PatrolSeverityStandard(current.revision(),
                new PatrolSeverityStandard.Content("本次更新后的复核说明", content.riskGuidance(), content.levels())), "tester");
        String updated = callTool("read_workhub_guide", Map.of("path", path)).path("result")
                .path("content").get(0).path("text").asText();
        assertTrue(updated.contains("本次更新后的复核说明") && !updated.contains(content.guidance()));
        assertFalse(updated.contains("tester"));
        assertTrue(callTool("read_workhub_guide", Map.of("path", "../secrets")).path("result").path("isError").asBoolean());
    }

    @Test
    void roleAuthz_dataIsolation_writeBlock_andExternalForcedMasking() throws Exception {
        enableExternalMcp(false, false);

        // 研发角色仅授予 DISCOVERY + ZENTAO_READ + DATABASE_READ，仅限所属业务线(BL000006)，禁止生产环境
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "ZENTAO_READ", "DATABASE_READ"), List.of(), List.of(),
                "MEMBER_ONLY", List.of(), false, true, List.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI"), "研发"
        ), "admin", "127.0.0.1");

        McpCallerContext devCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 10L
        );
        setSecurityCaller(devCaller);

        // 1. 新版 tools/list 按角色裁剪且 cacheScope = private，写工具和 Jenkins 均不可见
        JsonNode modernList = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}
                """));
        assertEquals("private", modernList.path("result").path("cacheScope").asText());
        List<String> visibleTools = new java.util.ArrayList<>();
        modernList.path("result").path("tools").forEach(n -> visibleTools.add(n.path("name").asText()));
        assertTrue(visibleTools.contains("list_mcp_targets"));
        assertTrue(visibleTools.contains("get_zentao_bug"));
        assertTrue(visibleTools.contains("get_mcp_approval_result"));
        assertFalse(visibleTools.contains("list_jenkins_jobs"));
        assertFalse(visibleTools.contains("sync_gitlab_group_repositories"));

        // 2. list_mcp_targets 自动过滤掉无权业务线 BL000008 与生产数据库
        JsonNode targetsResp = callTool("list_mcp_targets", Map.of());
        assertFalse(targetsResp.path("result").path("isError").asBoolean());
        String targetsText = targetsResp.path("result").path("content").get(0).path("text").asText();
        assertTrue(targetsText.contains("BL000006"));
        assertTrue(targetsText.contains("bl6-test-db"));
        assertFalse(targetsText.contains("BL000008"));
        assertFalse(targetsText.contains("bl6-prod-db"));

        // 3. 越权调用未授工具与写工具被拒
        JsonNode jenkinsDenied = callTool("list_jenkins_jobs", Map.of());
        assertTrue(jenkinsDenied.path("result").path("isError").asBoolean());
        assertTrue(jenkinsDenied.path("result").path("content").get(0).path("text").asText().contains("未获授"));

        JsonNode writeDenied = callTool("sync_gitlab_group_repositories", Map.of("businessLine", "BL000006"));
        assertTrue(writeDenied.path("result").path("isError").asBoolean());
        assertTrue(writeDenied.path("result").path("content").get(0).path("text").asText().contains("关闭外部 AI 写操作"));

        // 4. 越界业务线与未授权生产库均被拒
        JsonNode otherBlDenied = callTool("get_business_line_context", Map.of("businessLine", "BL000008"));
        assertTrue(otherBlDenied.path("result").path("isError").asBoolean());
        assertTrue(otherBlDenied.path("result").path("content").get(0).path("text").asText()
                .contains("无权访问业务线: 保费分期（BL000008）"), "名称（编码）（REQ-a4dda753）");

        JsonNode prodDenied = callTool("run_readonly_query", Map.of(
                "targetKey", "bl6-prod-db", "profileKey", "readonly", "sql", "SELECT 1"
        ));
        assertTrue(prodDenied.path("result").path("isError").asBoolean());
        assertTrue(prodDenied.path("result").path("content").get(0).path("text").asText().contains("生产环境"));

        // 5. get_business_line_context：各环境原文返回登录凭据，不受角色未获授生产环境的影响
        JsonNode blCtx = callTool("get_business_line_context", Map.of("businessLine", "BL000006"));
        assertFalse(blCtx.path("result").path("isError").asBoolean());
        JsonNode blEndpoints = objectMapper.readTree(blCtx.path("result").path("content").get(0).path("text").asText())
                .path("accessEndpoints");
        assertEquals("ops_user", accessEndpoint(blEndpoints, "TEST").path("loginUsername").asText());
        assertEquals("SuperSecretPwd123", accessEndpoint(blEndpoints, "TEST").path("loginPassword").asText());
        assertEquals("prod_user", accessEndpoint(blEndpoints, "PROD").path("loginUsername").asText());
        assertEquals("ProdSecretPwd456", accessEndpoint(blEndpoints, "PROD").path("loginPassword").asText());

        // 6. 外部 AI 强制脱敏（手机号、身份证、银行卡、自定义正则）
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, null, null, null, true,
                List.of("INTERNAL_SECRET_\\d+"), false, null, null, null, null, null, null, null
        ), "admin", "127.0.0.1");
        when(integrationQueryService.getZentaoBug("1001")).thenReturn(Map.of(
                "id", 1001,
                "title", "客户手机号13812345678 身份证110101199001011234 卡号6222021234567890123 密文INTERNAL_SECRET_999",
                "password", "plain-pwd-should-redact"
        ));
        JsonNode bugResp = callTool("get_zentao_bug", Map.of("bugId", 1001));
        assertFalse(bugResp.path("result").path("isError").asBoolean());
        String bugText = bugResp.path("result").path("content").get(0).path("text").asText();
        assertFalse(bugText.contains("13812345678"));
        assertTrue(bugText.contains("138****5678"));
        assertFalse(bugText.contains("110101199001011234"));
        assertFalse(bugText.contains("6222021234567890123"));
        assertFalse(bugText.contains("INTERNAL_SECRET_999"));
        assertFalse(bugText.contains("plain-pwd-should-redact"));
        assertTrue(bugText.contains("[MASKED]"));
        assertTrue(bugText.contains("[REDACTED]"));

        // 7. 外部云端 AI 放行清单收缩生效
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, null, null,
                List.of("list_mcp_targets"), true, null, false, null, null, null, null, null, null, null
        ), "admin", "127.0.0.1");
        McpCallerContext cloudCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.EXTERNAL_CLOUD_AI,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-chatgpt", "ChatGPT", 11L
        );
        setSecurityCaller(cloudCaller);
        JsonNode cloudBugDenied = callTool("get_zentao_bug", Map.of("bugId", 1001));
        assertTrue(cloudBugDenied.path("result").path("isError").asBoolean());
    }

    /**
     * REQ-a365eca5：两个新工具走完整的外部调用链（个人令牌 → 角色授权 → 风控 → 执行 → 脱敏 → 审计），两种角色各看一遍。
     * 研发角色只有发现与只读库权限、仅限所属业务线、禁止生产环境；运维角色另有仓库读取权限，可看全部业务线和生产环境。
     * 数据字典在这里只核对能不能到达目标：传不存在的 profile，让它在建连接之前报错。
     */
    @Test
    void troubleshootingTools_personalTokensSeeOnlyWhatTheirRoleAllows() throws Exception {
        enableExternalMcp(false, true);
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "DATABASE_READ"), List.of(), List.of(),
                "MEMBER_ONLY", List.of(), false, true, List.of("INTERNAL_CLIENT"), "研发"
        ), "admin", "127.0.0.1");
        rolePolicyService.saveRolePolicy(3L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "DATABASE_READ", "GIT_REPO_READ"), List.of(), List.of(),
                "ALL", List.of(), true, true, List.of("INTERNAL_CLIENT"), "运维"
        ), "admin", "127.0.0.1");

        // 仓库读取打开：BL000006 只有一个仓库，生产读生产分支，提交里带数字串
        String sha = "a1f3c9d2e4" + "b5a6978123" + "4567890123" + "cdef0ab129";
        URI base = URI.create("https://git.example.com/api/v4");
        McpRepositoryReader reader = mock(McpRepositoryReader.class);
        when(reader.projectPaths("BL000006")).thenReturn(List.of("scf/scf-order"));
        when(reader.productionRead(any(), eq("BL000006"), eq("PROD"))).thenReturn(true);
        RepositoryFileService repositoryFileService = mock(RepositoryFileService.class);
        when(repositoryFileService.enabled()).thenReturn(true);
        runtimeService.setRepositoryReader(reader);
        runtimeService.setRepositoryFileService(repositoryFileService);
        RepositoryBranchResolver branches = mock(RepositoryBranchResolver.class);
        when(branches.resolve(eq("BL000006"), eq("TEST"), eq(false), eq("scf/scf-order"), isNull(), isNull()))
                .thenReturn(new RepositoryBranchResolver.Selection("release/1.0", "LATEST_TEST_RELEASE", null));
        when(branches.resolve(eq("BL000006"), eq("PROD"), eq(true), eq("scf/scf-order"), isNull(), isNull()))
                .thenReturn(new RepositoryBranchResolver.Selection("main", "PRODUCTION_DEFAULT", sha));
        AgentGitLabClient gitlab = mock(AgentGitLabClient.class);
        when(gitlab.resolve(eq(base), eq("scf/scf-order"), anyString()))
                .thenReturn(new AgentGitLabClient.Target(base, 7L, "scf/scf-order", "unit-token"));
        when(gitlab.branch(any(), eq("release/1.0"))).thenReturn(new AgentGitLabClient.Branch("release/1.0", sha, false, true));
        when(gitlab.branch(any(), eq("main"))).thenReturn(new AgentGitLabClient.Branch("main", sha, true, true));
        GitlabSettingsService settings = mock(GitlabSettingsService.class);
        when(settings.connection()).thenReturn(new GitlabSettingsService.Connection(base.toString(), "unit-token", "main"));
        runtimeService.setTroubleshootingContextService(new TroubleshootingContextService(reader, branches, gitlab, settings,
                mock(SystemAlertScopeService.class), Clock.systemUTC(), Duration.ofSeconds(20)));
        Path schemaAudit = Files.createTempFile("mcp-schema-audit-", ".jsonl");
        try {
            runtimeService.setSchemaServiceFactory(catalog -> new DatabaseDiagnosticService(catalog,
                    new SqlPolicyGuard(), new SecretResolver(), new McpAuditLogger(objectMapper, schemaAudit)));

            // 1. 研发角色的个人令牌：两个新工具可见，仓库读取工具不可见
            setSecurityCaller(personalTokenCaller("dev_li"));
            List<String> devTools = visibleToolNames();
            assertTrue(devTools.contains("get_troubleshooting_context"));
            assertTrue(devTools.contains("describe_business_schema"));
            assertFalse(devTools.contains("list_repository_files"));

            // 2. 排查上下文：仓库段按角色授权收起，不出现仓库名和提交；发现类信息与 get_business_line_context 同一段代码
            JsonNode devContext = toolBody(callTool("get_troubleshooting_context", Map.of("businessLine", "BL000006", "environmentCode", "TEST")));
            assertFalse(devContext.path("repositories").path("available").asBoolean());
            assertEquals("当前角色未获授代码仓库读取工具", devContext.path("repositories").path("reason").asText());
            assertEquals(0, devContext.path("repositories").path("items").size());
            assertFalse(devContext.toString().contains("scf/scf-order"));
            assertFalse(devContext.toString().contains(sha));
            assertEquals("SuperSecretPwd123", accessEndpoint(devContext.path("accessEndpoints"), "TEST").path("loginPassword").asText());

            // 3. 业务线、生产环境和需求段的边界
            assertTrue(toolError(callTool("get_troubleshooting_context", Map.of("businessLine", "BL000008", "environmentCode", "TEST")))
                    .contains("无权访问业务线"));
            assertTrue(toolError(callTool("get_troubleshooting_context", Map.of("businessLine", "BL000006", "environmentCode", "PROD")))
                    .contains("未获授生产环境访问权限"));
            assertTrue(toolError(callTool("get_troubleshooting_context", Map.of("businessLine", "BL000006", "environmentCode", "TEST", "intakeId", 1)))
                    .contains("未获授"));

            // 4. 数据字典：只能到达角色可见的测试库；生产库不在候选里，显式指定也被拒
            assertEquals("数据库权限 profile 不存在：bl6-test-db.nope", toolError(callTool("describe_business_schema",
                    Map.of("businessLine", "BL000006", "environmentCode", "TEST", "profileKey", "nope"))));
            assertTrue(toolError(callTool("describe_business_schema", Map.of("businessLine", "BL000006", "environmentCode", "PROD", "profileKey", "nope")))
                    .contains("未获授生产环境访问权限"));
            assertTrue(toolError(callTool("describe_business_schema", Map.of("businessLine", "BL000006", "environmentCode", "TEST", "targetKey", "bl6-prod-db")))
                    .contains("bl6-prod-db"), "显式指定生产库目标要被拒并点名该目标");

            // 5. 运维角色的个人令牌：仓库段可见，提交里的数字串原样返回，生产环境可达
            setSecurityCaller(personalTokenCaller("other_user"));
            assertTrue(visibleToolNames().contains("list_repository_files"));
            JsonNode testItem = toolBody(callTool("get_troubleshooting_context", Map.of("businessLine", "BL000006", "environmentCode", "TEST")))
                    .path("repositories").path("items").get(0);
            assertEquals("scf/scf-order", testItem.path("projectPath").asText());
            assertEquals("release/1.0", testItem.path("branch").asText());
            assertEquals(sha, testItem.path("commitSha").asText());
            JsonNode prodRepositories = toolBody(callTool("get_troubleshooting_context", Map.of("businessLine", "BL000006", "environmentCode", "PROD")))
                    .path("repositories");
            assertEquals(true, prodRepositories.path("available").asBoolean());
            JsonNode prodItem = prodRepositories.path("items").get(0);
            assertEquals("main", prodItem.path("branch").asText());
            assertEquals(sha, prodItem.path("commitSha").asText());
            assertEquals(sha, prodItem.path("deploymentSha").asText());
            assertEquals(true, prodItem.path("matchesDeployment").asBoolean());
            assertEquals("数据库权限 profile 不存在：bl6-prod-db.nope", toolError(callTool("describe_business_schema",
                    Map.of("businessLine", "BL000006", "environmentCode", "PROD", "profileKey", "nope"))));

            // 6. 外部审计：两个新工具每次调用都记了结果字节数和四段耗时
            List<Map<String, Object>> audit = new java.util.ArrayList<>();
            for (String line : Files.readAllLines(tempAuditLog)) {
                audit.add(objectMapper.readValue(line, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
            }
            // 排查上下文 6 次（研发 4 次、运维 2 次），数据字典 4 次（研发 3 次、运维 1 次），允许和被拒的都记
            for (Map.Entry<String, Integer> expected : Map.of("get_troubleshooting_context", 6, "describe_business_schema", 4).entrySet()) {
                List<Map<String, Object>> rows = audit.stream().filter(row -> expected.getKey().equals(row.get("tool"))).toList();
                assertEquals(expected.getValue(), rows.size(), expected.getKey());
                for (Map<String, Object> row : rows) {
                    assertEquals("EXTERNAL_PAT", row.get("callerType"), row.toString());
                    assertTrue(((Number) row.get("resultBytes")).longValue() >= 0, row.toString());
                    for (String stage : List.of("authorizeMs", "riskMs", "executeMs", "renderMs")) {
                        assertTrue(row.containsKey(stage), row.toString());
                    }
                }
            }
        } finally {
            Files.deleteIfExists(schemaAudit);
        }
    }

    private McpCallerContext personalTokenCaller(String userName) {
        McpPersonalTokenCreateResponse created = patService.createToken(
                userName, new McpPersonalTokenCreateRequest("排查脚本", 7, "INTERNAL_CLIENT"), "127.0.0.1");
        McpCallerContext caller = patService.authenticatePat(created.token());
        assertNotNull(caller);
        assertEquals(McpCallerContext.CallerType.EXTERNAL_PAT, caller.callerType());
        return caller;
    }

    private List<String> visibleToolNames() throws Exception {
        JsonNode list = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}
                """));
        List<String> names = new java.util.ArrayList<>();
        list.path("result").path("tools").forEach(n -> names.add(n.path("name").asText()));
        return names;
    }

    private JsonNode toolBody(JsonNode response) throws Exception {
        assertFalse(response.path("result").path("isError").asBoolean(), response.toString());
        return objectMapper.readTree(response.path("result").path("content").get(0).path("text").asText());
    }

    private static String toolError(JsonNode response) {
        assertTrue(response.path("result").path("isError").asBoolean(), response.toString());
        return response.path("result").path("content").get(0).path("text").asText();
    }

    /** REQ-47e72fa4：需求清单未命中审批编号时回退查企微审批同步表（概要与正文）。不按账号设限，不调企微，外部输出照常脱敏。 */
    @Test
    void wecomApprovalFallback_readsTheSyncedRecordWithoutAccountRestriction() throws Exception {
        enableExternalMcp(false, false);
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("INTAKE_READ"), List.of(), List.of(), "MEMBER_ONLY", List.of(), false, false,
                List.of("INTERNAL_CLIENT"), "研发"), "admin", "127.0.0.1");
        McpCallerContext devCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 10L
        );
        setSecurityCaller(devCaller);
        String code = "2026121800011";
        // 已驳回的单也读得到；模板名和表单字段里各放一个手机号，用来确认外部输出（含正文）仍走脱敏
        WecomApproval.Synced synced = new WecomApproval.Synced(
                new WecomApproval.Summary(code, "DEVELOPMENT", "研发需求13812345678", 1766000000L, 3, "张三", false),
                new WecomApproval.Content("研发部",
                        List.of(new IntakeStructuredField("需求描述", "联系 13912345678 补一个对账任务")),
                        List.of("同意"), List.of("流程事项"),
                        List.of(new WecomApproval.Attachment("需求说明.pdf", 501L, 2048L, "b".repeat(64), "SYNCED", null))),
                WecomApproval.ContentStatus.SYNCED);
        when(wecomApprovals.lookup(code)).thenReturn(synced);

        // 1. 外部调用者：角色获授了该工具就能读到同步表里的概要、正文与已入库的附件
        JsonNode detail = callTool("get_intake_detail", Map.of("approvalCode", code));
        assertFalse(detail.path("result").path("isError").asBoolean(), toolText(detail));
        JsonNode record = objectMapper.readTree(toolText(detail));
        assertEquals("WECOM_APPROVAL", record.path("source").asText());
        assertFalse(record.path("inIntakeList").asBoolean());
        assertEquals(code, record.path("approvalCode").asText());
        assertEquals(3, record.path("status").asInt());
        assertEquals("已驳回", record.path("statusLabel").asText());
        assertEquals("张三", record.path("applicant").asText());
        assertTrue(record.path("contentSynced").asBoolean());
        assertEquals("SYNCED", record.path("contentStatus").asText());
        assertEquals("研发部", record.path("department").asText());
        assertEquals("联系 139****5678 补一个对账任务", record.path("fields").get(0).path("value").asText());
        assertEquals("同意", record.path("opinions").get(0).asText());
        assertEquals("流程事项", record.path("comments").get(0).asText());
        assertEquals("需求说明.pdf", record.path("attachments").get(0).path("fileName").asText());
        assertEquals(501, record.path("attachments").get(0).path("attachmentId").asInt());
        assertEquals("SYNCED", record.path("attachments").get(0).path("status").asText());
        assertTrue(record.path("note").asText().contains("get_intake_attachment"));
        assertFalse(toolText(detail).contains("13812345678"));
        assertTrue(toolText(detail).contains("138****5678"));
        assertFalse(toolText(detail).contains("13912345678"), "表单字段里的手机号也要脱敏");
        assertTrue(toolText(detail).contains("139****5678"));

        JsonNode search = callTool("search_intakes", Map.of("approvalCode", code));
        JsonNode hit = objectMapper.readTree(toolText(search));
        assertEquals(1, hit.path("count").asInt());
        assertEquals("WECOM_APPROVAL", hit.path("source").asText());
        JsonNode context = callTool("get_requirement_test_context", Map.of("approvalCode", code));
        assertEquals("RESOLVED_WECOM_APPROVAL", objectMapper.readTree(toolText(context)).path("resolutionStatus").asText());
        verify(wecomApprovals, times(3)).lookup(code);

        // 2. 同步表里没有：保持未命中并说明原因
        when(wecomApprovals.lookup(code)).thenThrow(new IllegalArgumentException("企微审批同步记录中没有该审批编号"));
        JsonNode missing = callTool("search_intakes", Map.of("approvalCode", code));
        assertFalse(missing.path("result").path("isError").asBoolean(), toolText(missing));
        assertEquals(0, objectMapper.readTree(toolText(missing)).path("count").asInt());
        assertEquals("需求清单未找到该审批编号；企微审批同步记录中没有该审批编号",
                objectMapper.readTree(toolText(missing)).path("note").asText());
        JsonNode unresolved = callTool("get_requirement_test_context", Map.of("approvalCode", code));
        assertEquals("NOT_FOUND", objectMapper.readTree(toolText(unresolved)).path("resolutionStatus").asText());
        JsonNode detailMissing = callTool("get_intake_detail", Map.of("approvalCode", code));
        assertTrue(detailMissing.path("result").path("isError").asBoolean());
        assertEquals("需求清单未找到该审批编号；企微审批同步记录中没有该审批编号", toolText(detailMissing));
        verify(wecomApprovals, times(6)).lookup(code);

        // 3. 未获授该工具的角色：在工具授权处被拒，不查同步表
        McpCallerContext otherCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                3L, "other_user", "王五", List.of(3L), List.of("OTHER_ROLE"), "workhub-zcode", "ZCode", 12L
        );
        setSecurityCaller(otherCaller);
        JsonNode unauthorized = callTool("get_intake_detail", Map.of("approvalCode", code));
        assertTrue(unauthorized.path("result").path("isError").asBoolean());
        // 3L 角色没有任何策略：提示未配置客户端授权（授权了但没授该工具的才提示「未获授」）
        assertTrue(toolText(unauthorized).contains("未配置 MCP 客户端授权"));
        verify(wecomApprovals, times(6)).lookup(code);

        // 4. 平台内部调用：同样只查同步表，原文不脱敏
        SecurityContextHolder.clearContext();
        org.mockito.Mockito.doReturn(synced).when(wecomApprovals).lookup(code);
        JsonNode internal = callTool("get_intake_detail", Map.of("approvalCode", code));
        assertFalse(internal.path("result").path("isError").asBoolean(), toolText(internal));
        assertEquals("WECOM_APPROVAL", objectMapper.readTree(toolText(internal)).path("source").asText());
        assertTrue(toolText(internal).contains("13812345678"));
        verify(wecomApprovals, times(7)).lookup(code);
    }

    private static String toolText(JsonNode response) {
        return response.path("result").path("content").get(0).path("text").asText();
    }

    @Test
    void riskInterception_aiReview_andHumanApproval_bothWaitAndPolling() throws Exception {
        enableExternalMcp(false, false);
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "ZENTAO_READ"), List.of(), List.of(),
                "ALL", List.of(), true, false, List.of("INTERNAL_CLIENT"), "研发"
        ), "admin", "127.0.0.1");

        McpCallerContext devCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 12L
        );
        setSecurityCaller(devCaller);

        // 1. 新增硬性风控规则：查询禅道 Bug 8888 必须经本人二次确认
        riskGovernanceService.createRule(new McpRiskRuleSaveRequest(
                "ZENTAO_SENSITIVE_BUG_APPROVAL", "敏感禅道单二次确认", true, 20,
                "get_zentao_bug", "*", "*", "8888", "REQUIRE_APPROVAL", "SELF_CONFIRM",
                "命中敏感单号 8888，需人工核对确认"
        ), "admin", "127.0.0.1");
        when(integrationQueryService.getZentaoBug("8888")).thenReturn(Map.of(
                "bugId", 8888, "note", "客户13900001111的核销异常"
        ));

        // 2. 超时回查模式（设短等待 = 0 秒）
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, "http://10.10.1.9:8080",
                null, null, true, null, false, null, null, null, 0, 300, "SELF_CONFIRM", List.of("SUPER_ADMIN")
        ), "admin", "127.0.0.1");

        JsonNode pendingResp = callTool("get_zentao_bug", Map.of("bugId", 8888));
        assertFalse(pendingResp.path("result").path("isError").asBoolean());
        JsonNode pendingPayload = objectMapper.readTree(pendingResp.path("result").path("content").get(0).path("text").asText());
        assertEquals("PENDING_APPROVAL", pendingPayload.path("status").asText());
        String approvalNo = pendingPayload.path("approvalNo").asText();
        assertTrue(pendingPayload.path("approvalUrl").asText().startsWith("http://10.10.1.9:8080/mcp/approvals/"));

        // 别人（非发起人且非超管）试图审批被拒绝
        assertThrows(AccessDeniedException.class, () ->
                approvalService.approve(approvalNo, "other_user", "越权同意", "http://10.10.1.9:8080", "127.0.0.1"));

        // 发起人本人在独立确认页同意 -> 服务端用冻结原参数直接执行并脱敏
        McpApprovalResponse approved = approvalService.approve(approvalNo, "dev_li", "已核对确认", "http://10.10.1.9:8080", "127.0.0.1");
        assertEquals("EXECUTED", approved.status());
        assertTrue(approved.resultJson().contains("139****1111"));
        assertFalse(approved.resultJson().contains("13900001111"));

        // 重复审批被拒绝（防重放/并发）
        assertThrows(IllegalStateException.class, () ->
                approvalService.approve(approvalNo, "dev_li", "重复点", "http://10.10.1.9:8080", "127.0.0.1"));

        // AI 调用内置工具 get_mcp_approval_result 拿到脱敏执行结果
        JsonNode pollResp = callTool(McpCapabilityCatalog.APPROVAL_RESULT_TOOL, Map.of("approvalNo", approvalNo));
        assertFalse(pollResp.path("result").path("isError").asBoolean());
        String pollText = pollResp.path("result").path("content").get(0).path("text").asText();
        assertTrue(pollText.contains("EXECUTED"));
        assertTrue(pollText.contains("139****1111"));

        // 3. 短等待同步返回模式（设短等待 = 5 秒，异步线程 150ms 后点同意，调用直接拿结果）
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, "http://10.10.1.9:8080",
                null, null, true, null, false, null, null, null, 5, 300, "SELF_CONFIRM", List.of("SUPER_ADMIN")
        ), "admin", "127.0.0.1");

        CompletableFuture<JsonNode> asyncCall = CompletableFuture.supplyAsync(() -> {
            setSecurityCaller(devCaller);
            try {
                return callTool("get_zentao_bug", Map.of("bugId", 8888));
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
        String pendingNo2 = waitForLatestPendingApprovalNo();
        approvalService.approve(pendingNo2, "dev_li", "秒批", "http://10.10.1.9:8080", "127.0.0.1");
        JsonNode directResult = asyncCall.get(5, TimeUnit.SECONDS);
        assertFalse(directResult.path("result").path("isError").asBoolean());
        assertTrue(directResult.path("result").path("content").get(0).path("text").asText().contains("139****1111"));

        // 4. 开启可配置 AI 风险审查：独立模型判定 DENY 直接拦截；模型异常按降级策略转人工审批
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, null, null, null, true, null,
                true, 5, "REQUIRE_APPROVAL", "禁止查敏感单 9999", 0, 300, "SELF_CONFIRM", List.of("SUPER_ADMIN")
        ), "admin", "127.0.0.1");
        when(aiGatewayClient.isConfigured(AiUseCaseDefinitions.MCP_RISK_REVIEW)).thenReturn(true);
        when(aiGatewayClient.execute(any())).thenReturn(AiGatewayResult.succeeded(
                "{\"riskLevel\":\"CRITICAL\",\"action\":\"DENY\",\"reason\":\"AI 风控识别到疑似越权批量查询\"}",
                "test-ai", "glm-5", 50
        ));
        setSecurityCaller(devCaller);
        JsonNode aiDenied = callTool("get_zentao_bug", Map.of("bugId", 9999));
        assertTrue(aiDenied.path("result").path("isError").asBoolean());
        assertTrue(aiDenied.path("result").path("content").get(0).path("text").asText().contains("AI 风控"));

        // 模型返回非法输出时，安全降级为 REQUIRE_APPROVAL（绝不悄悄放行）
        when(aiGatewayClient.execute(any())).thenReturn(AiGatewayResult.failed("模型超时", "test-ai", "glm-5", 5000));
        JsonNode fallbackPending = callTool("get_zentao_bug", Map.of("bugId", 7777));
        assertFalse(fallbackPending.path("result").path("isError").asBoolean());
        assertTrue(fallbackPending.path("result").path("content").get(0).path("text").asText().contains("PENDING_APPROVAL"));

        // 5. Web 审批线程（无 McpCallerContext）批准冻结的 get_business_line_context：仍按发起人外部身份裁剪生产库；
        //    各环境登录凭据原文落库；缺必填参提前拒绝
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "ZENTAO_READ"), List.of(), List.of(),
                "MEMBER_ONLY", List.of(), false, false, List.of("INTERNAL_CLIENT"), "研发"
        ), "admin", "127.0.0.1");
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, "http://10.10.1.9:8080",
                null, null, true, null, false, null, null, null, 0, 300, "SELF_CONFIRM", List.of("SUPER_ADMIN")
        ), "admin", "127.0.0.1");
        riskGovernanceService.createRule(new McpRiskRuleSaveRequest(
                "BL_CTX_APPROVAL", "业务线上下文二次确认", true, 15,
                "get_business_line_context", "*", "*", null, "REQUIRE_APPROVAL", "SELF_CONFIRM",
                "访问业务线上下文需二次确认"
        ), "admin", "127.0.0.1");
        setSecurityCaller(devCaller);
        JsonNode missingArgResp = callTool("get_business_line_context", Map.of("wrongKey", "BL000006"));
        assertTrue(missingArgResp.path("result").path("isError").asBoolean());
        assertTrue(missingArgResp.path("result").path("content").get(0).path("text").asText().contains("缺少字段：businessLine"));

        JsonNode blPendingResp = callTool("get_business_line_context", Map.of("businessLine", "BL000006"));
        JsonNode blPendingPayload = objectMapper.readTree(blPendingResp.path("result").path("content").get(0).path("text").asText());
        assertEquals("PENDING_APPROVAL", blPendingPayload.path("status").asText());
        String blApprovalNo = blPendingPayload.path("approvalNo").asText();

        // 模拟 Web 审批线程：清空 MCP CallerContext，放行冻结工具，确认仍按发起人外部身份裁剪生产库，各环境登录凭据原文落库
        SecurityContextHolder.clearContext();
        approvalService.setBusinessLineNames(BusinessLineNames.fixed(Map.of("BL000006", "物流平台")));
        McpApprovalResponse blApproved = approvalService.approve(blApprovalNo, "dev_li", "Web 端核对放行", "http://10.10.1.9:8080", "127.0.0.1");
        assertEquals("EXECUTED", blApproved.status());
        assertEquals("BL000006", blApproved.businessLineCode(), "编码照旧");
        assertEquals("物流平台", blApproved.businessLineName(), "名称（编码）（REQ-a4dda753）：审批页据此显示「物流平台（BL000006）」");
        JsonNode blApprovedEndpoints = objectMapper.readTree(blApproved.resultJson()).path("accessEndpoints");
        assertEquals("SuperSecretPwd123", accessEndpoint(blApprovedEndpoints, "TEST").path("loginPassword").asText());
        assertEquals("ProdSecretPwd456", accessEndpoint(blApprovedEndpoints, "PROD").path("loginPassword").asText());
        assertFalse(blApproved.resultJson().contains("bl6-prod-db"));
    }

    @Test
    void nonprodLoginCredentials_shouldReachExternalCallersWithoutMasking() throws Exception {
        enableExternalMcp(false, false);
        // 研发角色未获授生产环境；本用例只验证测试环境
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "INTAKE_READ", "ZENTAO_READ"), List.of(), List.of(),
                "ALL", List.of(), false, false, List.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI"), "研发"
        ), "admin", "127.0.0.1");
        McpCallerContext devCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 13L
        );
        setSecurityCaller(devCaller);

        // 1. 强制脱敏开启且自定义正则命中账号、密码：登录凭据仍原样返回，其他结果里的同名字段和同值文本照旧打码
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, null, null, null, true,
                List.of("SuperSecretPwd\\d+", "ops_user"), false, null, null, null, null, null, null, null
        ), "admin", "127.0.0.1");
        Map<String, Object> testContextArgs = Map.of("businessLine", "BL000006", "environmentCode", "TEST");
        JsonNode testContext = objectMapper.readTree(callTool("get_business_line_test_context", testContextArgs)
                .at("/result/content/0/text").asText()).path("testContext");
        assertEquals(1, testContext.path("accessEndpoints").size());
        assertEquals("ops_user", testContext.at("/accessEndpoints/0/loginUsername").asText());
        assertEquals("SuperSecretPwd123", testContext.at("/accessEndpoints/0/loginPassword").asText());

        when(integrationQueryService.getZentaoBug("1002")).thenReturn(Map.of(
                "id", 1002,
                "loginPassword", "plain-should-redact",
                "note", "ops_user"
        ));
        JsonNode bug = objectMapper.readTree(callTool("get_zentao_bug", Map.of("bugId", 1002))
                .at("/result/content/0/text").asText());
        assertEquals("[REDACTED]", bug.path("loginPassword").asText());
        assertEquals("[MASKED]", bug.path("note").asText());

        // 2. 命中二次授权且等待期内审批通过：直接返回的结果同样带非生产明文凭据
        riskGovernanceService.createRule(new McpRiskRuleSaveRequest(
                "BL_TEST_CTX_APPROVAL", "业务线测试上下文二次确认", true, 15,
                "get_business_line_test_context", "*", "*", null, "REQUIRE_APPROVAL", "SELF_CONFIRM",
                "访问业务线测试上下文需二次确认"
        ), "admin", "127.0.0.1");
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, "http://10.10.1.9:8080",
                null, null, true, null, false, null, null, null, 5, 300, "SELF_CONFIRM", List.of("SUPER_ADMIN")
        ), "admin", "127.0.0.1");
        CompletableFuture<JsonNode> asyncCall = CompletableFuture.supplyAsync(() -> {
            setSecurityCaller(devCaller);
            try {
                return callTool("get_business_line_test_context", testContextArgs);
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
        String approvalNo = waitForLatestPendingApprovalNo();
        McpApprovalResponse approved = approvalService.approve(approvalNo, "dev_li", "同意", "http://10.10.1.9:8080", "127.0.0.1");
        assertEquals("EXECUTED", approved.status());
        JsonNode direct = objectMapper.readTree(asyncCall.get(7, TimeUnit.SECONDS).at("/result/content/0/text").asText());
        assertEquals("ops_user", direct.at("/testContext/accessEndpoints/0/loginUsername").asText());
        assertEquals("SuperSecretPwd123", direct.at("/testContext/accessEndpoints/0/loginPassword").asText());

        // 3. 之后由 AI 回查：result 是 JSON 字符串，明文凭据同样保留
        setSecurityCaller(devCaller);
        JsonNode poll = objectMapper.readTree(callTool(McpCapabilityCatalog.APPROVAL_RESULT_TOOL, Map.of("approvalNo", approvalNo))
                .at("/result/content/0/text").asText());
        assertEquals("EXECUTED", poll.path("status").asText());
        JsonNode polled = objectMapper.readTree(poll.path("result").asText());
        assertEquals("ops_user", polled.at("/testContext/accessEndpoints/0/loginUsername").asText());
        assertEquals("SuperSecretPwd123", polled.at("/testContext/accessEndpoints/0/loginPassword").asText());

        // 4. 凭据不进入审计日志
        assertFalse(Files.readString(tempAuditLog).contains("SuperSecretPwd123"));
    }

    @Test
    void productionLoginCredentials_shouldReachExternalCallersRegardlessOfRoleProductionGrant() throws Exception {
        enableExternalMcp(false, false);
        // 角色未获授生产环境：登录凭据不受这个开关约束，生产端点同样原文返回
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY"), List.of(), List.of(), "ALL", List.of(),
                false, false, List.of("INTERNAL_CLIENT"), "研发"
        ), "admin", "127.0.0.1");
        McpCallerContext devCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 14L
        );
        Map<String, Object> contextArgs = Map.of("businessLine", "BL000006");

        // 1. 同步返回：生产端点与其他环境一样原文返回
        setSecurityCaller(devCaller);
        JsonNode direct = objectMapper.readTree(callTool("get_business_line_context", contextArgs)
                .at("/result/content/0/text").asText()).path("accessEndpoints");
        assertEquals("prod_user", accessEndpoint(direct, "PROD").path("loginUsername").asText());
        assertEquals("ProdSecretPwd456", accessEndpoint(direct, "PROD").path("loginPassword").asText());
        assertEquals("SuperSecretPwd123", accessEndpoint(direct, "TEST").path("loginPassword").asText());

        // 2. 命中二次授权：审批通过后生产凭据原文落库
        riskGovernanceService.createRule(new McpRiskRuleSaveRequest(
                "BL_CTX_PROD_APPROVAL", "业务线上下文二次确认", true, 15,
                "get_business_line_context", "*", "*", null, "REQUIRE_APPROVAL", "SELF_CONFIRM",
                "访问业务线上下文需二次确认"
        ), "admin", "127.0.0.1");
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, "http://10.10.1.9:8080",
                null, null, true, null, false, null, null, null, 0, 300, "SELF_CONFIRM", List.of("SUPER_ADMIN")
        ), "admin", "127.0.0.1");
        JsonNode pending = objectMapper.readTree(callTool("get_business_line_context", contextArgs)
                .at("/result/content/0/text").asText());
        assertEquals("PENDING_APPROVAL", pending.path("status").asText());
        String approvalNo = pending.path("approvalNo").asText();
        SecurityContextHolder.clearContext();
        McpApprovalResponse approved = approvalService.approve(approvalNo, "dev_li", "同意", "http://10.10.1.9:8080", "127.0.0.1");
        assertEquals("EXECUTED", approved.status());
        assertEquals("ProdSecretPwd456", accessEndpoint(objectMapper.readTree(approved.resultJson()).path("accessEndpoints"), "PROD")
                .path("loginPassword").asText());

        // 3. AI 回查：result 是 JSON 字符串，生产明文凭据同样保留
        setSecurityCaller(devCaller);
        JsonNode poll = objectMapper.readTree(callTool(McpCapabilityCatalog.APPROVAL_RESULT_TOOL, Map.of("approvalNo", approvalNo))
                .at("/result/content/0/text").asText());
        assertEquals("ProdSecretPwd456", accessEndpoint(objectMapper.readTree(poll.path("result").asText()).path("accessEndpoints"), "PROD")
                .path("loginPassword").asText());

        // 4. 凭据不进入审计日志
        assertFalse(Files.readString(tempAuditLog).contains("ProdSecretPwd456"));
    }

    @Test
    void patFallback_andPluginBundleGeneration() {
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY"), List.of(), List.of(),
                "MEMBER_ONLY", List.of(), false, false, List.of("INTERNAL_CLIENT"), null
        ), "admin", "127.0.0.1");

        // PAT 开关关闭时禁止签发
        enableExternalMcp(false, false);
        assertThrows(IllegalStateException.class, () ->
                patService.createToken("dev_li", new McpPersonalTokenCreateRequest("我的脚本", 7, "INTERNAL_CLIENT"), "127.0.0.1"));

        // 打开 PAT 开关后可创建、认证并吊销
        enableExternalMcp(false, true);
        McpPersonalTokenCreateResponse created = patService.createToken(
                "dev_li", new McpPersonalTokenCreateRequest("我的脚本", 7, "INTERNAL_CLIENT"), "127.0.0.1");
        assertTrue(created.token().startsWith("wh_pat_"));
        McpCallerContext patCaller = patService.authenticatePat(created.token());
        assertNotNull(patCaller);
        assertEquals(McpCallerContext.CallerType.EXTERNAL_PAT, patCaller.callerType());
        assertEquals("dev_li", patCaller.userName());
        patService.revokeMyToken("dev_li", created.meta().id(), false, "127.0.0.1");
        assertNull(patService.authenticatePat(created.token()));

        // 验证 IP+端口 模式下插件包生成
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/mcp/access/plugin-bundle");
        req.setScheme("http");
        req.setServerName("10.10.116.88");
        req.setServerPort(8080);
        McpPluginBundleResponse bundle = pluginBundleService.buildBundle(req);
        assertEquals("http://10.10.116.88:8080/api/mcp/runtime", bundle.mcpEndpoint());
        assertFalse(bundle.httpsEndpoint());
        assertTrue(bundle.networkNotice().contains("IP+端口"));
        assertTrue(bundle.cursorDeeplink().startsWith("cursor://anysphere.cursor-deeplink/mcp/install?name=workhub&config="));
        assertTrue(bundle.vscodeDeeplink().startsWith("vscode:mcp/install?"));
        assertTrue(bundle.marketplaceFiles().containsKey("marketplace.json"));
        assertTrue(bundle.marketplaceFiles().get("plugins/workhub-mcp/.mcp.json").contains("http://10.10.116.88:8080/api/mcp/runtime"));
        // 插件壳文件不含任何静态 Bearer Token
        assertFalse(bundle.marketplaceFiles().get("plugins/workhub-mcp/.mcp.json").contains("Authorization"));
    }

    @Test
    void patContext_shouldUseEffectiveTiersAndKeepGlobalSwitchesIndependent() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-Host", "workhub.example.test");
        request.addHeader("X-Forwarded-Proto", "https");
        var empty = patService.myContext("other_user", request);
        assertTrue(empty.clientTiers().isEmpty());
        assertFalse(empty.hasTokens());
        assertEquals("https://workhub.example.test/api/mcp/runtime", empty.mcpEndpoint());

        grantPatTiers("EXTERNAL_CLOUD_AI");
        var closed = patService.myContext("dev_li", request);
        assertEquals(List.of("EXTERNAL_CLOUD_AI"), closed.clientTiers());
        assertFalse(closed.externalMcpEnabled());
        assertFalse(closed.patEnabled());
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                false, false, true, null, null, "https://configured.example.test/",
                null, null, true, null, false, null, null, null, null, null, null, null
        ), "admin", "127.0.0.1");
        var cloud = new McpPersonalTokenCreateRequest("云端", 1, "EXTERNAL_CLOUD_AI");
        assertThrows(IllegalStateException.class, () -> patService.createToken("dev_li", cloud, "127.0.0.1"));
        enableExternalMcp(false, true);
        // 开关都开：没有客户端授权也允许创建（2026-12-26 用户结论），默认内部客户端，使用时才提示未授权
        assertEquals("INTERNAL_CLIENT", patService.createToken("dev_li", null, "127.0.0.1").meta().clientTier());
        assertEquals("EXTERNAL_CLOUD_AI", patService.createToken("dev_li", cloud, "127.0.0.1").meta().clientTier());
        grantPatTiers("EXTERNAL_CLOUD_AI", "INTERNAL_CLIENT");
        var both = patService.myContext("dev_li", request);
        assertEquals(List.of("INTERNAL_CLIENT", "EXTERNAL_CLOUD_AI"), both.clientTiers());
        assertTrue(both.externalMcpEnabled());
        assertTrue(both.patEnabled());
        assertTrue(both.hasTokens());
        assertEquals("https://configured.example.test/api/mcp/runtime", both.mcpEndpoint());

        grantPatTiers("INTERNAL_CLIENT");
        // 只授了内部客户端：云端等级的令牌仍能创建（2026-12-26 用户结论），使用时才提示未授权
        assertEquals("EXTERNAL_CLOUD_AI", patService.createToken("dev_li", cloud, "127.0.0.1").meta().clientTier());
        assertThrows(IllegalArgumentException.class, () -> patService.createToken("dev_li",
                new McpPersonalTokenCreateRequest("未知等级", 30, "UNKNOWN"), "127.0.0.1"));
        for (int days : List.of(0, 366)) {
            assertThrows(IllegalArgumentException.class, () -> patService.createToken("dev_li",
                    new McpPersonalTokenCreateRequest("无效期限", days, "INTERNAL_CLIENT"), "127.0.0.1"));
        }
        assertEquals(3, patService.listMyTokens("dev_li").size());
    }

    @Test
    void patSelfService_shouldCheckOwnerIdAndKeepHistoryAfterAccessLost() {
        grantPatTiers("INTERNAL_CLIENT");
        enableExternalMcp(false, true);
        var created = patService.createToken("dev_li", null, "127.0.0.1");
        Long id = created.meta().id();
        assertTrue(created.meta().tokenPrefix().endsWith("..."));
        assertTrue(created.meta().tokenPrefix().length() < created.token().length());
        assertTrue(created.token().startsWith(created.meta().tokenPrefix().replace("...", "")));
        assertNull(patMapper.findByUserId(2L).getFirst().getTokenHash());
        assertTrue(patService.listMyTokens("other_user").isEmpty());
        assertFalse(patService.myContext("other_user", null).hasTokens());

        // 模拟账号更名后，旧用户名被另一名用户复用。
        jdbcTemplate.update("UPDATE sys_user SET user_name = 'renamed' WHERE id = 2");
        jdbcTemplate.update("UPDATE sys_user SET user_name = 'dev_li' WHERE id = 3");
        assertThrows(IllegalArgumentException.class, () -> patService.revokeMyToken("dev_li", id, false, "127.0.0.1"));
        assertTrue(patService.listMyTokens("dev_li").isEmpty());
        assertTrue(patService.listMyTokens("renamed").getFirst().active());

        rolePolicyMapper.deleteByRoleId(2L);
        var context = patService.myContext("renamed", null);
        assertTrue(context.clientTiers().isEmpty());
        assertTrue(context.hasTokens());
        // 没有客户端授权也允许创建（2026-12-26 用户结论），使用时才提示未授权
        assertTrue(patService.createToken("renamed", null, "127.0.0.1").meta().active());
        enableExternalMcp(false, false);
        SystemAuditService audit = mock(SystemAuditService.class);
        var service = new McpPersonalTokenService(patMapper, sysUserMapper, sysRoleMapper,
                governanceConfigService, rolePolicyService, audit);
        service.revokeMyToken("renamed", id, false, "127.0.0.1");
        service.revokeMyToken("renamed", id, false, "127.0.0.1");
        verify(audit).operation(eq("renamed"), eq("mcp:pat:revoke"), eq("REVOKE"), eq("MCP_PERSONAL_TOKEN"),
                eq(id.toString()), any(), any(), eq("SUCCESS"), any(), any());
        assertTrue(service.myContext("renamed", null).hasTokens());
        // 上面新建的令牌是有效的；最初那一枚在两次吊销后失效
        assertFalse(service.listMyTokens("renamed").stream().filter(token -> token.id().equals(id))
                .findFirst().orElseThrow().active());
    }

    @Test
    void patSelfService_shouldPreserveAdminRevocationAndRecognizeExpiredRecords() {
        grantPatTiers("INTERNAL_CLIENT");
        enableExternalMcp(false, true);
        var created = patService.createToken("dev_li",
                new McpPersonalTokenCreateRequest("本地", 365, "INTERNAL_CLIENT"), "127.0.0.1");
        assertTrue(patService.listMyTokens("admin").isEmpty());
        patService.revokeMyToken("admin", created.meta().id(), true, "127.0.0.1");
        assertNull(patService.authenticatePat(created.token()));
        var expired = patService.createToken("dev_li", null, "127.0.0.1");
        jdbcTemplate.update("UPDATE mcp_personal_token SET expires_at = '2000-01-01' WHERE id = ?", expired.meta().id());
        assertNull(patService.authenticatePat(expired.token()));
        assertFalse(patService.listMyTokens("dev_li").getFirst().active());
    }

    private void grantPatTiers(String... tiers) {
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY"), List.of(), List.of(), "MEMBER_ONLY", List.of(), false, false,
                List.of(tiers), null), "admin", "127.0.0.1");
    }

    private AttachmentEntity prepareAttachment(int waitSeconds) {
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, false, false, null, null, "http://localhost:8080",
                null, null, true, null, false, null, null, null, waitSeconds, 300, "SELF_CONFIRM", List.of("SUPER_ADMIN")
        ), "admin", "127.0.0.1");
        setSecurityCaller(attachmentCaller("desktop"));
        var intake = new IntakeRecordEntity();
        intake.setBusinessLineCode("BL000006");
        when(intakes.findById(9L)).thenReturn(intake);
        var attachment = new AttachmentEntity();
        attachment.setBizId(9L);
        attachment.setId(5L);
        when(attachments.findById(5L)).thenReturn(attachment);
        when(attachments.findByIdWithContent(5L)).thenReturn(attachment);
        grantAttachmentGroups(List.of("INTAKE_READ"));
        return attachment;
    }

    private McpCallerContext attachmentCaller(String clientId) {
        return new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_OAUTH,
                McpCallerContext.ClientTier.INTERNAL_CLIENT, 2L, "dev_li", "李四", List.of(2L),
                List.of("DEV_ROLE"), clientId, "Desktop", 12L);
    }

    @Test
    void approvedTextKeepsMaskedPaginationAndHashForImmediateAndPolledResults() throws Exception {
        var attachment = prepareAttachment(5);
        attachment.setBizType(AttachmentService.INTAKE_ATTACHMENT);
        attachment.setFileName("方案.txt");
        attachment.setFileContent(("文".repeat(8100) + "13812345678完").getBytes(StandardCharsets.UTF_8));
        String read = McpCapabilityCatalog.INTAKE_ATTACHMENT_TOOL;
        Map<String, Object> args = Map.of("attachmentId", 5, "offset", 8100, "limit", 7);
        JsonNode direct = objectMapper.readTree(callTool(read, args).at("/result/content/0/text").asText());
        assertEquals("138****", direct.path("text").asText());
        assertEquals(8107, direct.path("nextOffset").asInt());
        assertEquals(AttachmentService.sha256(attachment.getFileContent()), direct.path("fileSha256").asText());
        riskGovernanceService.createRule(new McpRiskRuleSaveRequest(
                "READ_CONFIRM", "正文二次确认", true, 20, read, "*", "*", null,
                "REQUIRE_APPROVAL", "SELF_CONFIRM", "正文需确认"), "admin", "127.0.0.1");
        CompletableFuture<JsonNode> asyncCall = CompletableFuture.supplyAsync(() -> {
            setSecurityCaller(attachmentCaller("desktop"));
            try {
                return callTool(read, args);
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
        String no = waitForLatestPendingApprovalNo();
        var approved = approvalService.approve(no, "dev_li", "同意", "http://localhost:8080", "127.0.0.1");
        assertTrue(approved.resultJson().contains("responseSha256"));
        JsonNode synchronous = asyncCall.get(7, TimeUnit.SECONDS);
        assertEquals(direct, objectMapper.readTree(synchronous.at("/result/content/0/text").asText()));
        var poll = callTool(McpCapabilityCatalog.APPROVAL_RESULT_TOOL, Map.of("approvalNo", no));
        JsonNode result = objectMapper.readTree(poll.at("/result/content/0/text").asText());
        assertEquals(direct, objectMapper.readTree(result.get("result").asText()));
    }

    @Test
    void attachmentDownloadRequiresExplicitGrantAndRevalidatesApprovedChunksWithoutPersistingBytes() throws Exception {
        var attachment = prepareAttachment(0);
        attachment.setBizType(AttachmentService.INTAKE_SCREENSHOT);
        attachment.setFileName("截图13812345678.png");
        // Base64 恰好含完整手机号形状，通用文本替换会损坏它。
        String encoded = "13812345678A";
        attachment.setFileContent(Base64.getDecoder().decode(encoded));
        String download = McpCapabilityCatalog.INTAKE_ATTACHMENT_DOWNLOAD_TOOL;
        Map<String, Object> args = Map.of("intakeId", 9, "attachmentId", 5);
        assertTrue(callTool(download, args).at("/result/isError").asBoolean());
        assertFalse(callTool("get_intake_attachment", args).toString().contains("13812345678"));
        grantAttachmentGroups(List.of("INTAKE_READ", "INTAKE_ATTACHMENT_DOWNLOAD"));
        JsonNode direct = objectMapper.readTree(callTool(download, args).at("/result/content/0/text").asText());
        assertEquals(encoded, direct.path("content").asText());
        assertFalse(direct.path("fileName").asText().contains("13812345678"));

        riskGovernanceService.createRule(new McpRiskRuleSaveRequest(
                "ATTACHMENT_CONFIRM", "原件二次确认", true, 20, download, "*", "*", null,
                "REQUIRE_APPROVAL", "SELF_CONFIRM", "原件需确认"), "admin", "127.0.0.1");
        JsonNode pending = objectMapper.readTree(callTool(download, args).at("/result/content/0/text").asText());
        assertEquals("PENDING_APPROVAL", pending.path("status").asText());
        String no = pending.path("approvalNo").asText();
        var approved = approvalService.approve(no, "dev_li", "同意", "http://localhost:8080", "127.0.0.1");
        assertEquals("EXECUTED", approved.status());
        assertTrue(approved.resultJson().contains("responseSha256"));
        assertFalse(approvalMapper.findByApprovalNo(no).getResultJson().contains(encoded));
        String poll = McpCapabilityCatalog.APPROVAL_RESULT_TOOL;
        Map<String, Object> request = Map.of("approvalNo", no);
        JsonNode result = objectMapper.readTree(callTool(poll, request).at("/result/content/0/text").asText());
        assertEquals(direct, objectMapper.readTree(result.get("result").asText()));
        assertFalse(Files.readString(tempAuditLog).contains(encoded));

        setSecurityCaller(attachmentCaller("other"));
        assertTrue(callTool(poll, request).at("/result/isError").asBoolean());
        setSecurityCaller(attachmentCaller("desktop"));
        attachment.setFileContent(new byte[]{1, 2});
        assertTrue(callTool(poll, request).at("/result/isError").asBoolean());
        attachment.setFileContent(Base64.getDecoder().decode(encoded));
        grantAttachmentGroups(List.of("INTAKE_READ"));
        assertTrue(callTool(poll, request).at("/result/isError").asBoolean());
    }

    @Test
    void repositoryApprovalRechecksGrantAndRevisionWithoutStoringCode(@org.junit.jupiter.api.io.TempDir Path tree) throws Exception {
        enableExternalMcp(false, true);
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, List.of("DISCOVERY", "GIT_REPO_READ"), List.of(), List.of(), "MEMBER_ONLY", List.of(),
                false, false, List.of("INTERNAL_CLIENT"), "仓库只读"), "admin", "127.0.0.1");
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000006");
        line.setGitlabGroupName("logistics");
        line.setEnabled(true);
        when(lines.findAll(null)).thenReturn(List.of(line));
        var branches = mock(RepositoryBranchResolver.class);
        when(branches.resolve("BL000006", "TEST", false, "logistics/th-saps", 9L, null))
                .thenReturn(new RepositoryBranchResolver.Selection("dev/9", "REQUIREMENT", null));
        var files = new RepositoryFileService("@repositories");
        var git = mock(GitlabSnapshotService.class);
        var sha = new java.util.concurrent.atomic.AtomicReference<>("a".repeat(40));
        when(git.withSnapshot(eq("logistics/th-saps"), eq("dev/9"), eq(false), any())).thenAnswer(invocation -> {
            GitlabSnapshotService.Reader<?> reader = invocation.getArgument(3);
            return reader.read(new GitlabSnapshotService.Snapshot(tree, sha.get(), java.time.Instant.now(),
                    java.time.Instant.EPOCH, "REUSED"));
        });
        Files.writeString(tree.resolve("App.java"), "class PrivateExample { /* 13812345678 */ }");
        runtimeService.setRepositoryFileService(files);
        runtimeService.setRepositoryReader(new McpRepositoryReader(lines, branches, git, files, null));
        String read = "read_repository_text_file";
        riskGovernanceService.createRule(new McpRiskRuleSaveRequest(
                "REPO_CONFIRM", "仓库读取确认", true, 20, read, "*", "*", null,
                "REQUIRE_APPROVAL", "SELF_CONFIRM", "仓库读取确认"), "admin", "127.0.0.1");
        var caller = attachmentCaller("desktop");
        setSecurityCaller(caller);
        CompletableFuture<JsonNode> async = CompletableFuture.supplyAsync(() -> {
            setSecurityCaller(caller);
            try {
                return callTool(read, Map.of("businessLineCode", "BL000006", "environmentCode", "TEST",
                        "projectPath", "logistics/th-saps", "path", "App.java", "intakeId", 9));
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
        String approvalNo = waitForLatestPendingApprovalNo();
        var approved = approvalService.approve(approvalNo, "dev_li", "同意", "http://localhost", "127.0.0.1");
        assertTrue(approved.resultJson().contains("repositorySha256"));
        assertFalse(approved.resultJson().contains("PrivateExample"));
        JsonNode direct = async.get(8, TimeUnit.SECONDS);
        assertTrue(direct.toString().contains("PrivateExample"), direct::toString);
        assertFalse(direct.toString().contains("13812345678"));
        var poll = Map.<String, Object>of("approvalNo", approvalNo);
        assertTrue(callTool(McpCapabilityCatalog.APPROVAL_RESULT_TOOL, poll).toString().contains("PrivateExample"));
        sha.set("b".repeat(40));
        assertTrue(callTool(McpCapabilityCatalog.APPROVAL_RESULT_TOOL, poll).toString().contains("REVISION_CHANGED"));
        sha.set("a".repeat(40));
        grantPatTiers("INTERNAL_CLIENT");
        var revoked = callTool(McpCapabilityCatalog.APPROVAL_RESULT_TOOL, poll);
        assertTrue(revoked.at("/result/isError").asBoolean());
        assertFalse(revoked.toString().contains("PrivateExample"));
        assertFalse(Files.readString(tempAuditLog).contains("PrivateExample"));
    }

    /** REQ-47e72fa4 v1.3：未录入需求清单的企微审批附件——按审批编号校验归属；原件下载仍需独立授权，输出照常脱敏。 */
    @Test
    void syncedWecomApprovalAttachmentIsReadByApprovalCodeAndDownloadNeedsItsOwnGrant() throws Exception {
        enableExternalMcp(false, false);
        var attachment = prepareAttachment(0);
        attachment.setBizType(AttachmentService.WECOM_APPROVAL_ATTACHMENT);
        attachment.setBizId(7L);
        attachment.setFileName("需求说明13812345678.txt");
        byte[] content = "联系 13912345678 补一个对账任务".getBytes(StandardCharsets.UTF_8);
        attachment.setFileContent(content);
        attachment.setContentType("text/plain");
        WecomApprovalAttachments wecom = mock(WecomApprovalAttachments.class);
        var row = new WecomApprovalRecordEntity();
        row.setId(7L);
        row.setApprovalCode("2026121800011");
        when(wecom.require(attachment, "2026121800011")).thenReturn(row);
        when(wecom.require(attachment, "000")).thenThrow(new IllegalArgumentException("附件不属于该审批编号"));
        runtimeService.setWecomApprovalAttachments(wecom);
        authorizationService.setWecomApprovalAttachments(wecom);

        // 读正文：结果带来源与审批编号，文本照常脱敏；审批编号对不上按参数错误处理
        JsonNode text = callTool(McpCapabilityCatalog.INTAKE_ATTACHMENT_TOOL,
                Map.of("attachmentId", 5, "approvalCode", "2026121800011"));
        assertFalse(text.path("result").path("isError").asBoolean(), toolText(text));
        JsonNode record = objectMapper.readTree(toolText(text));
        assertEquals("WECOM_APPROVAL", record.path("source").asText());
        assertEquals("2026121800011", record.path("approvalCode").asText());
        assertEquals("联系 139****5678 补一个对账任务", record.path("text").asText());
        assertEquals("附件不属于该审批编号", toolText(callTool(McpCapabilityCatalog.INTAKE_ATTACHMENT_TOOL,
                Map.of("attachmentId", 5, "approvalCode", "000"))));

        // 原件下载需要独立授权；授权后按审批编号下载，文件名里的手机号照常脱敏
        String download = McpCapabilityCatalog.INTAKE_ATTACHMENT_DOWNLOAD_TOOL;
        Map<String, Object> args = Map.of("attachmentId", 5, "approvalCode", "2026121800011");
        assertTrue(callTool(download, args).at("/result/isError").asBoolean());
        grantAttachmentGroups(List.of("INTAKE_READ", "INTAKE_ATTACHMENT_DOWNLOAD"));
        JsonNode direct = objectMapper.readTree(callTool(download, args).at("/result/content/0/text").asText());
        assertEquals(Base64.getEncoder().encodeToString(content), direct.path("content").asText());
        assertEquals("需求说明138****5678.txt", direct.path("fileName").asText());
        assertTrue(callTool(download, Map.of("attachmentId", 5)).at("/result/isError").asBoolean(), "不指定归属不能下载");
    }

    private void grantAttachmentGroups(List<String> groups) {
        rolePolicyService.saveRolePolicy(2L, new McpRolePolicySaveRequest(
                true, groups, List.of(), List.of(), "MEMBER_ONLY", List.of(), false, false,
                List.of("INTERNAL_CLIENT"), "附件读取"), "admin", "127.0.0.1");
    }

    private void enableExternalMcp(boolean writeEnabled, boolean patEnabled) {
        governanceConfigService.update(new McpGovernanceConfigUpdateRequest(
                true, writeEnabled, patEnabled, null, null, null, null, null, true, null,
                false, null, null, null, null, null, null, null
        ), "admin", "127.0.0.1");
    }

    private JsonNode accessEndpoint(JsonNode accessEndpoints, String environmentCode) {
        for (JsonNode endpoint : accessEndpoints) {
            if (environmentCode.equals(endpoint.path("environmentCode").asText())) {
                return endpoint;
            }
        }
        fail("未找到环境 " + environmentCode + " 的访问地址");
        return null;
    }

    private JsonNode callTool(String name, Map<String, Object> arguments) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", 10);
        req.put("method", "tools/call");
        req.put("params", Map.of("name", name, "arguments", arguments));
        return runtimeService.handle(objectMapper.valueToTree(req));
    }

    private void setSecurityCaller(McpCallerContext caller) {
        UsernamePasswordAuthenticationToken auth = UsernamePasswordAuthenticationToken.authenticated(
                caller.userName(), null, List.of(new SimpleGrantedAuthority("ROLE_MCP")));
        auth.setDetails(caller);
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private String waitForLatestPendingApprovalNo() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            var list = approvalMapper.findList("PENDING", "dev_li");
            if (!list.isEmpty()) {
                return list.getFirst().getApprovalNo();
            }
            Thread.sleep(25);
        }
        fail("未检测到待审批单生成");
        return null;
    }

    private void setupRuntimeService() throws Exception {
        McpResourceService mcpResourceService = mock(McpResourceService.class);
        McpResourceCatalog catalog = new McpResourceCatalog(
                List.of(
                        new McpResourceCatalog.BusinessLine("BL000006", "物流平台", "logistics", List.of("th-saps"), List.of(), true),
                        new McpResourceCatalog.BusinessLine("BL000008", "保费分期", "scf", List.of("scf-order"), List.of(), true)
                ),
                List.of(
                        new McpResourceCatalog.Environment("TEST", "测试环境", false, true),
                        new McpResourceCatalog.Environment("PROD", "生产环境", true, true)
                ),
                List.of(
                        new McpResourceCatalog.DatabaseTarget("bl6-test-db", "BL000006", List.of("BL000006"), "TEST",
                                "物流测试库", "th-saps", List.of("th-saps"), "127.0.0.1", 3306, "th_saps", "ro", "pw", null,
                                List.of(new McpResourceCatalog.DatabaseTarget.DatabaseProfile("readonly", 100, 10, 65536))),
                        new McpResourceCatalog.DatabaseTarget("bl6-prod-db", "BL000006", List.of("BL000006"), "PROD",
                                "物流生产库", "th-saps", List.of("th-saps"), "127.0.0.1", 3306, "th_saps", "ro", "pw", null,
                                List.of(new McpResourceCatalog.DatabaseTarget.DatabaseProfile("readonly", 100, 10, 65536)))
                ),
                List.of(),
                Map.of(),
                Map.of()
        );
        McpCatalogResponse catalogResponse = objectMapper.convertValue(catalog, McpCatalogResponse.class);
        when(mcpResourceService.catalog()).thenReturn(catalogResponse);

        BusinessLineAccessConfigMapper accessConfigMapper = mock(BusinessLineAccessConfigMapper.class);
        BusinessLineAccessConfigEntity endpoint = new BusinessLineAccessConfigEntity();
        endpoint.setBusinessLineCode("BL000006");
        endpoint.setEnvironmentCode("TEST");
        endpoint.setEndpointType("ADMIN");
        endpoint.setEndpointName("物流后台");
        endpoint.setEndpointUrl("http://10.10.1.1");
        endpoint.setLoginUsername("ops_user");
        endpoint.setLoginPasswordEncrypted("enc:SuperSecretPwd123");
        endpoint.setEnabled(true);
        BusinessLineAccessConfigEntity prodEndpoint = new BusinessLineAccessConfigEntity();
        prodEndpoint.setBusinessLineCode("BL000006");
        prodEndpoint.setEnvironmentCode("PROD");
        prodEndpoint.setEndpointType("ADMIN");
        prodEndpoint.setEndpointName("物流生产后台");
        prodEndpoint.setEndpointUrl("http://10.10.1.2");
        prodEndpoint.setLoginUsername("prod_user");
        prodEndpoint.setLoginPasswordEncrypted("enc:ProdSecretPwd456");
        prodEndpoint.setEnabled(true);
        when(accessConfigMapper.findByBusinessLineCodes(List.of("BL000006"))).thenReturn(List.of(endpoint, prodEndpoint));

        cryptoService = mock(McpCryptoService.class);
        when(cryptoService.decrypt("enc:SuperSecretPwd123")).thenReturn("SuperSecretPwd123");
        when(cryptoService.decrypt("enc:ProdSecretPwd456")).thenReturn("ProdSecretPwd456");

        runtimeService = new McpRuntimeService(
                mcpResourceService,
                mock(IntakeService.class),
                mock(GitlabRepositoryService.class),
                accessConfigMapper,
                null,
                new AttachmentService(attachments),
                new AttachmentTextExtractionService(),
                cryptoService
        );
        integrationQueryService = mock(IntegrationQueryService.class);
        runtimeService.setIntegrationQueryService(integrationQueryService);
        runtimeService.setMcpAuthorizationService(authorizationService);
        runtimeService.setMcpRiskGovernanceService(riskGovernanceService);
        runtimeService.setMcpApprovalService(approvalService);
        runtimeService.setMcpExternalOutputMasker(outputMasker);
        runtimeService.setMcpGovernanceConfigService(governanceConfigService);
        runtimeService.setWecomApprovalFallback(new McpWecomApprovalFallback(wecomApprovals));
        tempAuditLog = Files.createTempFile("mcp-open-audit-", ".jsonl");
        runtimeService.setGatewayAuditLogger(new McpAuditLogger(objectMapper, tempAuditLog));
    }

    private void createPrerequisiteTables() {
        jdbcTemplate.execute("""
                CREATE TABLE sys_user (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  user_name VARCHAR(64) NOT NULL UNIQUE,
                  display_name VARCHAR(128),
                  email VARCHAR(128),
                  mobile VARCHAR(32),
                  wecom_userid VARCHAR(128),
                  avatar_url VARCHAR(512),
                  password_hash VARCHAR(255),
                  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                  must_change_password TINYINT(1) NOT NULL DEFAULT 0,
                  login_fail_count INT NOT NULL DEFAULT 0,
                  locked_until DATETIME NULL,
                  last_login_at DATETIME NULL,
                  last_login_ip VARCHAR(64) NULL,
                  deleted TINYINT(1) NOT NULL DEFAULT 0,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE sys_role (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  role_code VARCHAR(64) NOT NULL UNIQUE,
                  role_name VARCHAR(128) NOT NULL,
                  role_type VARCHAR(32) NOT NULL DEFAULT 'CUSTOM',
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  built_in TINYINT(1) NOT NULL DEFAULT 0,
                  remark VARCHAR(255),
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE sys_permission (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  permission_code VARCHAR(128) NOT NULL UNIQUE,
                  permission_name VARCHAR(128) NOT NULL,
                  permission_type VARCHAR(32) NOT NULL,
                  parent_code VARCHAR(128),
                  route_path VARCHAR(255),
                  sort_order INT NOT NULL DEFAULT 0,
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  remark VARCHAR(255)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE sys_user_role (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  user_id BIGINT NOT NULL,
                  role_id BIGINT NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE sys_role_permission (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  role_id BIGINT NOT NULL,
                  permission_code VARCHAR(128) NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE pm_business_line (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  business_line_code VARCHAR(32) NOT NULL UNIQUE,
                  business_line_name VARCHAR(128) NOT NULL,
                  enabled TINYINT(1) NOT NULL DEFAULT 1
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE pm_business_line_member (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  business_line_code VARCHAR(32) NOT NULL,
                  member_user_name VARCHAR(64) NOT NULL,
                  enabled TINYINT(1) NOT NULL DEFAULT 1
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE ai_provider_config (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  provider_code VARCHAR(64) NOT NULL,
                  enabled TINYINT(1) NOT NULL DEFAULT 1
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE ai_use_case_config (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  use_case_code VARCHAR(128) NOT NULL UNIQUE,
                  use_case_name VARCHAR(128) NOT NULL,
                  domain VARCHAR(32) NOT NULL,
                  description VARCHAR(1024),
                  provider_config_id BIGINT NOT NULL,
                  timeout_seconds INT,
                  json_schema_enabled TINYINT(1) NOT NULL DEFAULT 0,
                  prompt_template LONGTEXT,
                  prompt_variables_desc LONGTEXT,
                  enabled TINYINT(1) NOT NULL DEFAULT 0,
                  remark VARCHAR(512)
                )
                """);
        jdbcTemplate.update("INSERT INTO ai_provider_config (id, provider_code, enabled) VALUES (1, 'mock-provider', 1)");
        jdbcTemplate.update("INSERT INTO sys_role (id, role_code, role_name, role_type, enabled, built_in) VALUES (1, 'SUPER_ADMIN', '超级管理员', 'BUILT_IN', 1, 1)");
        jdbcTemplate.update("INSERT INTO sys_role (id, role_code, role_name, role_type, enabled, built_in) VALUES (2, 'DEV_ROLE', '研发角色', 'CUSTOM', 1, 0)");
        jdbcTemplate.update("INSERT INTO sys_role (id, role_code, role_name, role_type, enabled, built_in) VALUES (3, 'OTHER_ROLE', '其他角色', 'CUSTOM', 1, 0)");
    }

    private void seedUsersAndRoles() {
        String passHash = passwordEncoder.encode("Pass@123");
        jdbcTemplate.update("INSERT INTO sys_user (id, user_name, display_name, password_hash, status, deleted) VALUES (1, 'admin', '管理员', ?, 'ACTIVE', 0)", passHash);
        jdbcTemplate.update("INSERT INTO sys_user (id, user_name, display_name, password_hash, status, deleted) VALUES (2, 'dev_li', '李四', ?, 'ACTIVE', 0)", passHash);
        jdbcTemplate.update("INSERT INTO sys_user (id, user_name, display_name, password_hash, status, deleted) VALUES (3, 'other_user', '王五', ?, 'ACTIVE', 0)", passHash);
        jdbcTemplate.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (1, 1)");
        jdbcTemplate.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (2, 2)");
        jdbcTemplate.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (3, 3)");
        jdbcTemplate.update("INSERT INTO pm_business_line (business_line_code, business_line_name, enabled) VALUES ('BL000006', '物流平台', 1)");
        jdbcTemplate.update("INSERT INTO pm_business_line (business_line_code, business_line_name, enabled) VALUES ('BL000008', '保费分期', 1)");
        jdbcTemplate.update("INSERT INTO pm_business_line_member (business_line_code, member_user_name, enabled) VALUES ('BL000006', 'dev_li', 1)");
    }

    private static String pkceS256(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static Map<String, String> parseQuery(String url) {
        Map<String, String> map = new LinkedHashMap<>();
        String query = URI.create(url).getRawQuery();
        if (query == null) {
            return map;
        }
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                map.put(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }
}
