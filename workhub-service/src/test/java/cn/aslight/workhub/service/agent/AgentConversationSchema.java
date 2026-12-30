package cn.aslight.workhub.service.agent;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.HexFormat;

/**
 * REQ-5e0a9e11：在 H2（MODE=MySQL）上应用会话迁移的结构部分（三张新表 + pm_agent_run 新列与索引）。
 * H2 不支持单条 ALTER 同时 ADD COLUMN/ADD KEY（与 AgentInspectionServiceTest 对旧迁移的处理口径一致），
 * 拆成等价的多条 ALTER；提示词场景的 guarded 插入属 MySQL 方言（SET @tpl := / SHA2），由专项迁移测试覆盖。
 * 类与 {@link #sha2} 为 public：H2 函数别名经反射调用，包私有类不可达。
 */
public final class AgentConversationSchema {
    private static final String MIGRATION_FILE = "V20261128_170000__agent_conversation.sql";
    private static final String SCENE_MARKER = "-- agent.chat.context";

    private AgentConversationSchema() {
    }

    /** H2 函数别名（CREATE ALIAS SHA2）：等价 MySQL SHA2(value, bits)，供 prompt_checksum 计算使用。 */
    public static String sha2(String value, int bits) {
        try {
            String algorithm = bits == 0 || bits == 256 ? "SHA-256" : "SHA-" + bits;
            return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    static void apply(Connection connection) throws Exception {
        ScriptUtils.executeSqlScript(connection, new org.springframework.core.io.FileSystemResource(
                "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261229_190000__agent_chat_input.sql"));
        String sql = migrationText();
        String ddl = sql.substring(0, sql.indexOf(SCENE_MARKER));
        StringBuilder rewritten = new StringBuilder();
        for (String line : ddl.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.startsWith("ADD COLUMN ") || trimmed.startsWith("ADD KEY ")) {
                String clause = trimmed;
                if (clause.endsWith(",")) clause = clause.substring(0, clause.length() - 1);
                if (clause.endsWith(";")) clause = clause.substring(0, clause.length() - 1);
                rewritten.append("ALTER TABLE pm_agent_run ").append(clause).append(";\n");
            } else if (trimmed.equals("ALTER TABLE pm_agent_run")) {
                continue;
            } else {
                rewritten.append(line).append('\n');
            }
        }
        ScriptUtils.executeSqlScript(connection, new ByteArrayResource(rewritten.toString().getBytes(StandardCharsets.UTF_8)));
    }

    static void applyMemory(Connection connection) throws Exception {
        String name = "V20261223_010000__agent_memory_versions.sql";
        Path file = Path.of("workhub-bootstrap/src/main/resources/db/schema/mysql", name);
        if (!Files.isRegularFile(file)) file = Path.of("..").resolve(file);
        ScriptUtils.executeSqlScript(connection, new ByteArrayResource(Files.readAllBytes(file)));
    }

    /** 迁移全文（提示词场景部分由专项测试处理）；兼容从仓库根或 workhub-service 目录启动的测试。 */
    static String migrationText() {
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", MIGRATION_FILE);
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", MIGRATION_FILE);
        }
        try {
            // core.autocrlf 检出为 CRLF 时统一按 LF 处理，避免语句拆分受影响。
            return Files.readString(path).replace("\r\n", "\n");
        } catch (Exception ex) {
            throw new IllegalStateException("无法读取会话迁移文件: " + path.toAbsolutePath(), ex);
        }
    }

    /** 提示词场景部分（guarded 插入）：H2 缺少 SET @tpl := 与 SHA2 方言，专项测试做等价替换后执行。 */
    static String sceneText() {
        String sql = migrationText();
        return sql.substring(sql.indexOf(SCENE_MARKER));
    }
}
