package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse;
import cn.aslight.workhub.model.agent.AgentScope;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

abstract class AgentMemoryFixture {
    protected final ObjectMapper json = new ObjectMapper();
    protected final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), ZoneOffset.UTC);
    @TempDir
    Path root;
    protected Connection keepAlive;
    protected JdbcDataSource dataSource;
    protected org.springframework.jdbc.core.JdbcTemplate jdbc;
    protected AgentMemoryMigrations migrations;
    protected AgentWorkspaceService workspaces;
    protected AgentMapper mapper;
    protected AgentMemoryService service;
    protected AgentMemoryStore store;
    protected AgentMemoryGrants grants;
    protected AgentDefinitionEntity agent;
    protected AgentDefinitionEntity otherAgent;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE pm_agent_definition(id VARCHAR(36) PRIMARY KEY,name VARCHAR(200),configuration_json TEXT,enabled BIT,owner_name VARCHAR(100),version BIGINT,created_at DATETIME(6),updated_at DATETIME(6),"
                // REQ-c051a911：定时挂在员工上，预警企微机器人地址也在员工表；REQ-d3447596：员工类型，列默认值同真实迁移
                + "schedule_mode VARCHAR(16),cron_expression VARCHAR(120),zone_id VARCHAR(60),misfire_policy VARCHAR(16),schedule_enabled BIT,"
                + "next_run_at DATETIME(6),schedule_instruction TEXT,last_scheduled_at DATETIME(6),schedule_version BIGINT,alert_webhook VARCHAR(700),"
                + "agent_type VARCHAR(16) NOT NULL DEFAULT 'PLATFORM')");
        // ai_credential_json：本轮密钥来源快照（REQ-d3447596）
        jdbc.execute("CREATE TABLE pm_agent_run(id VARCHAR(36) PRIMARY KEY,agent_id VARCHAR(36),trigger_key VARCHAR(128),requested_by VARCHAR(100),"
                + "configuration_json TEXT,specification_json TEXT,provider_binding_json TEXT,ai_credential_json TEXT,status VARCHAR(32),step_count INT,elapsed_millis BIGINT,"
                + "cancel_requested BIT,owner_token VARCHAR(64),lease_until DATETIME(6),external_handle TEXT,result_text TEXT,error_message TEXT,"
                + "version BIGINT,created_at DATETIME(6),updated_at DATETIME(6),conversation_id VARCHAR(36),message_id VARCHAR(36),tool_token VARCHAR(64))");
        jdbc.execute("CREATE TABLE pm_agent_audit(id VARCHAR(36) PRIMARY KEY,object_type VARCHAR(50),object_id VARCHAR(64),action VARCHAR(50),actor VARCHAR(100),payload_json TEXT,created_at DATETIME(6))");
        AgentConversationSchema.applyMemory(keepAlive);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        var permissions = mock(cn.aslight.workhub.service.auth.PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            var user = new cn.aslight.workhub.model.system.SysUserEntity();
            user.setId("owner".equals(invocation.getArgument(0)) ? 1L : 2L);
            user.setUserName(invocation.getArgument(0));
            return user;
        });
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation ->
                invocation.getArgument(0).equals(1L)
                        ? List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate")
                        : List.of("agent:view", "agent:task:view", "agent:task:operate"));
        var lines = mock(cn.aslight.workhub.dao.project.BusinessLineMapper.class);
        var line = new cn.aslight.workhub.model.project.BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);
        var access = new AgentAccessService(permissions, lines, mapper, json);
        var configs = mock(cn.aslight.workhub.service.system.SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        workspaces = new AgentWorkspaceService(cn.aslight.workhub.service.ai.TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, json, root.toString());
        store = new AgentMemoryStore(mapper, access, workspaces, json, clock,
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource)));
        grants = new AgentMemoryGrants(store);
        migrations = new AgentMemoryMigrations(store);
        service = new AgentMemoryService(store, new AgentMemoryRuntime(store, grants, mock(AgentRunStore.class)));
        agent = agent("agent-1", "owner");
        otherAgent = agent("agent-2", "other");
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) store.close();
        keepAlive.close();
    }

    protected AgentDefinitionEntity agent(String id, String owner) {
        var entity = new AgentDefinitionEntity(id, "叉车运维员", json.writeValueAsString(
                new AgentConfiguration("叉车运维员", "按职责回答", 1L, "model", List.of(new AgentScope("BL000012", "TEST")), null)),
                true, owner, 0, LocalDateTime.of(2026, 11, 28, 9, 0), LocalDateTime.of(2026, 11, 28, 9, 0));
        mapper.insertAgent(entity);
        mapper.initializeMemory(id, entity.createdAt());
        return entity;
    }

    protected Path memoryDirectory(String agentId) {
        return root.resolve(".memory-store").resolve(agentId).resolve("versions")
                .resolve(store.head(agentId).currentVersionId()).resolve("private");
    }

    protected String select(String question) {
        return AgentMemorySelector.select(store.current(agent.id()).visible(null).stream()
                .map(i -> new AgentMemorySelector.Source(i.reference(), i.entry().name(), false, () -> store.body(i)))
                .toList(), question, 0).text();
    }

    protected int auditCount(String action) throws Exception {
        try (var statement = keepAlive.createStatement(); var result = statement.executeQuery(
                "SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='MEMORY' AND action='" + action + "'")) {
            result.next();
            return result.getInt(1);
        }
    }

    protected String auditPayload(String action) throws Exception {
        try (var statement = keepAlive.createStatement(); var result = statement.executeQuery(
                "SELECT payload_json FROM pm_agent_audit WHERE object_type='MEMORY' AND action='" + action + "'")) {
            result.next();
            return result.getString(1);
        }
    }

    protected void chatRunRow(String runId, String agentId, String status) throws Exception {
        try (var statement = keepAlive.createStatement()) {
            statement.executeUpdate("INSERT INTO pm_agent_run(id,agent_id,status,step_count,elapsed_millis,cancel_requested,version) VALUES ('"
                    + runId + "','" + agentId + "','" + status + "',0,0,0,0)");
        }
    }

}
