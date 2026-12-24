package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeFlowMapper;
import cn.aslight.workhub.dao.intake.IntakeRequestMapper;
import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.dao.notification.NotificationMapper;
import cn.aslight.workhub.dao.system.SysPermissionMapper;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeFlowEntity;
import cn.aslight.workhub.model.intake.IntakeRequestEntity;
import cn.aslight.workhub.model.intake.IntakeRequestNodeEntity;
import cn.aslight.workhub.model.intake.IntakeRequestRoundEntity;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * REQ-d4ba7da5：需求单与审批流的测试基座，用 H2（MySQL 模式）跑生产 Mapper SQL。
 * 十张新表、三个新列和初始数据直接执行迁移脚本原文（去掉反引号、引擎与字符集子句），
 * 所以这里同时验证了迁移能在 MySQL 模式下完整执行。其余既有表只建用到的列。
 */
public abstract class IntakeRequestWorkflowTestBase {
    private static final Path MIGRATIONS = Path.of("..", "workhub-bootstrap", "src", "main", "resources",
            "db", "schema", "mysql");
    /** 企微审批的两张同步表，existsApprover 用。 */
    private static final String WECOM_MIGRATION = "V20261217_235900__wecom_approval_sync.sql";
    static final String WORKFLOW_MIGRATION = "V20261223_160000__intake_request_workflow.sql";

    private Connection keepAlive;
    protected JdbcTemplate jdbc;
    protected PlatformTransactionManager transactions;
    protected IntakeFlowMapper flowMapper;
    protected IntakeRequestMapper requestMapper;
    protected UserMapper userMapper;
    protected NotificationMapper notificationMapper;
    protected AttachmentMapper attachmentMapper;
    protected WecomApprovalSyncMapper wecomSyncMapper;
    protected SysUserMapper sysUserMapper;
    protected SysRoleMapper sysRoleMapper;
    protected SysPermissionMapper sysPermissionMapper;

