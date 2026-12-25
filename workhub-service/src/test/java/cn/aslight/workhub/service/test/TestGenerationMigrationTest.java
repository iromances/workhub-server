package cn.aslight.workhub.service.test;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-e28a2785 T-21：生成任务表、两个 AI 场景和默认技能引用的迁移能在 H2 上执行。
 * 提示词只有输入说明和输出格式、留了 {@code ${skills}}；校验和与模板一致；重跑不改版本、不重复插。
 * 类必须是 public：H2 用反射调用这里登记的 SHA2，非 public 的类它访问不了。
 */
public class TestGenerationMigrationTest {
    private static final String MIGRATION = "V20261225_010400__test_ai_generation.sql";
    private static final String FIRST_SCENE = "INSERT INTO `ai_use_case_config` (";
    private static final Pattern SESSION_TEMPLATE = Pattern.compile("SET @tpl := '([\\s\\S]*?)';");

    @Test
    void migrationCreatesTheTaskTableAndSeedsBothScenesWithTheirSkills() throws Exception {
        String sql = TestMigrationTestSupport.migrationSql(MIGRATION);
        assertFalse(sql.toUpperCase().contains("DROP TABLE"), "迁移脚本不得包含删表语句");

        JdbcTemplate jdbc = freshDatabase();
        // 这些表在共享库里早就有；这里只建迁移要用到的骨架
        jdbc.execute("CREATE TABLE ai_provider_config (id BIGINT AUTO_INCREMENT PRIMARY KEY, enabled INT)");
        jdbc.execute("CREATE TABLE ai_use_case_config (id BIGINT AUTO_INCREMENT PRIMARY KEY, use_case_code VARCHAR(64),"
                + " use_case_name VARCHAR(128), domain VARCHAR(32), description VARCHAR(500), provider_config_id BIGINT,"
                + " timeout_seconds INT, json_schema_enabled INT, schema_classpath VARCHAR(255), prompt_template TEXT,"
                + " prompt_variables_desc TEXT, prompt_version INT, prompt_checksum VARCHAR(64), enabled INT, remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE pm_skill (id BIGINT AUTO_INCREMENT PRIMARY KEY, skill_code VARCHAR(64), scope VARCHAR(16))");
        jdbc.execute("CREATE TABLE pm_skill_ref (id BIGINT AUTO_INCREMENT PRIMARY KEY, skill_id BIGINT, ref_type VARCHAR(32),"
                + " ref_key VARCHAR(128), created_by VARCHAR(64), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                + " UNIQUE (skill_id, ref_type, ref_key))");
        jdbc.execute("CREATE TABLE pm_test_case (id BIGINT AUTO_INCREMENT PRIMARY KEY, origin VARCHAR(128))");
        jdbc.update("INSERT INTO pm_skill (skill_code, scope) VALUES ('requirement-analysis-and-test-points', 'COMPANY')");
        jdbc.update("INSERT INTO pm_skill (skill_code, scope) VALUES ('test-case-writing', 'COMPANY')");
        jdbc.update("INSERT INTO pm_skill (skill_code, scope) VALUES ('testing-expert', 'COMPANY')");
        jdbc.update("INSERT INTO ai_provider_config (enabled) VALUES (0)");
        jdbc.update("INSERT INTO ai_provider_config (enabled) VALUES (1)");
        // MySQL 的 SHA2 在 H2 里没有：登记一个等价的，按 UTF-8 算 SHA-256、输出小写十六进制
        jdbc.execute("CREATE ALIAS SHA2 FOR \"" + TestGenerationMigrationTest.class.getName() + ".sha2\"");

        // H2 不认 MySQL 的用户变量写法（SET @tpl := '…'）：把模板直接写成字面量再执行
        String executable = inlineTemplates(sql);
        TestMigrationTestSupport.applySql(jdbc, executable);

        jdbc.update("INSERT INTO pm_test_generation_task (intake_id, task_type, status, created_by) VALUES (303, 'TEST_CASE', 'PENDING', 'tester')");
        var task = jdbc.queryForMap("SELECT status, confirmed_count, skill_ids_json, version FROM pm_test_generation_task WHERE intake_id = 303");
        assertEquals("PENDING", task.get("STATUS"));
        assertNull(task.get("CONFIRMED_COUNT"), "没确认过时是空，不是 0");
        assertNull(task.get("SKILL_IDS_JSON"));
        assertEquals(0L, ((Number) task.get("VERSION")).longValue());

        List<String> scenes = jdbc.queryForList("SELECT use_case_code FROM ai_use_case_config ORDER BY use_case_code", String.class);
        assertEquals(List.of("intake.test-case.generate", "intake.test-point.generate"), scenes);
        for (String code : scenes) {
            String template = jdbc.queryForObject("SELECT prompt_template FROM ai_use_case_config WHERE use_case_code = ?", String.class, code);
            assertTrue(template.contains("${skills}"), "提示词要留出技能的位置：" + code);
            assertTrue(template.contains("${requirementTitle}") && template.contains("${clarification}") && template.contains("${workItems}"));
            assertEquals(sha256(template),
                    jdbc.queryForObject("SELECT prompt_checksum FROM ai_use_case_config WHERE use_case_code = ?", String.class, code),
                    "校验和与模板一致：" + code);
            assertEquals(1, jdbc.queryForObject("SELECT prompt_version FROM ai_use_case_config WHERE use_case_code = ?", Integer.class, code));
            assertEquals(1, jdbc.queryForObject("SELECT json_schema_enabled FROM ai_use_case_config WHERE use_case_code = ?", Integer.class, code),
                    "结构化输出要开，否则网关不传输出格式");
            assertEquals(2, jdbc.queryForObject("SELECT provider_config_id FROM ai_use_case_config WHERE use_case_code = ?", Integer.class, code),
                    "绑第一个启用的接入，不是第一行");
            assertEquals(1, jdbc.queryForObject("SELECT enabled FROM ai_use_case_config WHERE use_case_code = ?", Integer.class, code));
            assertTrue(jdbc.queryForObject("SELECT timeout_seconds FROM ai_use_case_config WHERE use_case_code = ?", Integer.class, code) >= 60,
                    "生成要读长文本，超时不能按默认的几十秒");
            // 只有输入说明和输出格式，不写具体怎么测；专业经验在技能里
            assertFalse(template.contains("等价类") || template.contains("边界值分析"), "提示词不该夹带测试经验");
        }
        String caseTemplate = jdbc.queryForObject("SELECT prompt_template FROM ai_use_case_config WHERE use_case_code = 'intake.test-case.generate'", String.class);
        assertTrue(caseTemplate.contains("${testPoints}"), "出用例要拿到已确认的测试点");
        String pointTemplate = jdbc.queryForObject("SELECT prompt_template FROM ai_use_case_config WHERE use_case_code = 'intake.test-point.generate'", String.class);
        assertFalse(pointTemplate.contains("${testPoints}"));

        List<String> refs = jdbc.queryForList("SELECT s.skill_code || '->' || r.ref_key FROM pm_skill_ref r JOIN pm_skill s ON s.id = r.skill_id"
                + " ORDER BY r.ref_key", String.class);
        assertEquals(List.of("test-case-writing->intake.test-case.generate",
                "requirement-analysis-and-test-points->intake.test-point.generate"), refs, "两个场景各默认绑定一个公司技能");

        // 重跑场景和引用部分：不重复插、版本不变
        TestMigrationTestSupport.applySql(jdbc, executable.substring(executable.indexOf(FIRST_SCENE)));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM ai_use_case_config", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_skill_ref", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT MAX(prompt_version) FROM ai_use_case_config", Integer.class));
    }

