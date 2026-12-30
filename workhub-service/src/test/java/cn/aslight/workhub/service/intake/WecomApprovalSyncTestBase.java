package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalApproverEntity;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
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
 * 三张同步表和 REQ-47e72fa4 v1.2、v1.3 追加的两列直接执行迁移脚本原文（去掉 MySQL 专用的反引号、引擎与字符集子句）；
 * 附件表 pm_attachment 从 v1.3 起保存企微审批附件，这里只建用到的列。其余既有表也只建用到的列。
 */
public abstract class WecomApprovalSyncTestBase {
    protected static final String CORP = "demo";
    protected static final long NOW = 1_800_000_000L;
    /** 一张已同步完正文与附件的行（没有附件）用的正文 JSON。 */
    protected static final String SYNCED_CONTENT =
            "{\"department\":\"研发部\",\"fields\":[],\"opinions\":[],\"comments\":[],\"attachments\":[]}";
    private static final Path MIGRATIONS = Path.of("..", "workhub-bootstrap", "src", "main", "resources",
            "db", "schema", "mysql");
    private static final String SCHEMA_MIGRATION = "V20261217_235900__wecom_approval_sync.sql";
    private static final String CONTENT_MIGRATION = "V20261218_180000__wecom_approval_content.sql";
    private static final String STATUS_MIGRATION = "V20261218_193000__wecom_approval_content_status.sql";

    private Connection keepAlive;
    protected JdbcTemplate jdbc;
    protected WecomApprovalSyncMapper mapper;
    protected IntakeMapper intakeRecords;
    protected AttachmentMapper attachmentMapper;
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
        apply(SCHEMA_MIGRATION, 3, "迁移脚本应只含三条建表语句", true);
        // REQ-47e72fa4 v1.2、v1.3：正文列、同步状态列由增量迁移追加，同样执行脚本原文（H2 的 MySQL 模式认 MEDIUMTEXT）。
        apply(CONTENT_MIGRATION, 1, "正文迁移应只含一条加列语句", false);
        apply(STATUS_MIGRATION, 1, "状态迁移应只含一条加列语句", false);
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
        jdbc.execute("""
                CREATE TABLE pm_intake_record (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  source_type VARCHAR(32) NOT NULL DEFAULT '企微审批导入',
                  external_message_id VARCHAR(128) UNIQUE,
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
        configuration.addMapper(IntakeMapper.class);
        configuration.addMapper(AttachmentMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var session = new SqlSessionTemplate(factory.getObject());
        mapper = session.getMapper(WecomApprovalSyncMapper.class);
        intakeRecords = session.getMapper(IntakeMapper.class);
        attachmentMapper = session.getMapper(AttachmentMapper.class);
        transactions = new DataSourceTransactionManager(dataSource);
    }

    @AfterEach
    void closeDatabase() throws Exception {
        keepAlive.close();
    }

    /** 执行一份迁移脚本的原文；建表脚本去掉表尾的引擎与字符集子句。 */
    private void apply(String migration, int expected, String message, boolean createTable) throws Exception {
        String sql = Files.readString(MIGRATIONS.resolve(migration), StandardCharsets.UTF_8).replace("`", "");
        for (String statement : splitStatements(sql, expected, message)) {
            jdbc.execute(createTable
                    ? statement.replaceAll("\\)\\s*ENGINE=InnoDB DEFAULT CHARSET=utf8mb4\\s*$", ")").trim()
                    : statement.trim());
        }
    }

    /** 脚本只有 DDL 和行注释，按分号切分即可。 */
    private static List<String> splitStatements(String sql, int expected, String message) {
        List<String> statements = new ArrayList<>();
        for (String statement : sql.split(";")) {
            String body = statement.lines().filter(line -> !line.isBlank() && !line.stripLeading().startsWith("--"))
                    .reduce("", (left, right) -> left + "\n" + right).trim();
            if (!body.isEmpty()) {
                statements.add(body);
            }
        }
        assertTrue(statements.size() == expected, message);
        return statements;
    }

    /** 加正文列之前同步的存量行：没有正文，待补读。 */
    protected long seedApproval(String code, String type, long applyTime, int status, long syncedAt) {
        return seedApproval(code, type, applyTime, status, syncedAt, null, WecomApproval.ContentStatus.PENDING.code);
    }

    /** 已同步完正文的行（没有附件）。 */
    protected long seedSyncedApproval(String code, String type, long applyTime, int status, long syncedAt) {
        return seedApproval(code, type, applyTime, status, syncedAt, SYNCED_CONTENT,
                WecomApproval.ContentStatus.SYNCED.code);
    }

    protected long seedApproval(String code, String type, long applyTime, int status, long syncedAt, String contentJson,
                                int contentStatus) {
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
        row.setContentJson(contentJson);
        row.setContentStatus(contentStatus);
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

    /** 某张同步单入库的附件文件，按入库顺序。 */
    protected List<AttachmentEntity> attachmentRows(long approvalId) {
        return attachmentMapper.findByBizWithContent(approvalId, List.of(AttachmentService.WECOM_APPROVAL_ATTACHMENT));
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