    @BeforeEach
    void openWorkflowDatabase() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        createSupportTables();
        apply(WECOM_MIGRATION, true);
        apply(WORKFLOW_MIGRATION, false);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(IntakeFlowMapper.class, IntakeRequestMapper.class, UserMapper.class,
                NotificationMapper.class, AttachmentMapper.class, WecomApprovalSyncMapper.class,
                SysUserMapper.class, SysRoleMapper.class, SysPermissionMapper.class)) {
            configuration.addMapper(mapper);
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        SqlSessionFactory sessionFactory = factory.getObject();
        var session = new SqlSessionTemplate(sessionFactory);
        flowMapper = session.getMapper(IntakeFlowMapper.class);
        requestMapper = session.getMapper(IntakeRequestMapper.class);
        userMapper = session.getMapper(UserMapper.class);
        notificationMapper = session.getMapper(NotificationMapper.class);
        attachmentMapper = session.getMapper(AttachmentMapper.class);
        wecomSyncMapper = session.getMapper(WecomApprovalSyncMapper.class);
        sysUserMapper = session.getMapper(SysUserMapper.class);
        sysRoleMapper = session.getMapper(SysRoleMapper.class);
        sysPermissionMapper = session.getMapper(SysPermissionMapper.class);
        transactions = new DataSourceTransactionManager(dataSource);
    }

    @AfterEach
    void closeWorkflowDatabase() throws Exception {
        keepAlive.close();
    }

    /** 既有表：只建本需求的 SQL 会碰到的列。两个被加列的表先建成加列前的样子。 */
    private void createSupportTables() {
        jdbc.execute("""
                CREATE TABLE pm_intake_record (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  external_message_id VARCHAR(200),
                  approval_code VARCHAR(64),
                  deleted INT NOT NULL DEFAULT 0)
                """);
        jdbc.execute("""
                CREATE TABLE sys_notification (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  recipient_user_name VARCHAR(64) NOT NULL,
                  notification_type VARCHAR(64) NOT NULL,
                  title VARCHAR(255) NOT NULL,
                  content TEXT NULL,
                  business_line_code VARCHAR(128) NULL,
                  environment_code VARCHAR(64) NULL,
                  dedupe_key VARCHAR(255) NOT NULL,
                  read_flag TINYINT(1) NOT NULL DEFAULT 0,
                  read_at DATETIME NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (recipient_user_name, dedupe_key))
                """);
        jdbc.execute("""
                CREATE TABLE sys_user (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  user_name VARCHAR(64) NOT NULL,
                  display_name VARCHAR(100),
                  email VARCHAR(128),
                  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
                  wecom_userid VARCHAR(64),
                  deleted INT NOT NULL DEFAULT 0)
                """);
        jdbc.execute("""
                CREATE TABLE sys_role (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  role_code VARCHAR(64) NOT NULL,
                  role_name VARCHAR(100),
                  role_type VARCHAR(32),
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  built_in TINYINT(1) NOT NULL DEFAULT 0,
                  remark VARCHAR(255),
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE sys_user_role (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  user_id BIGINT NOT NULL,
                  role_id BIGINT NOT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (user_id, role_id))
                """);
        jdbc.execute("""
                CREATE TABLE sys_permission (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  permission_code VARCHAR(128) NOT NULL,
                  permission_name VARCHAR(128) NOT NULL,
                  permission_type VARCHAR(32) NOT NULL,
                  parent_code VARCHAR(128),
                  route_path VARCHAR(255),
                  sort_order INT NOT NULL DEFAULT 0,
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  remark VARCHAR(255),
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (permission_code))
                """);
        jdbc.execute("""
                CREATE TABLE sys_role_permission (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  role_id BIGINT NOT NULL,
                  permission_code VARCHAR(128) NOT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (role_id, permission_code))
                """);
        jdbc.execute("""
                CREATE TABLE sys_config_item (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  config_group VARCHAR(128) NOT NULL,
                  config_key VARCHAR(128) NOT NULL,
                  config_name VARCHAR(128) NOT NULL,
                  value_type VARCHAR(32) NOT NULL,
                  plain_value TEXT NULL,
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  remark VARCHAR(255),
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (config_group, config_key))
                """);
        jdbc.execute("""
                CREATE TABLE pm_attachment (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  biz_type VARCHAR(64) NOT NULL,
                  biz_id BIGINT NOT NULL,
                  file_name VARCHAR(255) NOT NULL,
                  storage_path VARCHAR(500),
                  content_type VARCHAR(128),
                  file_content BLOB,
                  file_size BIGINT,
                  file_sha256 CHAR(64),
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP)
                """);
        // 需求管理目录是既有权限，迁移里「需求提出人」角色要授它。
        jdbc.update("INSERT INTO sys_permission (permission_code, permission_name, permission_type, enabled)"
                + " VALUES ('intake:view', '需求管理', 'DIR', 1)");
    }

    /** 执行一份迁移脚本的原文；建表脚本去掉表尾的引擎与字符集子句。 */
    protected void apply(String migration, boolean createTable) throws Exception {
        apply(migration, createTable, statement -> true);
    }

    /** 只执行满足条件的语句；用来验证建表与插数据部分可重复执行。 */
    protected void apply(String migration, boolean createTable, java.util.function.Predicate<String> filter) throws Exception {
        String sql = Files.readString(MIGRATIONS.resolve(migration), StandardCharsets.UTF_8).replace("`", "");
        for (String statement : sql.split(";")) {
            String body = statement.lines()
                    .filter(line -> !line.isBlank() && !line.stripLeading().startsWith("--"))
                    .reduce("", (left, right) -> left + "\n" + right)
                    .replaceAll("\\)\\s*ENGINE=InnoDB DEFAULT CHARSET=utf8mb4\\s*$", ")")
                    .trim();
            if (!body.isEmpty() && filter.test(body)) {
                jdbc.execute(body);
            }
        }
    }

    /** 一个启用账号，带一个只授了这些权限码的角色；没有权限码时不建角色。 */
    protected long seedUser(String userName, String displayName, String... permissionCodes) {
        jdbc.update("INSERT INTO sys_user (user_name, display_name, status, deleted) VALUES (?, ?, 'ACTIVE', 0)",
                userName, displayName);
        Long userId = jdbc.queryForObject("SELECT id FROM sys_user WHERE user_name = ?", Long.class, userName);
        if (permissionCodes.length > 0) {
            jdbc.update("INSERT INTO sys_role (role_code, role_name, enabled) VALUES (?, ?, 1)",
                    "ROLE_" + userName, userName + "的角色");
            Long roleId = jdbc.queryForObject("SELECT id FROM sys_role WHERE role_code = ?", Long.class, "ROLE_" + userName);
            for (String code : permissionCodes) {
                jdbc.update("INSERT INTO sys_permission (permission_code, permission_name, permission_type, enabled)"
                                + " SELECT ?, ?, 'BUTTON', 1 WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE permission_code = ?)",
                        code, code, code);
                jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (?, ?)", roleId, code);
            }
            jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?)", userId, roleId);
        }
        return userId;
    }

    protected static long count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    protected static void assertCount(JdbcTemplate jdbc, String table, long expected) {
        assertEquals(expected, count(jdbc, table), table + " 的行数");
    }

    /** 一张需求单：只填必填项，状态与轮次号由调用方指定。 */
    protected long seedRequest(String requestNo, String applicantUserName, String status, int roundCount) {
        var request = new IntakeRequestEntity();
        request.setRequestNo(requestNo);
        request.setRequirementType(IntakeFlowEntity.TYPE_DEVELOPMENT);
        request.setTitle("需求 " + requestNo);
        request.setSummary("简介");
        request.setSubsidiary("测试子公司");
        request.setBusinessLineCode("BL_TEST");
        request.setDevOwnerUserName("dev");
        request.setApplicantUserName(applicantUserName);
        request.setStatus(status);
        request.setRoundCount(roundCount);
        request.setSubmittedAt(LocalDateTime.now());
        requestMapper.insert(request);
        return request.getId();
    }

    protected long seedRound(long requestId, int roundNo, String status, Integer currentNodeSeq) {
        var round = new IntakeRequestRoundEntity();
        round.setRequestId(requestId);
        round.setRoundNo(roundNo);
        round.setFlowId(1L);
        round.setStatus(status);
        round.setCurrentNodeSeq(currentNodeSeq);
        round.setSubmittedAt(LocalDateTime.now());
        requestMapper.insertRound(round);
        return round.getId();
    }

    protected long seedNode(long roundId, int seq, String status) {
        var node = new IntakeRequestNodeEntity();
        node.setRoundId(roundId);
        node.setSeq(seq);
        node.setName("节点" + seq);
        node.setApproveMode("OR");
        node.setApproverSource("FIXED");
        node.setStatus(status);
        requestMapper.insertNode(node);
        return node.getId();
    }
}
