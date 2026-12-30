package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.agent.AgentOrgTaskMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.ops.OpsMonitorMapper;
import cn.aslight.workhub.dao.ops.signal.MonitorStatusTransitionMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolRequiredCheckMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolTaskMapper;
import cn.aslight.workhub.dao.ops.signal.SignalBatchMapper;
import cn.aslight.workhub.dao.ops.signal.SignalConfigMapper;
import cn.aslight.workhub.dao.ops.signal.SignalCursorMapper;
import cn.aslight.workhub.dao.ops.signal.SignalFingerprintMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ops.signal.SignalMergeRuleMapper;
import cn.aslight.workhub.dao.ops.signal.SignalRowMapper;
import cn.aslight.workhub.dao.ops.signal.SignalSourceMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.dao.ticket.TicketRecheckMapper;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalConfigEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.agent.AgentOrgTasks;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.OncallRosterService;
import cn.aslight.workhub.service.ops.PatrolAlertRouting;
import cn.aslight.workhub.service.ops.PatrolClosedLoopSchema;
import cn.aslight.workhub.service.ops.PatrolClosedLoopTestBase;
import cn.aslight.workhub.service.ops.PatrolNoticeSender;
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import cn.aslight.workhub.service.system.SystemAuditService;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-8537152e 阶段 2、3、4 的测试基座：H2 上建信号表、监测配置表并执行阶段 1 到 4 的真实迁移，用生产 Mapper；
 * 数字员工侧（员工、组织关系、报告、会话）与发送、审计用 mock。不连接业务数据库、不调用 AI。
 * 当前时间 2026-12-19T02:00Z；信号行的 created_at 是库端本地时间，这里统一用同一时刻的本地时间写。
 */
public abstract class PatrolSignalTestBase {
    protected static final String LINE = "BL000012";
    protected static final String ENV = "PROD";
    protected static final String OTHER_LINE = "BL000001";
    protected final PatrolClosedLoopTestBase.MutableClock clock = new PatrolClosedLoopTestBase.MutableClock(Instant.parse("2026-12-19T02:00:00Z"));
    private Connection keepAlive;
    protected JdbcTemplate jdbc;
    protected DataSourceTransactionManager manager;
    protected SignalRowMapper rowMapper;
    protected MonitorStatusTransitionMapper transitionMapper;
    protected SignalFingerprintMapper dictionaryMapper;
    protected SignalMergeRuleMapper ruleMapper;
    protected SignalIncidentMapper incidentMapper;
    protected SignalBatchMapper batchMapper;
    protected SignalConfigMapper configMapper;
    protected SignalCursorMapper cursorMapper;
    protected PatrolTaskMapper taskMapper;
    protected PatrolRequiredCheckMapper requiredCheckMapper;
    protected TicketRecheckMapper recheckMapper;
    protected IterationTicketLogMapper ticketLogMapper;
    protected SignalSourceMapper sourceMapper;
    protected OpsMonitorMapper monitorMapper;
    protected IterationTicketMapper ticketMapper;
    protected AgentMapper agentMapper;
    protected AgentOrgRelationMapper relationMapper;
    protected AgentOrgTaskMapper orgTaskMapper;
    protected AgentReportMapper reportMapper;
    protected AgentReportService reportService;
    protected AgentConversationService conversations;
    protected AgentExecutionCoordinator coordinator;
    protected OncallRosterService roster;
    protected UserMapper users;
    protected NotificationService notifications;
    protected WecomRobotMessageSender wecom;
    protected SystemAuditService audit;
    protected ObjectMapper json;
    protected SignalDefaults defaults;
    protected ClosedLoopSwitches switches;
    protected SignalSourceService sources;
    protected SignalConfigService configs;
    protected SignalIngestService ingest;
    protected MonitorStatusService monitorStatus;
    protected SignalNotifier notifier;
    protected SignalLifecycleService lifecycle;
    protected SignalMergeService merge;
    protected SignalBatchService batchService;
    protected PatrolTaskService patrolTasks;
    protected AgentOrgTasks orgTaskService;
    protected PatrolReconcileService patrolReconcile;
    protected SignalDispatchService dispatch;
    protected SignalQueryService queries;
    protected AgentDefinitionEntity agent;
    private long signalSequence = 1000;