    /**
     * H2 不认 MySQL 的用户变量写法（{@code SET @tpl := '…'}）：把每个模板直接写成字面量，替换掉随后语句里的 {@code @tpl}。
     * 校验和仍由同一段文字算出来，所以「校验和与模板一致」的断言照常有效。
     */
    static String inlineTemplates(String sql) {
        StringBuilder out = new StringBuilder();
        Matcher matcher = SESSION_TEMPLATE.matcher(sql);
        int cursor = 0;
        String literal = null;
        while (matcher.find(cursor)) {
            out.append(replaceTemplate(sql.substring(cursor, matcher.start()), literal));
            literal = "'" + matcher.group(1).replace("\\", "\\\\").replace("'", "''") + "'";
            cursor = matcher.end();
        }
        out.append(replaceTemplate(sql.substring(cursor), literal));
        return out.toString();
    }

    private static String replaceTemplate(String text, String literal) {
        return literal == null ? text : text.replace("@tpl", literal);
    }

    /** 给 H2 用的 SHA2：和 MySQL 一样按 UTF-8 字节算，返回小写十六进制。 */
    public static String sha2(String value, int bits) {
        if (value == null || bits != 256) return null;
        try {
            return sha256(value);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("运行环境没有 SHA-256", ex);
        }
    }

    private static String sha256(String value) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    private static JdbcTemplate freshDatabase() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return new JdbcTemplate(ds);
    }
}
