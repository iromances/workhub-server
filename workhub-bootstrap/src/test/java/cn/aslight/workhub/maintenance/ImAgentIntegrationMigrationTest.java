package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-f28567e3 T-01：一期迁移——四张新表、pm_agent_definition 加 im_shared、组 agent.im 的 8 个配置项、
 * 权限码 agent:im:manage（菜单，路由 /agents/im-admin）及只给 SUPER_ADMIN 的授权。
 * 在 H2（MODE=MySQL）上的实际执行、重复执行和唯一索引边界由服务层的 ImAgentIntegrationMigrationH2Test 覆盖，
 * 这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class ImAgentIntegrationMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261224_093500__im_agent_integration.sql";
    private static final List<String> NEW_TABLES = List.of(
            "pm_agent_im_binding", "pm_agent_im_task", "pm_agent_im_group_setting", "pm_im_identity");
    private static final int ALTER = 0;
    private static final int FIRST_CREATE = 1;
    private static final int FIRST_CONFIG = 5;
    private static final int LAST_CONFIG = 12;
    private static final int MENU = 13;
    private static final int GRANT = 14;
    /** 配置键 → 值类型、默认值（Design 3.5；值类型只有 TEXT 和 SECRET 两种，数字类也按 TEXT 存）。 */
    private static final Map<String, List<String>> CONFIG_DEFAULTS = Map.of(
            "enabled", List.of("TEXT", "false"),
            "defaultRunMode", List.of("TEXT", "SERVER"),
            "defaultModel", List.of("TEXT", "new-provider/glm-5.3-flash"),
            "defaultReasoningLevel", List.of("TEXT", "high"),
            "pollIntervalMs", List.of("TEXT", "2000"),
            "maxConcurrentTasks", List.of("TEXT", "4"),
            "resultMaxLength", List.of("TEXT", "9000"),
            "writeEnabled", List.of("TEXT", "false"));
    private static final Pattern CONFIG_ROW = Pattern.compile(
            "SELECT 'agent\\.im', '(\\w+)', '[^']*', '(\\w+)', '([^']*)', 1,");

    @Test
    void flywayMySqlParserAcceptsOneColumnFourTablesAndTenConditionalInserts() throws Exception {
        List<String> statements = statements();
        assertEquals(15, statements.size(), "一条加列、四条建表、八条配置项、一条权限码、一条授权：" + statements);

        String column = tight(statements.get(ALTER));
        assertTrue(column.startsWith("ALTERTABLEpm_agent_definitionADDCOLUMNim_sharedTINYINT(1)NOTNULLDEFAULT0"), column);
        for (int index = 0; index < NEW_TABLES.size(); index++) {
            String create = tight(statements.get(FIRST_CREATE + index));
            assertTrue(create.startsWith("CREATETABLEIFNOTEXISTS" + NEW_TABLES.get(index) + "("), create);
        }
        for (int index = FIRST_CONFIG; index <= LAST_CONFIG; index++) {
            String insert = tight(statements.get(index));
            assertTrue(insert.startsWith("INSERTINTOsys_config_item("), insert);
            assertTrue(insert.contains("WHERENOTEXISTS"), "插入必须带条件：" + insert);
        }
        assertTrue(tight(statements.get(MENU)).startsWith("INSERTINTO`sys_permission`("), statements.get(MENU));
        assertTrue(tight(statements.get(GRANT)).startsWith("INSERTINTO`sys_role_permission`("), statements.get(GRANT));
    }

    @Test
    void everyNewTableDeclaresTheProjectCollationAndTheDesignKeys() throws Exception {
        List<String> statements = statements();
        for (int index = 0; index < NEW_TABLES.size(); index++) {
            String create = tight(statements.get(FIRST_CREATE + index));
            assertTrue(create.contains("ENGINE=InnoDBDEFAULTCHARSET=utf8mb4COLLATE=utf8mb4_0900_ai_ci"),
                    NEW_TABLES.get(index) + " 要显式声明排序规则：" + create);
        }
        String creates = statements.subList(FIRST_CREATE, FIRST_CREATE + NEW_TABLES.size()).stream()
                .map(ImAgentIntegrationMigrationTest::tight).collect(Collectors.joining(" ; "));
        assertEquals(4, creates.split("COLLATE=utf8mb4_0900_ai_ci", -1).length - 1, "只有四张新表");

        // 一个任务只处理一次；绑定的两边各自唯一；账号对应两边各自唯一
        for (String key : List.of(
                "UNIQUEKEYuk_agent_im_binding_agent(agent_id)",
                "UNIQUEKEYuk_agent_im_binding_im_agent(im_agent_id)",
                "UNIQUEKEYuk_agent_im_task_im_task(im_task_id)",
                "UNIQUEKEYuk_agent_im_group_setting(binding_id,im_group_id)",
                "UNIQUEKEYuk_im_identity_user(im_user_id)",
                "UNIQUEKEYuk_im_identity_username(username)",
                "KEYidx_agent_im_task_binding(binding_id,status)",
                "KEYidx_agent_im_task_requester(requester_username,created_at)")) {
            assertTrue(creates.contains(key), key);
        }
        assertTrue(creates.contains("im_token_encryptedTEXTNOTNULL"), "密钥列只存密文");
        assertFalse(creates.contains("im_shared"), "im_shared 加在员工表上，不在新表里");
    }

    @Test
    void configItemsCoverPhaseOneOnlyWithTheSwitchOffByDefault() throws Exception {
        Map<String, List<String>> rows = new LinkedHashMap<>();
        for (String statement : statements().subList(FIRST_CONFIG, LAST_CONFIG + 1)) {
            String insert = squash(statement);
            Matcher matcher = CONFIG_ROW.matcher(insert);
            assertTrue(matcher.find(), "配置项的写法要能按 组、键、类型、默认值 读出来：" + insert);
            rows.put(matcher.group(1), List.of(matcher.group(2), matcher.group(3)));
            assertTrue(tight(insert).endsWith("WHERENOTEXISTS(SELECT1FROMsys_config_itemxWHEREx.config_group='agent.im'ANDx.config_key='"
                    + matcher.group(1) + "')"), "不覆盖已有的键：" + insert);
        }
        assertEquals(CONFIG_DEFAULTS, rows, "8 个一期配置项，类型和默认值按 Design 3.5");
    }

    @Test
    void permissionIsAMenuUnderAgentTeamAndOnlyTheSuperAdminGetsIt() throws Exception {
        List<String> statements = statements();
        String menu = tight(statements.get(MENU));
        assertTrue(menu.contains("SELECT'agent:im:manage'AS`permission_code`,'IM接入管理'AS`permission_name`,"
                + "'MENU'AS`permission_type`,'agent-team:view'AS`parent_code`,'/agents/im-admin'AS`route_path`"), menu);
        assertTrue(menu.contains("WHERENOTEXISTS(SELECT1FROM`sys_permission`existingWHEREexisting.`permission_code`=p.`permission_code`)"), menu);

        String grant = tight(statements.get(GRANT));
        assertTrue(grant.contains("ONp.`permission_code`='agent:im:manage'"), grant);
        assertTrue(grant.contains("WHEREr.`role_code`='SUPER_ADMIN'"), grant);
        assertTrue(grant.contains("NOTEXISTS"), "授权必须带条件：" + grant);

        // 只授给超管：没有按别的权限给其他角色补齐授权的语句，也没有在 IM 里 @ 数字员工的权限码
        assertEquals(1, statements.stream().filter(statement -> statement.contains("`sys_role_permission`")).count());
        assertFalse(String.join(" ", statements).contains("source_permission_code"));
        String body = body();
        assertFalse(body.contains("agent:im:invoke"), "在 IM 里 @ 数字员工不设权限码");
    }

    @Test
    void onlyAddsStructureAndGuardedRowsAndLeavesPhaseTwoAndSecretsOut() throws Exception {
        String raw = resource();
        assertTrue(raw.startsWith("-- REQ-f28567e3"), "文件头写需求编码");
        assertTrue(raw.contains("-- 回滚"), "回滚步骤写成注释");

        String body = body();
        for (String forbidden : List.of("DROP ", "DELETE ", "UPDATE ", "TRUNCATE", "MODIFY ", "CHANGE ", "RENAME ")) {
            assertFalse(body.contains(forbidden), forbidden);
        }
        // 二期的表、群聊配置项留给第二个迁移；服务密钥由管理员在页面上录入
        for (String phaseTwo : List.of("chatIngestEnabled", "chatIngestIntervalMs", "askBackEnabled",
                "PM_IM_GROUP_CURSOR", "PM_IM_DISCUSSION", "PM_INTAKE_IM_LINK", "INBOUNDTOKEN", "OUTBOUNDTOKEN", "IM.INTEGRATION")) {
            assertFalse(body.contains(phaseTwo), phaseTwo);
        }
        for (String untouched : List.of("PM_AGENT_RUN", "PM_AGENT_CONVERSATION", "SYS_USER", "SYS_JOB_CONFIG", "PM_INTAKE_RECORD")) {
            assertFalse(body.contains(untouched), "不动无关的表：" + untouched);
        }
    }

    private static List<String> statements() throws Exception {
        return MigrationScripts.statements(MIGRATION);
    }

    /** 全部语句正文（去掉注释、压成单空格、大写），用来查不该出现的内容。 */
    private static String body() throws Exception {
        return statements().stream().map(MigrationScripts::normalized).collect(Collectors.joining(" ; "));
    }

    /** 去掉注释，把换行与缩进压成单个空格：解析器会把前置行注释并入语句。 */
    private static String squash(String statement) {
        return MigrationScripts.withoutComments(statement).replaceAll("\\s+", " ").strip();
    }

    private static String tight(String statement) {
        return squash(statement).replace(" ", "");
    }

    private static String resource() throws Exception {
        try (var input = ImAgentIntegrationMigrationTest.class.getResourceAsStream(MIGRATION)) {
            assertNotNull(input, "迁移脚本要在 classpath 上：" + MIGRATION);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