    @BeforeEach
    protected void setUpSignalSchema() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        PatrolClosedLoopSchema.apply(keepAlive);
        try (var statement = keepAlive.createStatement()) {
            for (String sql : signalTableStatements()) statement.execute(sql);
            // 协作平台的回执与交接表（V20261216_180501、V20261216_180200 里的列）：v1.15 的迁移会读它们
            statement.execute("""
                    CREATE TABLE pm_collab_disposition (
                      run_id VARCHAR(64) NOT NULL, finding_key VARCHAR(128) NOT NULL, channel VARCHAR(24) NOT NULL,
                      outcome VARCHAR(24) NOT NULL, ticket_id BIGINT NULL, recorded_at DATETIME(6) NOT NULL,
                      PRIMARY KEY (run_id, finding_key, channel))
                    """);
            statement.execute("""
                    CREATE TABLE pm_collab_handoff (
                      id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL UNIQUE, ticket_id VARCHAR(32) NOT NULL,
                      phase VARCHAR(24) NOT NULL, baseline_digest CHAR(64) NOT NULL, proof LONGTEXT NOT NULL,
                      expired_at DATETIME(6) NULL, created_at DATETIME(6) NOT NULL,
                      UNIQUE (ticket_id, phase, baseline_digest))
                    """);
            statement.execute("""
                    CREATE TABLE ops_monitor_config (
                      id BIGINT NOT NULL AUTO_INCREMENT, monitor_type VARCHAR(32) NOT NULL, monitor_key VARCHAR(128) NOT NULL,
                      business_line_code VARCHAR(128) NOT NULL, environment_code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL,
                      enabled TINYINT(1) NOT NULL DEFAULT 1, last_status VARCHAR(32) NULL, last_message VARCHAR(1000) NULL,
                      last_checked_at DATETIME NULL, created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (id))
                    """);
            for (String sql : stage2Statements()) statement.execute(sql);
            for (String sql : PatrolClosedLoopSchema.migrationStatements("V20261223_020000__patrol_grading_baseline.sql")) {
                if (sql.contains("ops_monitor_status_transition")) statement.execute(sql);
            }
            for (String sql : stage3Statements()) statement.execute(sql);
            for (String sql : stage4Statements()) statement.execute(sql);
            for (String sql : exceptionCheckedStatements()) statement.execute(sql);
            for (String sql : windowCountsStatements()) statement.execute(sql);
            for (String sql : slowSqlSourceStatements()) statement.execute(sql);
            for (String sql : slowSqlIncidentCleanupStatements()) statement.execute(sql);
            for (String sql : slowSqlTicketCleanupStatements()) statement.execute(sql);
            for (String sql : migrationStatements("V20261227_100000__signal_incident_lifecycle.sql")) statement.execute(sql);
            for (String sql : migrationStatements("V20261227_210000__signal_incident_disposition.sql")) statement.execute(sql);
        }

        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(SignalSourceMapper.class, MonitorStatusTransitionMapper.class, SignalFingerprintMapper.class,
                SignalMergeRuleMapper.class, SignalIncidentMapper.class, SignalBatchMapper.class, SignalConfigMapper.class,
                SignalCursorMapper.class, PatrolTaskMapper.class, PatrolRequiredCheckMapper.class, SignalRowMapper.class,
                OpsMonitorMapper.class, IterationTicketMapper.class, IterationTicketLogMapper.class, TicketRecheckMapper.class)) {
            configuration.addMapper(mapper);
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        rowMapper = sessions.getMapper(SignalRowMapper.class);
        transitionMapper = sessions.getMapper(MonitorStatusTransitionMapper.class);
        dictionaryMapper = sessions.getMapper(SignalFingerprintMapper.class);
        ruleMapper = sessions.getMapper(SignalMergeRuleMapper.class);
        incidentMapper = sessions.getMapper(SignalIncidentMapper.class);
        batchMapper = sessions.getMapper(SignalBatchMapper.class);
        configMapper = sessions.getMapper(SignalConfigMapper.class);
        cursorMapper = sessions.getMapper(SignalCursorMapper.class);
        taskMapper = sessions.getMapper(PatrolTaskMapper.class);
        requiredCheckMapper = sessions.getMapper(PatrolRequiredCheckMapper.class);
        recheckMapper = sessions.getMapper(TicketRecheckMapper.class);
        ticketLogMapper = sessions.getMapper(IterationTicketLogMapper.class);
        sourceMapper = sessions.getMapper(SignalSourceMapper.class);
        monitorMapper = sessions.getMapper(OpsMonitorMapper.class);
        ticketMapper = sessions.getMapper(IterationTicketMapper.class);
        manager = new DataSourceTransactionManager(dataSource);

        agentMapper = mock(AgentMapper.class);
        relationMapper = mock(AgentOrgRelationMapper.class);
        orgTaskMapper = mock(AgentOrgTaskMapper.class);
        reportMapper = mock(AgentReportMapper.class);
        reportService = mock(AgentReportService.class);
        conversations = mock(AgentConversationService.class);
        coordinator = mock(AgentExecutionCoordinator.class);
        roster = mock(OncallRosterService.class);
        users = mock(UserMapper.class);
        notifications = mock(NotificationService.class);
        wecom = mock(WecomRobotMessageSender.class);
        audit = mock(SystemAuditService.class);
        json = new ObjectMapper();
        stubAgentSide();

        defaults = new SignalDefaults(24, 10, 50, 7, 7, 200, 30, 60, 10, 1, 60, 24, 20, 50, 10, 10, 3, "XXL_JOB", 200, 20000, false, 1440);
        switches = new ClosedLoopSwitches(true, true, true, false, "platform-owner", 24);
        sources = new SignalSourceService(sourceMapper, audit, json);
        configs = new SignalConfigService(configMapper, defaults, agentMapper, roster, audit, json);
        ingest = new SignalIngestService(rowMapper, transitionMapper, sources);
        monitorStatus = new MonitorStatusService(monitorMapper, transitionMapper);
        routingAndNotifier();
        lifecycle = new SignalLifecycleService(incidentMapper, ticketMapper, ticketLogMapper,
                mock(cn.aslight.workhub.service.ops.grading.PatrolDecisionService.class), notifier);
        merge = new SignalMergeService(rowMapper, transitionMapper, dictionaryMapper, ruleMapper, incidentMapper, cursorMapper, ticketMapper,
                sources, configs, defaults, notifier, relationMapper, manager, json, lifecycle, clock);
        batchService = new SignalBatchService(batchMapper, incidentMapper, dictionaryMapper, taskMapper, agentMapper, reportMapper, reportService,
                ticketMapper, configs, defaults, notifier, manager, clock);
        patrolTasks = new PatrolTaskService(taskMapper, requiredCheckMapper, reportService, reportMapper, agentMapper, json, manager, clock);
        // 回报给负责人的入口（AgentOrgTasks）用 mock：发不出发出的断言都落在它上面
        orgTaskService = mock(AgentOrgTasks.class);
        patrolReconcile = new PatrolReconcileService(agentMapper, relationMapper, orgTaskMapper, taskMapper, requiredCheckMapper,
                reportService, incidentMapper, batchMapper, ticketMapper, configs, defaults, json, clock);
        patrolReconcile.wire(orgTaskService, coordinator);
        dispatch = new SignalDispatchService(incidentMapper, batchMapper, taskMapper, configs, defaults, agentMapper, relationMapper, notifier,
                batchService, patrolTasks, manager, clock);
        queries = new SignalQueryService(incidentMapper, batchMapper, dictionaryMapper, ruleMapper, rowMapper, taskMapper, agentMapper,
                reportMapper, audit, json, lifecycle, clock);
    }

    private void stubAgentSide() {
        agent = new AgentDefinitionEntity("agent-1", "巡检员工甲", "{\"name\":\"巡检员工甲\",\"description\":\"巡检\",\"providerConfigId\":1,"
                + "\"scopes\":[{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"" + ENV + "\"}],"
                + "\"maxSteps\":60,\"maxRunSeconds\":1800,\"maxConcurrentRuns\":1}", true, "owner-a",
                1, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0));
        when(agentMapper.findAgent(anyString())).thenReturn(null);
        when(agentMapper.findAgent("agent-1")).thenReturn(agent);
        when(agentMapper.listAgents(isNull(), eq(0), eq(500))).thenReturn(List.of(agent));
        when(relationMapper.listByLine(anyString())).thenReturn(List.of());
        when(reportService.count(anyString())).thenReturn(0L);
        when(reportService.findings(anyString())).thenReturn(null);
        when(roster.businessLines()).thenReturn(List.of(
                new PatrolConfigOptions.BusinessLineOption(LINE, "测试线一", List.of("PROD", "TEST")),
                new PatrolConfigOptions.BusinessLineOption(OTHER_LINE, "测试线二", List.of("PROD"))));
        when(roster.resolve(anyString(), anyString(), any())).thenReturn(List.of("oncall-a"));
        when(users.findActiveUsers()).thenReturn(List.of());
        when(users.findBusinessLineMembers(anyString())).thenReturn(List.of());
        when(conversations.startPatrolTurn(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(new AgentConversationService.SystemTurn("conv-1", "msg-1", run("run-1", "QUEUED")));
    }

    private void routingAndNotifier() {
        PatrolAlertRouting routing = new PatrolAlertRouting(switches, mock(cn.aslight.workhub.service.ops.NotifyPolicyService.class), roster,
                mock(cn.aslight.workhub.dao.ops.PatrolAlertStateMapper.class), new PatrolNoticeSender(notifications, wecom), users);
        notifier = new SignalNotifier(routing, notifications, switches, audit, json);
    }

    @AfterEach
    protected void closeSignalSchema() throws Exception {
        keepAlive.close();
    }

    /** 让分发起真实的会话调用：由测试注入。 */
    protected void wireTurnStarter() {
        dispatch.wire(conversations, coordinator);
    }

    // ---- 测试数据 ----

    private long nextId() {
        return ++signalSequence;
    }

    /** 写一行信号：源内唯一 ID 自增，created_at 是库端本地时间。 */
    protected long signal(String line, String service, String title, String message, String stack, String errorType) {
        return signal(line, ENV, service, title, message, stack, errorType, "ELK", clock.instant().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime());
    }

    protected long signal(String line, String environment, String service, String title, String message, String stack, String errorType,
                          String sourceType, LocalDateTime createdAt) {
        return insertSignal(line, environment, service, title, message, stack, errorType, sourceType, createdAt, "SYSTEM_ERROR");
    }

    /** 写一行系统预警归入「慢 SQL」的日志：类别 SLOW_SQL，来源仍是 ELK，标题是 logger 名（Design §13.2）。 */
    protected long slowSql(String line, String service, String message) {
        LocalDateTime createdAt = clock.instant().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime();
        return insertSignal(line, ENV, service, "com.alibaba.druid.filter.stat.StatFilter", message, null, null, "ELK", createdAt, "SLOW_SQL");
    }

    /** 写一行 xxl-job 任务失败信号（REQ-c7c6b289）：来源 XXL_JOB_TASK，标题是任务，分类 XXL_JOB_FAILURE。 */
    protected long taskSignal(String service, String title, String message, String stack) {
        LocalDateTime createdAt = clock.instant().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime();
        return insertSignal(LINE, ENV, service, title, message, stack, null, "XXL_JOB_TASK", createdAt, "XXL_JOB_FAILURE");
    }

    /**
     * REQ-c7c6b289 的来源迁移：登记任务失败来源并停用整库状态来源。建表时默认不执行——状态类链路的既有用例要验证
     * XXL_JOB 启用时的行为——用到的测试自己执行。
     */
    protected void applyXxlJobTaskSourceMigration() throws Exception {
        for (String sql : migrationStatements("V20261226_180000__patrol_xxl_job_task_signal_source.sql")) jdbc.execute(sql);
    }

    private long insertSignal(String line, String environment, String service, String title, String message, String stack, String errorType,
                              String sourceType, LocalDateTime createdAt, String eventCategory) {
        long id = nextId();
        jdbc.update("""
                INSERT INTO ops_system_alert_event(business_line_code, environment_code, service_name, log_level, event_category, title, message,
                                                   error_type, stack_trace, occurred_at, source_type, source_event_id, created_at)
                VALUES (?, ?, ?, 'ERROR', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, line, environment, service, eventCategory, title, message, errorType, stack, createdAt, sourceType, "src-" + id, createdAt);
        return jdbc.queryForObject("SELECT id FROM ops_system_alert_event WHERE source_event_id = ?", Long.class, "src-" + id);
    }

    /** 为一条业务线建启用的信号配置。 */
    protected SignalConfigEntity enableLine(String line, String environment, String agentId, boolean directNotify) {
        SignalConfigEntity entity = new SignalConfigEntity();
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        entity.setEnabled(true);
        entity.setAgentId(agentId);
        entity.setDirectNotifyEnabled(directNotify);
        entity.setCreatedAt(LocalDateTime.of(2026, 12, 19, 2, 0));
        entity.setUpdatedAt(LocalDateTime.of(2026, 12, 19, 2, 0));
        configMapper.insert(entity);
        return configMapper.find(line, environment);
    }

    /** 一条还没落库的配置行：时间已填好，由测试改字段后用 configMapper 插入。 */
    protected static SignalConfigEntity configRow(String line, String environment) {
        SignalConfigEntity entity = new SignalConfigEntity();
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        entity.setEnabled(false);
        entity.setDirectNotifyEnabled(false);
        entity.setCreatedAt(LocalDateTime.of(2026, 12, 19, 2, 0));
        entity.setUpdatedAt(LocalDateTime.of(2026, 12, 19, 2, 0));
        return entity;
    }

    /** 一条应检项：code 是检查项编号，标题统一为“检查 编号”。 */
    protected PatrolRequiredCheckEntity requiredCheck(String line, String environment, String code, boolean enabled) {
        return requiredCheck(line, environment, code, enabled, null, null);
    }

    protected PatrolRequiredCheckEntity requiredCheck(String line, String environment, String code, boolean enabled, String params,
                                                      String evidence) {
        PatrolRequiredCheckEntity entity = new PatrolRequiredCheckEntity();
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        entity.setCheckCode(code);
        entity.setCategory("LOG");
        entity.setTitle("检查 " + code);
        entity.setParamsJson(params);
        entity.setEvidenceRequirement(evidence);
        entity.setDefaultSeverity("P1");
        entity.setEnabled(enabled);
        entity.setSortOrder(0);
        entity.setOrigin("MANUAL");
        entity.setCreatedBy("tester");
        entity.setCreatedAt(nowUtc());
        entity.setUpdatedAt(nowUtc());
        requiredCheckMapper.insert(entity);
        return entity;
    }

    /** 一条组织关系（lineCode 为空串表示不限业务线）。 */
    protected static AgentOrgRelationEntity relation(String id, String superior, String subordinate, String line) {
        return new AgentOrgRelationEntity(id, superior, subordinate, line, "巡检", "admin",
                LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0));
    }

    /** 一名数字员工（不带定时）。 */
    protected static AgentDefinitionEntity staff(String id, String name, String scopesJson) {
        return new AgentDefinitionEntity(id, name, "{\"name\":\"" + name + "\",\"description\":\"巡检\",\"providerConfigId\":1,"
                + "\"scopes\":" + scopesJson + ",\"maxSteps\":60,\"maxRunSeconds\":1800,\"maxConcurrentRuns\":1}", true,
                "owner-" + id, 1, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0));
    }

    /** 一张带签名的工单。 */
    protected IterationTicketEntity ticket(String line, String signature, String status) {
        IterationTicketEntity entity = new IterationTicketEntity();
        entity.setTicketNo("TK-" + nextId());
        entity.setTitle("问题");
        entity.setSeverity("P1");
        entity.setStatus(status);
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(ENV);
        entity.setSourceType("AGENT_PATROL");
        entity.setSignature(signature);
        entity.setOccurrenceCount(1); // 与自动建单一致：建单即记第 1 次
        entity.setProblemSummary("x");
        entity.setEvidenceSummary("x");
        entity.setRootCause("x");
        entity.setFixSuggestion("x");
        entity.setCreatedBy("tester");
        entity.setCreatedAt(LocalDateTime.of(2026, 12, 19, 2, 0));
        entity.setUpdatedAt(LocalDateTime.of(2026, 12, 19, 2, 0));
        ticketMapper.insert(entity);
        return entity;
    }

    protected static AgentRunEntity run(String id, String status) {
        return run(id, status, ENV);
    }

    protected static AgentRunEntity run(String id, String status, String environment) {
        String spec = """
                {"scopes":[{"businessLineCode":"%s","environmentCode":"%s"}]}
                """.formatted(LINE, environment);
        return new AgentRunEntity(id, "agent-1", "trigger", "owner-a", "{}", spec, "{}", status, 0, 0, false,
                null, null, null, null, null, 0, LocalDateTime.of(2026, 12, 19, 2, 0), LocalDateTime.of(2026, 12, 19, 2, 0),
                "conv-1", "msg-1", null);
    }

    protected ObjectNode finding(String key, String signature, String disposition, String verification) {
        ObjectNode node = json.createObjectNode();
        node.put("key", key).put("title", "发现 " + key).put("severity", "P1").put("signature", signature)
                .put("disposition", disposition).put("verificationStatus", verification).put("domain", "SYSTEM_ALERT").put("analysis", "分析");
        return node;
    }

    protected long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    // ---- 建表与迁移 ----

    /** 信号表：与 V1 及其后的增量迁移等价的结构（不含与本需求无关的查询索引）。 */
    private static List<String> signalTableStatements() {
        return List.of("""
                CREATE TABLE ops_system_alert_event (
                  id BIGINT NOT NULL AUTO_INCREMENT, business_line_code VARCHAR(128) NOT NULL, environment_code VARCHAR(64) NOT NULL,
                  subsystem_name VARCHAR(128) NULL, service_name VARCHAR(128) NOT NULL, log_level VARCHAR(32) NOT NULL,
                  event_category VARCHAR(32) NOT NULL DEFAULT 'SYSTEM_ERROR', title VARCHAR(255) NULL, message TEXT NULL,
                  error_type VARCHAR(255) NULL, stack_trace TEXT NULL, trace_id VARCHAR(128) NULL, request_id VARCHAR(128) NULL,
                  occurred_at DATETIME NOT NULL, source_type VARCHAR(32) NOT NULL DEFAULT 'LOCAL', source_event_id VARCHAR(64) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (id),
                  UNIQUE (source_event_id, business_line_code, environment_code, service_name))
                """);
    }

    /** 阶段 2 迁移：去掉注释行后按分号拆分，与 Flyway 执行的结果一致。 */
    static List<String> stage2Statements() throws Exception {
        List<String> statements = new ArrayList<>();
        for (String statement : stage2Sql().replaceAll("(?m)^\\s*--.*$", "").split(";")) {
            if (!statement.isBlank()) statements.add(statement.strip());
        }
        return statements;
    }

    /** 阶段 3 迁移：应检清单表、巡检任务的例外回报列与两个索引。 */
    static List<String> stage3Statements() throws Exception {
        List<String> statements = new ArrayList<>();
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", "V20261219_130000__patrol_stage3.sql");
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", "V20261219_130000__patrol_stage3.sql");
        }
        for (String statement : Files.readString(path).replace("\r\n", "\n").replaceAll("(?m)^\s*--.*$", "").split(";")) {
            if (!statement.isBlank()) statements.add(statement.strip());
        }
        return statements;
    }

    /** 阶段 4 迁移：工单复查的记录表。 */
    static List<String> stage4Statements() throws Exception {
        List<String> statements = new ArrayList<>();
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", "V20261219_140000__patrol_stage4.sql");
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", "V20261219_140000__patrol_stage4.sql");
        }
        for (String statement : Files.readString(path).replace("\r\n", "\n").replaceAll("(?m)^\s*--.*$", "").split(";")) {
            if (!statement.isBlank()) statements.add(statement.strip());
        }
        return statements;
    }

    /** 联调修正的迁移（阶段 3 之后）：巡检任务的「例外已检查」列，与「例外已回报」分开记。 */
    static List<String> exceptionCheckedStatements() throws Exception {
        return migrationStatements("V20261219_150000__patrol_exception_checked.sql");
    }

    /** 缺陷修正的迁移：事件表的 window_counts 加宽为 TEXT，放得下一个保留周期的分钟桶。 */
    static List<String> windowCountsStatements() throws Exception {
        return migrationStatements("V20261220_010000__signal_incident_window_counts_text.sql");
    }

    /** v1.9 的迁移：把慢 SQL 登记为默认停用的内置信号源 ELK_SLOW_SQL。 */
    static List<String> slowSqlSourceStatements() throws Exception {
        return migrationStatements("V20261220_210000__patrol_signal_slow_sql_source.sql");
    }

    /** v1.11 的迁移：删除存量的慢 SQL 事件，清掉慢 SQL 原始行上的归并结果。 */
    static List<String> slowSqlIncidentCleanupStatements() throws Exception {
        return migrationStatements("V20261220_220000__patrol_signal_slow_sql_incident_cleanup.sql");
    }

    /** v1.15 的迁移：启动时删除还没开始任何环节的慢 SQL 工单，以及之后找不到工单的流转日志与回执。 */
    static List<String> slowSqlTicketCleanupStatements() throws Exception {
        return migrationStatements("V20261221_010000__patrol_signal_slow_sql_ticket_cleanup.sql");
    }

    protected static List<String> migrationStatements(String file) throws Exception {
        List<String> statements = new ArrayList<>();
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        }
        for (String statement : Files.readString(path).replace("\r\n", "\n").replaceAll("(?m)^\s*--.*$", "").split(";")) {
            if (!statement.isBlank()) statements.add(statement.strip());
        }
        return statements;
    }

    public static String stage2Sql() throws Exception {
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", "V20261219_110000__patrol_signal_stage2.sql");
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", "V20261219_110000__patrol_signal_stage2.sql");
        }
        return Files.readString(path).replace("\r\n", "\n");
    }

    /** 让通报能到达人：oncall-a 是平台启用的值班用户（P0、P1 发给他），member-a 是业务线成员（P2 与退回时发给他）。 */
    protected void deliverToOncall() {
        when(users.findActiveUsers()).thenReturn(List.of(new UserOptionResponse("oncall-a", "值班甲", LINE)));
        when(users.findBusinessLineMembers(anyString())).thenReturn(List.of(new UserOptionResponse("member-a", "成员甲", LINE)));
    }

    /** 当前时刻（UTC），与信号表一致。 */
    protected LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    protected static final String SERVICE = "demo-pay";
    protected static final String STACK = "java.lang.IllegalStateException: 订单 123 扣款失败\n\tat com.demo.pay.PayService.deduct(PayService.java:88)";

    /** 第 index 个互不相同的指纹的堆栈：应用帧的方法名不同。同一个 index 的不同写法属于同一个指纹。 */
    protected static String stackOf(int index) {
        return "java.lang.IllegalStateException: 订单 123 扣款失败\n\tat com.demo.pay.PayService.deduct" + index + "(PayService.java:88)";
    }

    /** 写一行属于第 index 个指纹的信号；message 里的数字不影响指纹。 */
    protected long distinctSignal(int index, String message) {
        return signal(LINE, SERVICE, "cn.demo.Logger" + index, message, stackOf(index), null);
    }

    /** 写 n 个互不相同的新指纹并归并：成为 n 个待派事件（该线需已启用）。 */
    protected List<SignalIncidentEntity> pendingIncidents(int count) {
        for (int index = 0; index < count; index++) distinctSignal(index, "订单 " + (100 + index) + " 扣款失败");
        merge.ingest();
        return incidentMapper.listPending(nowUtc().plusYears(1), 500);
    }

    /** 一份覆盖这些事件的报告发现（全部同一结论），并把报告服务 stub 成“这个轮次有这份报告”。 */
    protected tools.jackson.databind.JsonNode reportCovering(List<SignalIncidentEntity> incidents, String disposition) {
        var array = json.createArrayNode();
        var evidence = json.createArrayNode();
        int ordinal = 0;
        for (SignalIncidentEntity incident : incidents) {
            String key = "e" + (++ordinal);
            array.add(finding(key, incident.getFingerprint(), disposition, "VERIFIED"));
            evidence.addObject().put("key", "proof-" + key).put("targetType", "FINDING").put("targetKey", key)
                    .put("source", "巡检日志").put("result", "核实完成").put("environment", incident.getEnvironmentCode())
                    .put("observedAt", clock.instant().toString());
        }
        var findings = json.createObjectNode();
        findings.set("findings", array);
        findings.set("evidence", evidence);
        findings.put("reportType", "INSPECTION");
        findings.put("title", "信号核实报告").put("conclusion", "核实完成");
        when(reportService.count(anyString())).thenReturn((long) incidents.size());
        when(reportService.findings(anyString())).thenReturn(findings);
        return findings;
    }

    /** 一次失败的轮次记录。 */
    protected static AgentRunEntity failedRun(String id, String errorMessage) {
        return new AgentRunEntity(id, "agent-1", "trigger", "owner-a", "{}", "{}", "{}", "FAILED", 0, 0, false,
                null, null, null, null, errorMessage, 0, LocalDateTime.of(2026, 12, 19, 2, 0), LocalDateTime.of(2026, 12, 19, 2, 0),
                "conv-1", "msg-1", null);
    }

    /** 未结束的批次（每线会话位为 1 时只有一个）。 */
    protected SignalBatchEntity unfinishedBatch() {
        List<SignalBatchEntity> unfinished = batchMapper.listUnfinished();
        assertEquals(1, unfinished.size(), "该线同时只有一个未结束批次");
        return unfinished.getFirst();
    }

    /** 会话实体：值班会话换班测试用。 */
    protected static AgentConversationEntity conversation(String id, String sourceRef, LocalDateTime createdAt) {
        return new AgentConversationEntity(id, "agent-1", "信号核实", "native-1", "ZCODE", 1, "owner-a", 1, createdAt, createdAt,
                AgentConversationEntity.SIGNAL, sourceRef);
    }
}
