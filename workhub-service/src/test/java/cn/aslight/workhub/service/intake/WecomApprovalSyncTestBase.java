package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.model.intake.WecomApprovalApproverEntity;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import org.apache.ibatis.session.Configuration;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-1a5980f6：用 H2（MySQL 模式）跑生产 Mapper SQL 的测试基座。
 * 三张同步表直接执行迁移脚本（去掉 MySQL 专用的引擎与字符集子句），既有表只建用到的列。
 */
public abstract class WecomApprovalSyncTestBase {
    protected static final String CORP = "demo";
    protected static final long NOW = 1_800_000_000L;
    private static final Path MIGRATION = Path.of("..", "workhub-bootstrap", "src", "main", "resources",
            "db", "schema", "mysql", "V20261217_235900__wecom_approval_sync.sql");

    private Connection keepAlive;
    protected JdbcTemplate jdbc;
    protected WecomApprovalSyncMapper mapper;
    protected PlatformTransactionManager transactions;

    @BeforeEach
    void openDatabase() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        // H2 没有 HEX()。生产 SQL 用它避开两表排序规则不一致（见 WecomApprovalSyncMapper.IMPORTED），
        // 这里注册等价实现，保证测试跑的是 SQL 原文。
        jdbc.execute("CREATE ALIAS HEX DETERMINISTIC FOR \"" + WecomApprovalSyncTestBase.class.getName() + ".hex\"");
        String sql = Files.readString(MIGRATION, StandardCharsets.UTF_8).replace("`", "");
        for (String statement : splitStatements(sql)) {
            jdbc.execute(statement.replaceAll("\\)\\s*ENGINE=InnoDB DEFAULT CHARSET=utf8mb4\\s*$", ")").trim());
        }
        jdbc.execute("""
                CREATE TABLE pm_intake_record (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  external_message_id VARCHAR(200),
                  approval_code VARCHAR(64),
                  deleted INT NOT NULL DEFAULT 0)
                """);
        jdbc.execute("""
                CREATE TABLE sys_user (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  user_name VARCHAR(64),
                  display_name VARCHAR(100),
                  wecom_userid VARCHAR(64),
                  deleted INT NOT NULL DEFAULT 0)
                """);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(WecomApprovalSyncMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(WecomApprovalSyncMapper.class);
        transactions = new DataSourceTransactionManager(dataSource);
    }

    @AfterEach
    void closeDatabase() throws Exception {
        keepAlive.close();
    }

    /** 脚本只有 CREATE TABLE 和行注释，按分号切分即可。 */
    private static List<String> splitStatements(String sql) {
        List<String> statements = new ArrayList<>();
        for (String statement : sql.split(";")) {
            String body = statement.lines().filter(line -> !line.isBlank() && !line.stripLeading().startsWith("--"))
                    .reduce("", (left, right) -> left + "\n" + right).trim();
            if (!body.isEmpty()) {
                statements.add(body);
            }
        }
        assertTrue(statements.size() == 3, "迁移脚本应只含三条建表语句");
        return statements;
    }

    protected long seedApproval(String code, String type, long applyTime, int status, long syncedAt) {
        var row = new WecomApprovalRecordEntity();
        row.setCorpId(CORP);
        row.setApprovalCode(code);
        row.setTemplateId("tpl-" + type);
        row.setTemplateType(type);
        row.setTemplateName("模板" + type);
        row.setApplyTime(applyTime);
        row.setStatus(status);
        row.setApplicantName("申请人" + code);
        row.setDetailHash("hash-" + code);
        row.setDetailSyncedAt(syncedAt);
        mapper.insertApproval(row);
        return row.getId();
    }

    protected void seedApprover(long approvalId, String userid) {
        var row = new WecomApprovalApproverEntity();
        row.setApprovalId(approvalId);
        row.setUserid(userid);
        row.setNodeIndex(1);
        row.setStepStatus(1);
        row.setOperatedAt(0L);
        mapper.insertApprovers(List.of(row));
    }

    protected void seedIntake(String externalMessageId, String approvalCode, int deleted) {
        jdbc.update("INSERT INTO pm_intake_record (external_message_id, approval_code, deleted) VALUES (?, ?, ?)",
                externalMessageId, approvalCode, deleted);
    }

    protected void seedUser(String userName, String displayName, String wecomUserid) {
        jdbc.update("INSERT INTO sys_user (user_name, display_name, wecom_userid, deleted) VALUES (?, ?, ?, 0)",
                userName, displayName, wecomUserid);
    }

    /** 与 MySQL 的 HEX(str) 一致：按 UTF-8 字节转大写十六进制，NULL 进 NULL 出。由上面的 CREATE ALIAS 调用。 */
    public static String hex(String value) {
        if (value == null) {
            return null;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            text.append(String.format("%02X", b & 0xff));
        }
        return text.toString();
    }
}
