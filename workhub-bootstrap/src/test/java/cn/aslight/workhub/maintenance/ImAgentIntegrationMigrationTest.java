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
 *
 * <p>T-20 的改名迁移 V20261224_235900 也在这里校验：一期迁移已执行过、文件不改，上面五个用例仍按它写入时的旧名字断言；
 * 后三个用例核对改名迁移把表、列、索引、配置、权限码、会话来源、任务码改成中性的名字，类型和约束不变，历史不回填。
 *
 * <p>T-23a 的关联迁移 V20261225_030000 同理：最后两个用例核对两张建表（列、唯一键、排序规则）、平台任务表加列、
 * run_mode 只改注释、三条数据语句的防重复和只引用改名之后的名字，以及回滚步骤。
 */
class ImAgentIntegrationMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261224_093500__im_agent_integration.sql";
    private static final String NAMING_MIGRATION = "/db/schema/mysql/V20261224_235900__agent_integration_naming.sql";
    private static final String LINK_MIGRATION = "/db/schema/mysql/V20261225_030000__agent_integration_link.sql";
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
    /** 关联迁移里的配置项写法（组、键、名称、类型、默认值、备注）。 */
    private static final Pattern INTEGRATION_CONFIG_ROW = Pattern.compile(
            "SELECT 'agent\\.integration', '(\\w+)', '([^']*)', '(\\w+)', '([^']*)', 1, '([^']*)',");
    /** 关联迁移七条语句的位置：两张建表、任务表加列、LOCAL 绑定改成 SERVER、run_mode 改注释、两条配置数据。 */
    private static final int LINK_CREATE = 0;
    private static final int OUTBOX_CREATE = 1;
    private static final int TASK_ALTER = 2;
    private static final int RUN_MODE_UPDATE = 3;
    private static final int RUN_MODE_ALTER = 4;
    private static final int DEFAULTS_UPDATE = 5;
    private static final int RETENTION_INSERT = 6;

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

        // 只授给超管：没有按别的权限给其他角色补齐授权的语句，也没有在接入平台里 @ 数字员工的权限码
        assertEquals(1, statements.stream().filter(statement -> statement.contains("`sys_role_permission`")).count());
        assertFalse(String.join(" ", statements).contains("source_permission_code"));
        String body = body();
        assertFalse(body.contains("agent:im:invoke"), "在接入平台里 @ 数字员工不设权限码");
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

    // ================= T-20：改名迁移 V20261224_235900（一期迁移里带 im 的名字改成中性的）=================

    @Test
    void namingMigrationRenamesTheFourTablesEveryColumnAndIndexKeepingTypesAndConstraints() throws Exception {
        List<String> statements = namingStatements();
        assertEquals(23, statements.size(), "一条改表名、十条改列和索引、十三条数据：" + statements);
        List<String> tight = statements.stream().map(ImAgentIntegrationMigrationTest::tight).toList();
        assertEquals("RENAMETABLEpm_agent_im_bindingTOpm_agent_integration_binding,pm_agent_im_taskTOpm_agent_integration_task,"
                + "pm_agent_im_group_settingTOpm_agent_integration_group_setting,pm_im_identityTOpm_agent_integration_identity", tight.get(0));
        // 后面的语句都按新表名写（第 2 到第 10 条是改列和索引）
        for (int index = 1; index <= 9; index++) {
            assertTrue(tight.get(index).startsWith("ALTERTABLEpm_agent_"), tight.get(index));
            assertFalse(tight.get(index).contains("pm_agent_im_") || tight.get(index).contains("pm_im_identity"), tight.get(index));
        }

        // 每一列都原样重述类型、是否可空、默认值（与一期迁移和开发库一致），只换名字和注释
        String body = String.join(" ; ", tight);
        for (String column : List.of(
                "CHANGECOLUMNim_sharedintegration_sharedTINYINT(1)NOTNULLDEFAULT0",
                "CHANGECOLUMNim_agent_idplatform_agent_idVARCHAR(64)NOTNULL",
                "CHANGECOLUMNim_agent_nameplatform_agent_nameVARCHAR(128)NULL",
                "CHANGECOLUMNim_gatewayplatform_gatewayVARCHAR(255)NOTNULL",
                "CHANGECOLUMNim_token_encryptedplatform_token_encryptedTEXTNOTNULL",
                "CHANGECOLUMNim_onlineplatform_onlineTINYINT(1)NOTNULLDEFAULT0",
                "CHANGECOLUMNim_task_idplatform_task_idVARCHAR(64)NOTNULL",
                "CHANGECOLUMNim_group_idplatform_group_idVARCHAR(64)NULL",
                "CHANGECOLUMNim_group_nameplatform_group_nameVARCHAR(128)NULL",
                "CHANGECOLUMNim_accept_beforeplatform_accept_beforeDATETIME(6)NULL",
                "CHANGECOLUMNim_deadline_atplatform_deadline_atDATETIME(6)NULL",
                "CHANGECOLUMNim_user_idplatform_user_idVARCHAR(128)NOTNULL",
                "CHANGECOLUMNim_display_nameplatform_display_nameVARCHAR(128)NULL",
                "CHANGECOLUMNim_emailplatform_emailVARCHAR(128)NULL")) {
            assertTrue(body.contains(column), column);
        }
        // 群内模型设置的会话编号是 NOT NULL，不能被任务表上同名的可空列带偏
        assertTrue(tight.get(6).contains("CHANGECOLUMNim_group_idplatform_group_idVARCHAR(64)NOTNULL"), tight.get(6));
        assertEquals(18, body.split("CHANGECOLUMN").length - 1, "15 列改名，另有 3 处只为改注释（binding_id ×2、sender_id）");
        for (String index : List.of(
                "RENAMEINDEXuk_agent_im_binding_agentTOuk_agent_integration_binding_agent",
                "RENAMEINDEXuk_agent_im_binding_im_agentTOuk_agent_integration_binding_platform_agent",
                "RENAMEINDEXuk_agent_im_task_im_taskTOuk_agent_integration_task_platform_task",
                "RENAMEINDEXidx_agent_im_task_bindingTOidx_agent_integration_task_binding",
                "RENAMEINDEXidx_agent_im_task_requesterTOidx_agent_integration_task_requester",
                "RENAMEINDEXuk_agent_im_group_settingTOuk_agent_integration_group_setting",
                "RENAMEINDEXuk_im_identity_userTOuk_agent_integration_identity_user",
                "RENAMEINDEXuk_im_identity_usernameTOuk_agent_integration_identity_username")) {
            assertTrue(body.contains(index), index);
        }
        assertEquals(8, body.split("RENAMEINDEX").length - 1, "一期迁移建的 8 个索引全部改名");
        // 只改名：不删列、不删索引、不改类型
        for (String forbidden : List.of("DROPCOLUMN", "DROPINDEX", "DROPKEY", "MODIFY", "DELETE ", "TRUNCATE", "INSERT ")) {
            assertFalse(body.contains(forbidden), forbidden);
        }
        assertTrue(body.contains("ALTERTABLEpm_agent_definitionCHANGECOLUMNim_sharedintegration_shared"), "员工表只动这一列");
        assertEquals(1, body.split("pm_agent_definition").length - 1, "员工表只被一条语句引用");
    }

    @Test
    void namingMigrationMovesConfigPermissionConversationSourceAndJobCodeWithGuards() throws Exception {
        List<String> updates = namingStatements().stream()
                .map(ImAgentIntegrationMigrationTest::squash)
                .filter(statement -> statement.startsWith("UPDATE "))
                .toList();
        assertEquals(13, updates.size(), "8 个配置项、服务密钥、权限码、授权、会话来源、任务配置：" + updates);

        // 配置项：8 行逐个写，组改成 agent.integration，键不变；名称和备注里仍是旧说法时才换，库里已有同组同键的一行时不动
        Map<String, String> names = Map.of(
                "enabled", "Agent 接入开关",
                "defaultRunMode", "经接入平台新建分身的默认运行方式",
                "defaultModel", "接入平台数字员工默认模型",
                "defaultReasoningLevel", "接入平台数字员工默认推理强度",
                "pollIntervalMs", "Agent 接入拉任务间隔（毫秒）",
                "maxConcurrentTasks", "Agent 接入同时运行任务上限",
                "resultMaxLength", "Agent 接入交回结果字符上限",
                "writeEnabled", "平台任务允许写工具");
        for (Map.Entry<String, String> entry : names.entrySet()) {
            String update = updates.stream().filter(statement -> statement.contains("config_key = '" + entry.getKey() + "'")).findFirst()
                    .orElseThrow(() -> new AssertionError("缺配置项 " + entry.getKey()));
            assertTrue(update.startsWith("UPDATE sys_config_item SET config_group = 'agent.integration'"), update);
            assertTrue(update.contains("THEN '" + entry.getValue() + "' ELSE config_name END"), update);
            assertTrue(update.contains("WHERE config_group = 'agent.im' AND config_key = '" + entry.getKey() + "' AND NOT EXISTS"), update);
            assertTrue(update.contains("(SELECT DISTINCT config_group, config_key FROM sys_config_item) existing"), update);
        }
        assertTrue(updates.stream().anyMatch(statement -> statement.contains(
                "THEN '全局同时运行的平台任务数，超出的停在已接单状态等有空位再发起，填整数' ELSE remark END")), "备注里的 IM 说法也改");
        assertTrue(updates.stream().anyMatch(statement -> statement.contains("THEN '交回接入平台的结果超过这个字符数时截断并在末尾加提示，填整数' ELSE remark END")));

        // 服务密钥：im.integration.inboundToken -> agent.integration.serviceToken
        assertTrue(updates.stream().anyMatch(statement -> statement.contains(
                "config_group = 'im.integration' AND config_key = 'inboundToken'") && statement.contains("config_key = 'serviceToken'")));

        // 权限码与授权：新码已存在时不动，不撞唯一键
        assertTrue(updates.stream().anyMatch(statement -> statement.contains(
                "permission_code = 'agent:integration:manage', permission_name = 'Agent 接入管理', route_path = '/agents/integration'")
                && statement.contains("WHERE permission_code = 'agent:im:manage' AND NOT EXISTS")));
        assertTrue(updates.stream().anyMatch(statement -> statement.startsWith("UPDATE sys_role_permission")
                && statement.contains("existing.role_id = sys_role_permission.role_id")));

        // 会话来源、任务码
        assertEquals("UPDATE pm_agent_conversation SET source = 'AGENT_TASK' WHERE source = 'IM_TASK'",
                updates.stream().filter(statement -> statement.contains("pm_agent_conversation")).findFirst().orElseThrow());
        assertTrue(updates.stream().anyMatch(statement -> statement.contains("job_code = 'AGENT_CONNECTOR', job_name = '平台 Agent 连接器'")
                && statement.contains("WHERE job_code = 'IM_AGENT_CONNECTOR' AND NOT EXISTS")));
    }

    @Test
    void namingMigrationDocumentsRollbackAndLeavesHistoryAlone() throws Exception {
        String raw = namingResource();
        assertTrue(raw.startsWith("-- REQ-f28567e3"), "文件头写需求编码");
        assertTrue(raw.contains("-- 回滚"), "回滚步骤写成注释");
        // 回滚步骤覆盖全部改名对象
        for (String step : List.of("RENAME TABLE pm_agent_integration_identity TO pm_im_identity",
                "CHANGE COLUMN integration_shared im_shared", "RENAME INDEX uk_agent_integration_identity_username TO uk_im_identity_username",
                "WHERE job_code = 'AGENT_CONNECTOR'", "SET source = 'IM_TASK' WHERE source = 'AGENT_TASK'")) {
            assertTrue(raw.contains(step), "回滚缺少：" + step);
        }

        String body = namingBody();
        for (String forbidden : List.of("DROP ", "DELETE ", "TRUNCATE", "INSERT ", "MODIFY ")) {
            assertFalse(body.contains(forbidden), forbidden);
        }
        // 已写入的历史不回填
        for (String history : List.of("PM_AGENT_AUDIT", "SYS_OPERATION_LOG", "SYS_NOTIFICATION", "SYS_JOB_EXECUTION_LOG")) {
            assertFalse(body.contains(history), "历史不回填：" + history);
        }
        for (String untouched : List.of("PM_AGENT_RUN", "SYS_USER ", "PM_INTAKE_RECORD", "SYS_ROLE ")) {
            assertFalse(body.contains(untouched), "不动无关的表：" + untouched);
        }
        // 二期的表仍留给第二个迁移
        assertFalse(body.contains("PM_IM_GROUP_CURSOR"));
    }

    // ================= T-23a：关联迁移 V20261225_030000（关联表、待送达表、任务表加列、去掉本地运行方式、新配置项）=================

    @Test
    void linkMigrationCreatesTwoTablesAddsTaskColumnsAndOnlyRestatesRunModeToChangeItsComment() throws Exception {
        List<String> statements = linkStatements();
        assertEquals(7, statements.size(), "两张建表、任务表加列、LOCAL 绑定改成 SERVER、run_mode 改注释、两条配置数据：" + statements);
        List<String> tight = statements.stream().map(ImAgentIntegrationMigrationTest::tight).toList();
        String body = String.join(" ; ", tight);

        // 两张新表，都显式声明排序规则；没有第三张
        assertTrue(tight.get(LINK_CREATE).startsWith("CREATETABLEIFNOTEXISTSpm_agent_integration_link("), tight.get(LINK_CREATE));
        assertTrue(tight.get(OUTBOX_CREATE).startsWith("CREATETABLEIFNOTEXISTSpm_agent_integration_peer_outbox("), tight.get(OUTBOX_CREATE));
        String creates = String.join(" ; ", tight.subList(LINK_CREATE, OUTBOX_CREATE + 1));
        assertEquals(2, creates.split("COLLATE=utf8mb4_0900_ai_ci", -1).length - 1, "两张新表都要显式声明排序规则");
        assertEquals(2, body.split("CREATETABLE").length - 1, "只建这两张表");

        // 关联表：一个对方 Agent 对一个云端分身只有一条，凭据的摘要唯一；两把凭据都不存明文
        String link = tight.get(LINK_CREATE);
        for (String column : List.of(
                "agent_idVARCHAR(64)NOTNULL", "peer_typeVARCHAR(16)NOTNULL", "peer_agent_idVARCHAR(64)NOTNULL",
                "peer_agent_nameVARCHAR(128)NOTNULL", "peer_endpointVARCHAR(255)NOTNULL", "peer_token_encryptedTEXTNOTNULL",
                "credential_hashVARCHAR(128)NOTNULL", "peer_usernameVARCHAR(64)NOTNULL", "statusVARCHAR(16)NOTNULL",
                "created_byVARCHAR(100)NOTNULL", "created_atDATETIME(6)NOTNULL", "updated_atDATETIME(6)NOTNULL",
                "versionBIGINTNOTNULLDEFAULT0", "PRIMARYKEY(id)")) {
            assertTrue(link.contains(column), column);
        }
        assertTrue(creates.contains("UNIQUEKEYuk_agent_integration_link_peer(agent_id,peer_type,peer_agent_id)"), "同一个对方 Agent 只有一条");
        assertTrue(creates.contains("UNIQUEKEYuk_agent_integration_link_credential(credential_hash)"), "凭据的摘要唯一");
        assertTrue(creates.contains("KEYidx_agent_integration_link_peer_username(peer_username)"));
        assertFalse(link.contains("credentialVARCHAR") || link.contains("peer_tokenVARCHAR"), "关联凭据和对方给的凭据都不存明文列");

        // 待送达表：送达或被取走后清空的正文可空；同一条消息只入队一次
        String outbox = tight.get(OUTBOX_CREATE);
        for (String column : List.of(
                "link_idBIGINTNOTNULL", "typeVARCHAR(16)NOTNULL", "message_idVARCHAR(64)NOTNULL", "quote_message_idVARCHAR(64)NULL",
                "task_idVARCHAR(64)NULL", "payloadMEDIUMTEXTNULL", "attemptsINTNOTNULLDEFAULT0", "next_retry_atDATETIME(6)NULL",
                "statusVARCHAR(16)NOTNULL", "created_atDATETIME(6)NOTNULL", "delivered_atDATETIME(6)NULL")) {
            assertTrue(outbox.contains(column), column);
        }
        assertTrue(creates.contains("UNIQUEKEYuk_agent_integration_peer_outbox_message(link_id,message_id)"), "同一条消息只入队一次");
        assertTrue(creates.contains("KEYidx_agent_integration_peer_outbox_link(link_id,status,next_retry_at)"), "找待重推的 messages");

        // 平台任务表加两列和一个索引，写在一条 ALTER TABLE 里（MySQL 上一条原子 DDL）
        assertEquals("ALTERTABLEpm_agent_integration_taskADDCOLUMNsourceVARCHAR(16)NOTNULLDEFAULT'PLATFORM'"
                + "COMMENT'PLATFORM平台任务、PEER其他Agent转派的任务',"
                + "ADDCOLUMNlink_idBIGINTNULLCOMMENT'转派任务来自的关联pm_agent_integration_link.id，平台任务为空',"
                + "ADDKEYidx_agent_integration_task_link(link_id)", tight.get(TASK_ALTER));

        // run_mode：类型和约束照一期迁移（VARCHAR(16) NOT NULL）原样重述，只把注释里的 LOCAL 换掉；别的列不碰
        assertEquals("ALTERTABLEpm_agent_integration_bindingMODIFYCOLUMNrun_modeVARCHAR(16)NOTNULLCOMMENT'"
                + "SERVER由WorkHub服务器运行分身，已不再提供LOCAL，本地Agent通过关联与云端分身直连'", tight.get(RUN_MODE_ALTER));
        assertEquals(2, body.split("pm_agent_integration_binding").length - 1, "绑定表只被改数据和改注释这两条语句引用，都是 run_mode");
        assertFalse(body.contains("modifycolumnplatform") || body.contains("changecolumn"), "别的列不碰");
        assertFalse(tight.get(RUN_MODE_ALTER).contains("LOCAL只建员工和绑定"), "注释里不再把 LOCAL 当成一种运行方式");
    }

    @Test
    void linkMigrationGuardsEveryDataRowAndDocumentsRollback() throws Exception {
        List<String> statements = linkStatements();
        List<String> squashed = statements.stream().map(ImAgentIntegrationMigrationTest::squash).toList();

        // 存量的 LOCAL 绑定改成 SERVER
        assertEquals("UPDATE pm_agent_integration_binding SET run_mode='SERVER' WHERE run_mode='LOCAL'", squashed.get(RUN_MODE_UPDATE));

        // 默认运行方式：值是 LOCAL 才改成 SERVER；备注里还是旧说法时才换；只动改名之后那一组里的那一行。
        // 名称「经接入平台新建分身的默认运行方式」没提 LOCAL，不改
        String defaults = squashed.get(DEFAULTS_UPDATE);
        assertTrue(defaults.startsWith("UPDATE sys_config_item SET plain_value = CASE WHEN plain_value = 'LOCAL' THEN 'SERVER' ELSE plain_value END,"),
                defaults);
        assertTrue(defaults.contains("remark = CASE WHEN remark = 'SERVER 由 WorkHub 服务器运行分身，LOCAL 只建员工和绑定、不发心跳'"),
                defaults);
        assertTrue(defaults.contains("THEN 'SERVER 由 WorkHub 服务器运行分身，已不再提供 LOCAL，本地 Agent 通过关联与云端分身直连' ELSE remark END"),
                defaults);
        assertTrue(defaults.endsWith("WHERE config_group = 'agent.integration' AND config_key = 'defaultRunMode'"), defaults);
        assertFalse(defaults.contains("config_name"), "名称没提 LOCAL，不改");

        // 新配置项：写法同一期迁移，带防重复，默认 7 天
        String retention = squashed.get(RETENTION_INSERT);
        Matcher row = INTEGRATION_CONFIG_ROW.matcher(retention);
        assertTrue(row.find(), "配置项的写法要能按 键、名称、类型、默认值、备注 读出来：" + retention);
        assertEquals(List.of("peerOutboxRetentionDays", "待送达消息保留天数", "TEXT", "7",
                "推给对方 Agent 但没送到的消息最多保留多少天，到期丢弃并记告警，填 1 到 365 的整数"),
                List.of(row.group(1), row.group(2), row.group(3), row.group(4), row.group(5)));
        assertTrue(tight(retention).endsWith("WHERENOTEXISTS(SELECT1FROMsys_config_itemxWHEREx.config_group='agent.integration'"
                + "ANDx.config_key='peerOutboxRetentionDays')"), "不覆盖已有的键：" + retention);
        List<String> data = statements.stream().filter(statement -> {
            String head = tight(statement);
            return head.startsWith("UPDATE") || head.startsWith("INSERT");
        }).toList();
        assertEquals(3, data.size(), "三条数据语句：" + data);
        for (String statement : data) {
            assertTrue(MigrationScripts.normalized(statement).contains("WHERE "), "数据语句必须带条件：" + statement);
        }

        String raw = linkResource();
        assertTrue(raw.startsWith("-- REQ-f28567e3"), "文件头写需求编码");
        assertTrue(raw.contains("-- 回滚"), "回滚步骤写成注释");
        for (String step : List.of("DROP TABLE pm_agent_integration_link", "DROP TABLE pm_agent_integration_peer_outbox",
                "DROP INDEX idx_agent_integration_task_link", "DROP COLUMN link_id", "DROP COLUMN source",
                "MODIFY COLUMN run_mode VARCHAR(16) NOT NULL COMMENT 'SERVER 由 WorkHub 服务器运行，LOCAL 只建员工和绑定'",
                "config_key = 'peerOutboxRetentionDays'", "config_key = 'defaultRunMode'")) {
            assertTrue(raw.contains(step), "回滚缺少：" + step);
        }

        // 只引用改名之后的名字（在 093500、235900 之后的库和全新库上结果一致）；结构只增不删，不动历史和无关的表。
        // body 是大写的，这里都按大写写
        String body = linkBody();
        assertTrue(body.contains("PM_AGENT_INTEGRATION_BINDING") && body.contains("PM_AGENT_INTEGRATION_TASK")
                && body.contains("'AGENT.INTEGRATION'"), "引用的是改名之后的表和配置组");
        for (String oldName : List.of("PM_AGENT_IM_", "PM_IM_IDENTITY", "AGENT.IM", "IM_AGENT", "INTEGRATION_SHARED")) {
            assertFalse(body.contains(oldName), "只引用改名之后的名字：" + oldName);
        }
        for (String forbidden : List.of("DROP ", "DELETE ", "TRUNCATE", "CHANGE ", "RENAME ", "ALTER TABLE PM_AGENT_DEFINITION",
                "PM_AGENT_AUDIT", "SYS_OPERATION_LOG", "SYS_PERMISSION", "SYS_ROLE_PERMISSION", "PM_AGENT_CONVERSATION",
                "PM_AGENT_RUN", "SYS_USER ")) {
            assertFalse(body.contains(forbidden), forbidden);
        }
    }

    private static List<String> linkStatements() throws Exception {
        return MigrationScripts.statements(LINK_MIGRATION);
    }

    private static String linkBody() throws Exception {
        return linkStatements().stream().map(MigrationScripts::normalized).collect(Collectors.joining(" ; "));
    }

    private static String linkResource() throws Exception {
        try (var input = ImAgentIntegrationMigrationTest.class.getResourceAsStream(LINK_MIGRATION)) {
            assertNotNull(input, "迁移脚本要在 classpath 上：" + LINK_MIGRATION);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> namingStatements() throws Exception {
        return MigrationScripts.statements(NAMING_MIGRATION);
    }

    private static String namingBody() throws Exception {
        return namingStatements().stream().map(MigrationScripts::normalized).collect(Collectors.joining(" ; "));
    }

    private static String namingResource() throws Exception {
        try (var input = ImAgentIntegrationMigrationTest.class.getResourceAsStream(NAMING_MIGRATION)) {
            assertNotNull(input, "迁移脚本要在 classpath 上：" + NAMING_MIGRATION);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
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
