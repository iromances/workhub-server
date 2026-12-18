package cn.aslight.workhub.service.system;

import cn.aslight.workhub.config.PaymentProperties;
import cn.aslight.workhub.dao.system.SysConfigMapper;
import cn.aslight.workhub.model.system.IntegrationConfigResponse;
import cn.aslight.workhub.model.system.IntegrationConfigSaveRequest;
import cn.aslight.workhub.model.system.IntegrationSystemEntity;
import cn.aslight.workhub.model.system.SysConfigSaveRequest;
import cn.aslight.workhub.service.agent.AgentJenkinsPolicy;
import cn.aslight.workhub.service.payment.PaymentCryptoService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 通过真实配置 Mapper、加密服务和事务代理验证专用表单以及通用入口边界。 */
class GitlabSettingsServiceTest {
    private static final String URL = "https://git.example/team";
    private static final String SECRET = "fixture-gitlab-value";
    private final ObjectMapper json = new ObjectMapper();
    private final SystemAuditService audit = mock(SystemAuditService.class);
    private Connection db;
    private JdbcTemplate jdbc;
    private SysConfigService configs;
    private GitlabSettingsService settings;
    private IntegrationConfigService integration;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        db = ds.getConnection();
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE sys_config_item (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT, config_group VARCHAR(128), config_key VARCHAR(128),
                  config_name VARCHAR(128), value_type VARCHAR(32), plain_value TEXT, encrypted_value TEXT,
                  masked_value VARCHAR(255), enabled TINYINT DEFAULT 1, remark VARCHAR(255),
                  created_at DATETIME DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (config_group, config_key))
                """);
        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(SysConfigMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(SysConfigMapper.class);
        var keys = new PaymentProperties();
        keys.setMasterKey("test-only");
        configs = new SysConfigService(mapper, new PaymentCryptoService(keys));
        settings = new GitlabSettingsService(configs);
        var catalog = mock(IntegrationCatalogService.class);
        var system = new IntegrationSystemEntity();
        system.setId(7L);
        system.setSystemCode("GITLAB");
        when(catalog.requireExisting(7L)).thenReturn(system);
        var target = new IntegrationConfigService(catalog, configs, mapper, mock(AgentJenkinsPolicy.class), audit, json, settings);
        var tx = new TransactionInterceptor();
        tx.setTransactionManager(new DataSourceTransactionManager(ds));
        tx.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(tx);
        integration = (IntegrationConfigService) proxy.getProxy();
    }

    @AfterEach
    void close() throws Exception {
        db.close();
    }

    @Test
    void savesEncryptedConnectionAndPreservesTokenOnlyAtSameAddress() {
        assertEquals("master", settings.productionBranch());
        assertEquals("master", integration.get(7L).getGitlab().productionBranch());
        assertThrows(IllegalArgumentException.class, () -> save(URL, "master", " "));
        var request = json.readValue("""
                {"gitlab":{"webApiUrl":"https://git.example/team/","sshHost":"git@git.example",
                "productionBranch":"master","accessToken":"fixture-gitlab-value"}}
                """, IntegrationConfigSaveRequest.class);
        assertEquals(SECRET, request.getGitlab().accessToken());
        var response = integration.save(7L, request, "admin", null);
        assertTrue(response.getGitlab().accessTokenConfigured());
        assertEquals(URL, settings.webApiUrl());
        assertEquals("git@git.example", settings.sshHost());
        assertEquals(SECRET, configs.requireSecretValue("gitlab.global", "accessToken"));
        assertFalse(json.writeValueAsString(response).contains(SECRET));
        assertFalse(json.writeValueAsString(request).contains(SECRET));
        assertFalse(settings.connection().toString().contains(SECRET));
        assertEquals(java.util.Map.of("webApiUrl", URL, "sshHost", "git@git.example",
                "accessTokenConfigured", true), settings.catalogSummary());
        assertFalse(json.writeValueAsString(configs.list(null, null)).contains(SECRET));
        verify(audit).operation("admin", "system:integration:update", "CONFIG_UPDATE", "SYS_INTEGRATION_SYSTEM",
                "7", null, "{systemCode=GITLAB, fields=webApiUrl,sshHost,productionBranch,accessToken}", "SUCCESS", null, null);
        String cipher = jdbc.queryForObject("SELECT encrypted_value FROM sys_config_item WHERE config_key='accessToken'", String.class);
        assertNotEquals(SECRET, cipher);
        jdbc.update("DELETE FROM sys_config_item WHERE config_key='productionBranch'");
        assertEquals("master", settings.productionBranch());
        assertEquals("stable/v1", save(URL, "stable/v1", null).productionBranch());
        assertEquals(cipher, jdbc.queryForObject("SELECT encrypted_value FROM sys_config_item WHERE config_key='accessToken'", String.class));
        assertThrows(IllegalArgumentException.class, () -> save(URL + "/other", "master", ""));
        assertEquals("stable/v1", settings.productionBranch());
        assertEquals(SECRET, settings.connection().accessToken());
        save(URL + "/other", "master", "replacement");
        assertEquals(URL + "/other", settings.connection().webApiUrl());
        assertEquals("replacement", settings.connection().accessToken());
    }

    @Test
    void readsMixedCaseLegacyKeysFromOneQuery() {
        save(URL, "master", SECRET);
        jdbc.update("UPDATE sys_config_item SET config_key=UPPER(config_key) WHERE config_key IN ('webApiUrl','accessToken')");
        var connection = settings.connection();
        assertEquals(URL, connection.webApiUrl());
        assertEquals(SECRET, connection.accessToken());
        assertTrue(integration.get(7L).getGitlab().accessTokenConfigured());
        assertThrows(IllegalArgumentException.class, () -> save("https://other.example", "master", null));
    }

    @Test
    void rejectsInvalidAddressesAndBranchesAndRollsBackWholeFormOnAuditFailure() {
        for (String address : List.of("file:///tmp/git", "https://user:secret@git.example", URL + "?token=secret")) {
            var ex = assertThrows(IllegalArgumentException.class, () -> save(address, "master", SECRET));
            assertFalse(ex.getMessage().contains("secret"));
        }
        for (String branch : List.of("main..release", "-C", "refs/heads/dev", "x.lock/dev", "HEAD")) {
            assertThrows(IllegalArgumentException.class, () -> save(URL, branch, SECRET));
        }
        assertThrows(IllegalArgumentException.class, () -> integration.save(7L, new IntegrationConfigSaveRequest(), "admin", null));
        save(URL, "master", SECRET);
        doThrow(new IllegalStateException("模拟写审计失败")).when(audit)
                .operation(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThrows(IllegalStateException.class, () -> save("https://other.example", "release", "replacement"));
        assertEquals(URL, settings.webApiUrl());
        assertEquals(SECRET, settings.accessToken());
        assertEquals("master", settings.productionBranch());
    }

    @Test
    void protectsOriginalAndTargetKeysAndLeavesOverridesAlone() {
        save(URL, "master", SECRET);
        var request = new SysConfigSaveRequest();
        request.setConfigName("业务线覆盖");
        request.setValueType("TEXT");
        request.setValue("https://git.example/group/test.git");
        request.setConfigGroup("gitlab.BL000001");
        request.setConfigKey("repoUrl");
        var legacy = configs.create(request);
        assertEquals(List.of("gitlab.BL000001"), integration.get(7L).getGitlab().businessLineOverrides());
        request.setEnabled(false);
        for (var row : configs.list("gitlab.global", null)) {
            request.setConfigGroup("gitlab.BL000002");
            request.setConfigKey("repoUrl");
            assertThrows(IllegalArgumentException.class, () -> configs.update(row.id(), request));
            request.setConfigGroup(" GITLAB.Global ");
            request.setConfigKey(row.configKey().toUpperCase());
            assertThrows(IllegalArgumentException.class, () -> configs.create(request));
            assertThrows(IllegalArgumentException.class, () -> configs.update(legacy.id(), request));
            assertThrows(IllegalArgumentException.class, () -> configs.update(row.id(), request));
        }
        assertEquals(SECRET, settings.connection().accessToken());
        jdbc.update("UPDATE sys_config_item SET enabled=0 WHERE config_key='accessToken'");
        assertFalse(integration.get(7L).getGitlab().accessTokenConfigured());
        assertThrows(IllegalArgumentException.class, () -> save(URL, "master", null));
    }

    private IntegrationConfigResponse.GitlabConfig save(String address, String branch, String token) {
        var request = new IntegrationConfigSaveRequest();
        request.setGitlab(new IntegrationConfigSaveRequest.GitlabSave(address, "git@git.example", branch, token));
        return integration.save(7L, request, "admin", null).getGitlab();
    }
}
