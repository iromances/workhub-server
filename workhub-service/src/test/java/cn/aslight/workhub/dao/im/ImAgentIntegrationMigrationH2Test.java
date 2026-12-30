package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static cn.aslight.workhub.dao.im.ImAgentIntegrationSchema.LINK_TABLES;
import static cn.aslight.workhub.dao.im.ImAgentIntegrationSchema.NEW_TABLES;
import static cn.aslight.workhub.dao.im.ImAgentIntegrationSchema.RENAMED_TABLES;
import static cn.aslight.workhub.service.system.PermissionTestSchema.column;
import static cn.aslight.workhub.service.system.PermissionTestSchema.grantsByRole;
import static cn.aslight.workhub.service.system.PermissionTestSchema.intColumn;
import static cn.aslight.workhub.service.system.PermissionTestSchema.permission;
import static cn.aslight.workhub.service.system.PermissionTestSchema.stringColumn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-f28567e3 T-01：一期迁移在 H2（MODE=MySQL）上的验收。输入是运行库快照加上权限矩阵迁移和「Agent团队」目录迁移之后的状态，
 * 核对加列、四张新表、配置项、菜单与授权，数据部分的可重复性，以及唯一索引的边界。
 * MySQL 8.4 上的执行由发布时的 Flyway 完成，本测试保证迁移文本被改动后数据逻辑不悄悄走样。
 *
 * <p>T-20 的改名迁移（V20261224_235900）也在这里验收：前三个用例核对一期迁移本身（旧名字），后三个在一期迁移之后执行改名迁移，
 * 核对表、列、索引的新名字、数据的搬迁、防重复与可重复性。改名迁移在 H2 上按 {@code ImAgentIntegrationSchema.namingStatements}
 * 的等价语句执行，MySQL 上的真实语法见 bootstrap 模块的 ImAgentIntegrationMigrationTest。
 *
 * <p>T-23a 的关联迁移（V20261225_030000）同理：最后两个用例在改名迁移之后执行它，核对两张新表和唯一键、平台任务表加列、
 * 本地运行方式的数据去掉、新配置项，以及数据语句的防重复与可重复性（{@code ImAgentIntegrationSchema.linkStatements}）。
 */
class ImAgentIntegrationMigrationH2Test {
    private static final String CODE = "agent:im:manage";
    /** 一期 8 个配置键与默认值（Design 3.5）。 */
    private static final Map<String, String> CONFIG_VALUES = Map.of(
            "enabled", "false", "defaultRunMode", "SERVER", "defaultModel", "new-provider/glm-5.3-flash",
            "defaultReasoningLevel", "high", "pollIntervalMs", "2000", "maxConcurrentTasks", "4",
            "resultMaxLength", "9000", "writeEnabled", "false");

    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        ImAgentIntegrationSchema.create(jdbc);
        // 迁移前已有员工：存量员工默认不开放给接入平台
        jdbc.update("INSERT INTO pm_agent_definition (id, name, configuration_json, enabled, owner_name, version, created_at, updated_at) "
                + "VALUES ('agent-1', '员工甲', '{}', 1, 'alice', 3, '2026-12-01 00:00:00', '2026-12-01 00:00:00')");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void migrationAddsTheColumnFourTablesConfigItemsAndTheMenuGrantedOnlyToTheSuperAdmin() {
        Map<Long, Set<String>> grantsBefore = grantsByRole(jdbc);
        long superAdmin = jdbc.queryForObject("SELECT id FROM sys_role WHERE role_code = 'SUPER_ADMIN'", Long.class);
        int permissionsBefore = count("sys_permission");
        int otherConfig = countOtherConfig();
        assertTrue(grantsBefore.get(superAdmin).contains("agent:view"), "超级管理员在快照里拥有数字员工菜单");

        List<String> statements = ImAgentIntegrationSchema.statements();
        assertEquals(15, statements.size(), statements.toString());
        statements.forEach(jdbc::execute);

        // 加列：存量员工默认不开放，既有数据不动
        assertEquals(0, jdbc.queryForObject("SELECT im_shared FROM pm_agent_definition WHERE id = 'agent-1'", Integer.class));
        assertEquals(1, count("pm_agent_definition"));

        // 四张新表都建出来了，且是空表
        for (String table : NEW_TABLES) {
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE UPPER(table_name) = ?",
                    Integer.class, table.toUpperCase(Locale.ROOT)), table);
            assertEquals(0, count(table), table);
        }

        // 配置项：恰好这 8 个键，开关默认关，全部是启用的 TEXT 行（系统配置只支持 TEXT 和 SECRET），不动别的组
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> shapes = new LinkedHashMap<>();
        jdbc.query("SELECT config_key, plain_value, value_type, enabled FROM sys_config_item WHERE config_group = 'agent.im'", row -> {
            values.put(row.getString("config_key"), row.getString("plain_value"));
            shapes.put(row.getString("config_key"), row.getString("value_type") + ":" + row.getInt("enabled"));
        });
        assertEquals(CONFIG_VALUES, values);
        values.keySet().forEach(key -> assertEquals("TEXT:1", shapes.get(key), key));
        assertEquals(8, count("sys_config_item") - otherConfig);

        // 权限码：一个菜单，挂在「Agent团队」下最后，带路由，进侧边栏且内置
        assertEquals(permissionsBefore + 1, count("sys_permission"));
        Map<String, Object> menu = permission(jdbc, CODE);
        assertEquals("MENU", stringColumn(menu, "permission_type"));
        assertEquals("IM 接入管理", stringColumn(menu, "permission_name"));
        assertEquals("agent-team:view", stringColumn(menu, "parent_code"), "挂在 Agent团队下");
        assertEquals("/agents/im-admin", stringColumn(menu, "route_path"));
        assertEquals(18, intColumn(menu, "sort_order"), "排在巡检中心（17）后面");
        assertEquals(1, intColumn(menu, "visible"), "进侧边栏");
        assertEquals(1, intColumn(menu, "built_in"), "迁移写入的内置项");
        assertEquals(List.of("agent:view", "agent:org:view", CODE), childrenOf("agent-team:view"));

        // 授权：只有超级管理员多出这一个编码，其他角色的授权一条不变、也拿不到它
        Map<Long, Set<String>> grantsAfter = grantsByRole(jdbc);
        assertEquals(grantsBefore.keySet(), grantsAfter.keySet());
        assertTrue(grantsAfter.size() > 1, "快照里有除超管以外的角色");
        grantsBefore.forEach((roleId, codes) -> {
            Set<String> expected = new LinkedHashSet<>(codes);
            if (roleId == superAdmin) {
                expected.add(CODE);
            }
            assertEquals(expected, grantsAfter.get(roleId), "角色 " + roleId + " 的授权");
        });
        assertEquals(List.of(superAdmin), jdbc.queryForList(
                "SELECT rp.role_id FROM sys_role_permission rp WHERE rp.permission_code = ?", Long.class, CODE));
    }

    @Test
    void dataStatementsAreRepeatableAndKeepWhatTheAdministratorChanged() {
        List<String> statements = ImAgentIntegrationSchema.statements();
        statements.forEach(jdbc::execute);
        // 管理员已经把开关打开、换了模型、开放了员工：再执行迁移不能把它们改回默认值
        jdbc.update("UPDATE sys_config_item SET plain_value = 'true' WHERE config_group = 'agent.im' AND config_key = 'enabled'");
        jdbc.update("UPDATE sys_config_item SET plain_value = 'new-provider/other' WHERE config_group = 'agent.im' AND config_key = 'defaultModel'");
        jdbc.update("UPDATE pm_agent_definition SET im_shared = 1 WHERE id = 'agent-1'");
        List<List<String>> first = state();

        // 加列那一条由 Flyway 只执行一次（再执行会报列已存在），其余语句全部可重复
        statements.stream().skip(1).forEach(jdbc::execute);

        assertEquals(first, state(), "重复执行后配置项、权限、授权与已开放标记都不变");
        assertEquals("true", jdbc.queryForObject(
                "SELECT plain_value FROM sys_config_item WHERE config_group = 'agent.im' AND config_key = 'enabled'", String.class));
    }

    @Test
    void uniqueKeysRejectTheSecondTaskBindingAndIdentity() {
        ImAgentIntegrationSchema.statements().forEach(jdbc::execute);

        insertBinding(1L, "agent-1", "agt-1");
        assertThrows(DuplicateKeyException.class, () -> insertBinding(2L, "agent-1", "agt-2"), "agent_id 唯一");
        assertThrows(DuplicateKeyException.class, () -> insertBinding(3L, "agent-2", "agt-1"), "im_agent_id 唯一");
        assertEquals(1, count("pm_agent_im_binding"));

        insertTask("tsk-1");
        assertThrows(DuplicateKeyException.class, () -> insertTask("tsk-1"), "im_task_id 唯一：一个任务只处理一次");
        assertEquals(1, count("pm_agent_im_task"));

        insertGroupSetting(1L, "grp-1", "model-a");
        assertThrows(DuplicateKeyException.class, () -> insertGroupSetting(1L, "grp-1", "model-b"), "绑定与群的组合唯一");
        insertGroupSetting(1L, "grp-2", "model-a");
        insertGroupSetting(2L, "grp-1", "model-a");

        insertIdentity("shihao", "zhangsan");
        assertThrows(DuplicateKeyException.class, () -> insertIdentity("shihao", "lisi"), "im_user_id 唯一");
        assertThrows(DuplicateKeyException.class, () -> insertIdentity("lisi", "zhangsan"), "一个账号只对应一个平台用户");
        assertEquals(1, count("pm_im_identity"));
    }

    // ================= T-20：改名迁移（在 H2 上按 ImAgentIntegrationSchema.namingStatements 的等价语句执行）=================

    @Test
    void namingMigrationRenamesTablesColumnsAndKeysAndKeepsUniqueness() {
        seedAfterPhaseOne();
        ImAgentIntegrationSchema.namingStatements().forEach(jdbc::execute);

        // 表：旧名字不在了，新名字在；数据跟着走
        for (int index = 0; index < NEW_TABLES.size(); index++) {
            assertEquals(0, tablesNamed(NEW_TABLES.get(index)), NEW_TABLES.get(index) + " 应当已经改名");
            assertEquals(1, tablesNamed(RENAMED_TABLES.get(index)), RENAMED_TABLES.get(index));
            assertEquals(1, count(RENAMED_TABLES.get(index)), RENAMED_TABLES.get(index) + " 里的数据跟着走");
        }
        // 列：按新名字读得出来，值不变；员工表上的开放标记同样
        Map<String, Object> binding = jdbc.queryForMap("SELECT platform_agent_id, platform_gateway, platform_token_encrypted, "
                + "platform_online, platform_agent_name FROM pm_agent_integration_binding");
        assertEquals("agt-1", binding.get("platform_agent_id"));
        assertEquals("http://platform.example/agent/v1", binding.get("platform_gateway"));
        assertEquals("mcp:v1:cipher", binding.get("platform_token_encrypted"));
        assertEquals(0, ((Number) binding.get("platform_online")).intValue());
        assertEquals(1, jdbc.queryForObject("SELECT integration_shared FROM pm_agent_definition WHERE id = 'agent-1'", Integer.class));
        assertEquals("grp-1", jdbc.queryForObject("SELECT platform_group_id FROM pm_agent_integration_group_setting", String.class));
        assertEquals("shihao", jdbc.queryForObject("SELECT platform_user_id FROM pm_agent_integration_identity", String.class));
        // 可空性不变：绑定没有平台显示名，任务的会话编号为空
        assertNull(binding.get("platform_agent_name"));
        assertNull(jdbc.queryForObject("SELECT platform_group_id FROM pm_agent_integration_task WHERE platform_task_id = 'tsk-1'", String.class));

        // 改了名的列上唯一索引仍在：平台 Agent 编号、平台任务号
        insertRenamedBinding(2L, "agent-2", "agt-2");
        assertThrows(DuplicateKeyException.class, () -> insertRenamedBinding(3L, "agent-3", "agt-1"), "platform_agent_id 唯一");
        jdbc.update("INSERT INTO pm_agent_integration_task(binding_id, platform_task_id, status, created_at, updated_at) "
                + "VALUES (1, 'tsk-2', 'RECEIVED', '2026-12-24 09:00:00', '2026-12-24 09:00:00')");
        assertThrows(DuplicateKeyException.class, () -> jdbc.update("INSERT INTO pm_agent_integration_task(binding_id, "
                + "platform_task_id, status, created_at, updated_at) VALUES (1, 'tsk-1', 'RECEIVED', "
                + "'2026-12-24 09:00:00', '2026-12-24 09:00:00')"), "platform_task_id 唯一");
    }

    @Test
    void namingMigrationMovesConfigPermissionConversationSourceAndJobCode() {
        seedAfterPhaseOne();
        long superAdmin = jdbc.queryForObject("SELECT id FROM sys_role WHERE role_code = 'SUPER_ADMIN'", Long.class);
        ImAgentIntegrationSchema.namingStatements().forEach(jdbc::execute);

        // 配置：8 个键都到了 agent.integration，agent.im 空了；键和值不变，名称换成新说法，管理员自己改过的名称保留
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, String> values = new LinkedHashMap<>();
        jdbc.query("SELECT config_key, config_name, plain_value FROM sys_config_item WHERE config_group = 'agent.integration' "
                + "ORDER BY config_key", row -> {
            names.put(row.getString("config_key"), row.getString("config_name"));
            values.put(row.getString("config_key"), row.getString("plain_value"));
        });
        assertEquals(Map.of("enabled", "Agent 接入开关",
                "defaultRunMode", "经接入平台新建分身的默认运行方式",
                "defaultModel", "接入平台数字员工默认模型",
                "defaultReasoningLevel", "接入平台数字员工默认推理强度",
                "pollIntervalMs", "Agent 接入拉任务间隔（毫秒）",
                "maxConcurrentTasks", "Agent 接入同时运行任务上限",
                "resultMaxLength", "Agent 接入交回结果字符上限",
                "writeEnabled", "自己起的名字"), names);
        assertEquals(CONFIG_VALUES.keySet(), values.keySet(), "键名不变");
        assertEquals("true", values.get("enabled"), "管理员打开的开关保持打开");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_config_item WHERE config_group = 'agent.im'", Integer.class));
        assertEquals("全局同时运行的平台任务数，超出的停在已接单状态等有空位再发起，填整数", jdbc.queryForObject(
                "SELECT remark FROM sys_config_item WHERE config_group = 'agent.integration' AND config_key = 'maxConcurrentTasks'", String.class));

        // 权限：编码、名称、路由都换了，仍挂在「Agent团队」下；授权跟着换，旧码不再出现
        Map<String, Object> menu = permission(jdbc, "agent:integration:manage");
        assertEquals("Agent 接入管理", stringColumn(menu, "permission_name"));
        assertEquals("/agents/integration", stringColumn(menu, "route_path"));
        assertEquals("agent-team:view", stringColumn(menu, "parent_code"), "仍挂在 Agent团队下");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE permission_code = 'agent:im:manage'", Integer.class));
        assertEquals(List.of(superAdmin), jdbc.queryForList(
                "SELECT rp.role_id FROM sys_role_permission rp WHERE rp.permission_code = ?", Long.class, "agent:integration:manage"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_role_permission WHERE permission_code = 'agent:im:manage'", Integer.class));

        // 会话来源：只有 IM_TASK 换成 AGENT_TASK，别的来源不动
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pm_agent_conversation WHERE id = 'conv-task' AND source = 'AGENT_TASK' AND source_ref = 'tsk-1'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation WHERE source = 'USER'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation WHERE source = 'IM_TASK'", Integer.class));

        // 连接器的任务配置：编码、名称、说明都换了，调度值和启停保留；别的任务不动
        Map<String, Object> job = jdbc.queryForMap("SELECT job_name, schedule_value, enabled, param_desc FROM sys_job_config WHERE job_code = 'AGENT_CONNECTOR'");
        assertEquals("平台 Agent 连接器", job.get("job_name"));
        assertEquals("无参数；手动触发即执行一轮心跳、拉任务、接单与对账（受 agent.integration.enabled 控制，幂等）", job.get("param_desc"));
        assertEquals("1000", job.get("schedule_value"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_job_config WHERE job_code = 'IM_AGENT_CONNECTOR'", Integer.class));
        assertEquals("Agent执行派发", jdbc.queryForObject(
                "SELECT job_name FROM sys_job_config WHERE job_code = 'AGENT_EXECUTION_DISPATCH'", String.class));
    }

    @Test
    void namingMigrationIsGuardedRepeatableAndMovesTheServiceKeyWithoutTouchingItsCipher() {
        seedAfterPhaseOne();
        // 管理员已经在新的组里自己建了一个 enabled：这一行保留，旧组里那一行不再搬过去（不撞 uk_sys_config_group_key）
        jdbc.update("INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled) "
                + "VALUES ('agent.integration', 'enabled', '管理员自己建的', 'TEXT', 'false', 1)");
        // 服务密钥是加密类型，放在旧的组里
        jdbc.update("INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, encrypted_value, masked_value, enabled) "
                + "VALUES ('im.integration', 'inboundToken', 'IM 服务密钥', 'SECRET', 'enc:v1:secret', '****', 1)");
        int configRows = count("sys_config_item");
        ImAgentIntegrationSchema.namingStatements().forEach(jdbc::execute);

        assertEquals(configRows, count("sys_config_item"), "一行不多一行不少");
        assertEquals("管理员自己建的", configValue("agent.integration", "enabled", "config_name"));
        assertEquals("true", configValue("agent.im", "enabled", "plain_value"), "新组里已有同键时，旧组的那一行原地不动");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_config_item WHERE config_group = 'agent.im'", Integer.class));
        assertEquals("enc:v1:secret", configValue("agent.integration", "serviceToken", "encrypted_value"), "密文原样搬到新的组和键下");
        assertEquals("IM 服务密钥", configValue("agent.integration", "serviceToken", "config_name"), "管理员录入的名称不动");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_config_item WHERE config_group = 'im.integration'", Integer.class));

        // 数据语句可重复：再执行一遍，状态不变
        List<List<String>> first = namingState();
        ImAgentIntegrationSchema.namingStatements().stream().filter(statement -> statement.startsWith("UPDATE")).forEach(jdbc::execute);
        assertEquals(first, namingState(), "重复执行数据语句后配置、权限、授权、会话来源、任务配置都不变");
    }

    // ================= T-23a：关联迁移（在 H2 上按 ImAgentIntegrationSchema.linkStatements 的等价语句执行）=================

    @Test
    void linkMigrationCreatesBothTablesAddsTaskColumnsAndDropsLocalRunMode() {
        seedAfterNaming();
        int configRows = count("sys_config_item");
        ImAgentIntegrationSchema.linkStatements().forEach(jdbc::execute);

        // 两张新表都建出来了，且是空表
        for (String table : LINK_TABLES) {
            assertEquals(1, tablesNamed(table), table);
            assertEquals(0, count(table), table);
        }

        // 关联表：同一个对方 Agent 对一个云端分身只有一条，凭据的摘要唯一；类型不同的对方 Agent 是另一条
        insertLink(1L, "agent-1", "LOCAL", "peer-1", "hash-1", "shihao");
        Map<String, Object> link = jdbc.queryForMap("SELECT * FROM pm_agent_integration_link WHERE id = 1");
        assertEquals("agent-1", stringColumn(link, "agent_id"));
        assertEquals("LOCAL", stringColumn(link, "peer_type"));
        assertEquals("peer-1", stringColumn(link, "peer_agent_id"));
        assertEquals("本地助手", stringColumn(link, "peer_agent_name"));
        assertEquals("http://10.10.8.21:18080/agent/peer", stringColumn(link, "peer_endpoint"));
        assertEquals("mcp:v1:cipher", stringColumn(link, "peer_token_encrypted"));
        assertEquals("hash-1", stringColumn(link, "credential_hash"));
        assertEquals("shihao", stringColumn(link, "peer_username"));
        assertEquals("ACTIVE", stringColumn(link, "status"));
        assertEquals(0, ((Number) column(link, "version")).intValue());
        assertThrows(DuplicateKeyException.class, () -> insertLink(2L, "agent-1", "LOCAL", "peer-1", "hash-2", "shihao"),
                "同一个对方 Agent 对一个云端分身只有一条");
        assertThrows(DuplicateKeyException.class, () -> insertLink(3L, "agent-2", "LOCAL", "peer-2", "hash-1", "shihao"),
                "凭据的摘要唯一");
        insertLink(4L, "agent-1", "PLATFORM", "peer-1", "hash-4", "shihao");
        assertEquals(2, count("pm_agent_integration_link"));
        assertEquals(1, indexColumnCount("pm_agent_integration_link", "idx_agent_integration_link_peer_username", "peer_username"));

        // 待送达表：正文可空，推送次数默认 0；(link_id, message_id) 唯一，不同关联的同一个消息号互不影响
        insertOutbox(1L, 1L, "reply", "msg-1", "{\"text\":\"好的\"}");
        Map<String, Object> outbox = jdbc.queryForMap("SELECT * FROM pm_agent_integration_peer_outbox WHERE id = 1");
        assertEquals("reply", stringColumn(outbox, "type"));
        assertEquals("msg-1", stringColumn(outbox, "message_id"));
        assertEquals("{\"text\":\"好的\"}", stringColumn(outbox, "payload"));
        assertEquals(0, ((Number) column(outbox, "attempts")).intValue());
        assertEquals("PENDING", stringColumn(outbox, "status"));
        assertNull(column(outbox, "quote_message_id"));
        assertThrows(DuplicateKeyException.class, () -> insertOutbox(2L, 1L, "message", "msg-1", null), "同一条消息只入队一次");
        insertOutbox(3L, 4L, "message", "msg-1", null);
        assertEquals(2, count("pm_agent_integration_peer_outbox"));
        assertEquals(3, indexColumnCount("pm_agent_integration_peer_outbox", "idx_agent_integration_peer_outbox_link", null),
                "关联、状态、下一次推送时间三列的索引");

        // 平台任务表：存量任务的来源是 PLATFORM，没有关联；关联列上有索引
        Map<String, Object> task = jdbc.queryForMap("SELECT source, link_id FROM pm_agent_integration_task WHERE platform_task_id = 'tsk-1'");
        assertEquals("PLATFORM", stringColumn(task, "source"));
        assertNull(column(task, "link_id"));
        assertEquals(1, indexColumnCount("pm_agent_integration_task", "idx_agent_integration_task_link", "link_id"));

        // 本地运行方式：LOCAL 的绑定改成 SERVER，别的绑定不动；run_mode 仍是非空的 VARCHAR(16)
        assertEquals(List.of("SERVER", "SERVER"), jdbc.queryForList(
                "SELECT run_mode FROM pm_agent_integration_binding ORDER BY id", String.class));
        assertEquals("agt-1", jdbc.queryForObject(
                "SELECT platform_agent_id FROM pm_agent_integration_binding WHERE id = 1", String.class), "其余的列不动");
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("UPDATE pm_agent_integration_binding SET run_mode = NULL WHERE id = 1"), "仍然非空");
        assertEquals(16, ((Number) jdbc.queryForObject("SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.columns "
                + "WHERE UPPER(table_name) = 'PM_AGENT_INTEGRATION_BINDING' AND UPPER(column_name) = 'RUN_MODE'", Object.class)).intValue(),
                "仍然是最多 16 个字符");

        // 配置项：默认运行方式的值不再是 LOCAL，备注换成新说法，名称没提 LOCAL 所以不变；待送达保留天数默认 7
        assertEquals("SERVER", configValue("agent.integration", "defaultRunMode", "plain_value"));
        assertEquals("经接入平台新建分身的默认运行方式", configValue("agent.integration", "defaultRunMode", "config_name"));
        assertEquals("SERVER 由 WorkHub 服务器运行分身，已不再提供 LOCAL，本地 Agent 通过关联与云端分身直连",
                configValue("agent.integration", "defaultRunMode", "remark"));
        assertEquals("7", configValue("agent.integration", "peerOutboxRetentionDays", "plain_value"));
        assertEquals("TEXT", configValue("agent.integration", "peerOutboxRetentionDays", "value_type"));
        assertEquals("待送达消息保留天数", configValue("agent.integration", "peerOutboxRetentionDays", "config_name"));
        assertEquals("推给对方 Agent 但没送到的消息最多保留多少天，到期丢弃并记告警，填 1 到 365 的整数",
                configValue("agent.integration", "peerOutboxRetentionDays", "remark"));
        assertEquals(configRows + 1, count("sys_config_item"), "只多了这一个配置项");
    }

    @Test
    void linkMigrationIsRepeatableAndKeepsWhatTheAdministratorChanged() {
        seedAfterNaming();
        // 管理员改过默认运行方式的名称和备注，并且已经在新的组里自己建了一个保留天数（14 天）
        jdbc.update("UPDATE sys_config_item SET config_name = '自己起的名称', remark = '自己写的备注' "
                + "WHERE config_group = 'agent.integration' AND config_key = 'defaultRunMode'");
        jdbc.update("INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled) "
                + "VALUES ('agent.integration', 'peerOutboxRetentionDays', '管理员自己建的', 'TEXT', '14', 1)");
        int configRows = count("sys_config_item");
        List<String> statements = ImAgentIntegrationSchema.linkStatements();
        statements.forEach(jdbc::execute);

        // 建表、加列那几条由 Flyway 只执行一次（再执行会报已存在），其余语句全部可重复
        List<List<String>> first = linkState();
        statements.stream().filter(statement -> statement.startsWith("UPDATE") || statement.startsWith("INSERT")).forEach(jdbc::execute);
        assertEquals(first, linkState(), "重复执行数据语句后配置项和运行方式都不变");
        assertEquals(configRows, count("sys_config_item"), "已存在的键不覆盖，也不多出一行");
        assertEquals("14", configValue("agent.integration", "peerOutboxRetentionDays", "plain_value"), "管理员自己建的保留");
        assertEquals("SERVER", configValue("agent.integration", "defaultRunMode", "plain_value"), "值是 LOCAL 时照常改成 SERVER");
        assertEquals("自己起的名称", configValue("agent.integration", "defaultRunMode", "config_name"), "管理员改过的文字保留");
        assertEquals("自己写的备注", configValue("agent.integration", "defaultRunMode", "remark"));
    }

    /** 改名迁移执行完之后（关联迁移之前）的数据：两条绑定，一条 SERVER、一条 LOCAL；管理员把默认运行方式设成了 LOCAL。 */
    private void seedAfterNaming() {
        seedAfterPhaseOne();
        ImAgentIntegrationSchema.namingStatements().forEach(jdbc::execute);
        insertRenamedBinding(2L, "agent-2", "agt-2");
        jdbc.update("UPDATE pm_agent_integration_binding SET run_mode = 'LOCAL' WHERE id = 2");
        jdbc.update("UPDATE sys_config_item SET plain_value = 'LOCAL' "
                + "WHERE config_group = 'agent.integration' AND config_key = 'defaultRunMode'");
    }

    /** 关联迁移动到的数据：绑定的运行方式和配置项的完整状态（不含会自动更新的时间戳）。 */
    private List<List<String>> linkState() {
        List<List<String>> state = new ArrayList<>();
        state.addAll(jdbc.query("SELECT id, agent_id, run_mode, status FROM pm_agent_integration_binding ORDER BY id", (rs, index) -> row(rs, 4)));
        state.addAll(jdbc.query("SELECT config_group, config_key, config_name, value_type, plain_value, enabled, remark FROM sys_config_item "
                + "ORDER BY config_group, config_key", (rs, index) -> row(rs, 7)));
        return state;
    }

    private void insertLink(long id, String agentId, String peerType, String peerAgentId, String credentialHash, String peerUsername) {
        jdbc.update("INSERT INTO pm_agent_integration_link(id, agent_id, peer_type, peer_agent_id, peer_agent_name, peer_endpoint, "
                        + "peer_token_encrypted, credential_hash, peer_username, status, created_by, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, ?, '本地助手', 'http://10.10.8.21:18080/agent/peer', 'mcp:v1:cipher', ?, ?, 'ACTIVE', 'system', "
                        + "'2026-12-25 03:00:00', '2026-12-25 03:00:00', 0)",
                id, agentId, peerType, peerAgentId, credentialHash, peerUsername);
    }

    private void insertOutbox(long id, long linkId, String type, String messageId, String payload) {
        jdbc.update("INSERT INTO pm_agent_integration_peer_outbox(id, link_id, type, message_id, payload, status, created_at) "
                + "VALUES (?, ?, ?, ?, ?, 'PENDING', '2026-12-25 03:00:00')", id, linkId, type, messageId, payload);
    }

    /** 某个索引里有几列（column 为 null 时数它的全部列）。 */
    private int indexColumnCount(String table, String index, String column) {
        String sql = "SELECT COUNT(*) FROM information_schema.index_columns WHERE UPPER(table_name) = ? AND UPPER(index_name) = ?";
        return column == null
                ? jdbc.queryForObject(sql, Integer.class, table.toUpperCase(Locale.ROOT), index.toUpperCase(Locale.ROOT))
                : jdbc.queryForObject(sql + " AND UPPER(column_name) = ?", Integer.class, table.toUpperCase(Locale.ROOT),
                        index.toUpperCase(Locale.ROOT), column.toUpperCase(Locale.ROOT));
    }

    /** 一期迁移执行完之后、改名之前的数据：四张表各一行，员工已开放，开关已被管理员打开、一个配置项被改过名称，另有一个 IM_TASK 会话和连接器的任务配置。 */
    private void seedAfterPhaseOne() {
        ImAgentIntegrationSchema.statements().forEach(jdbc::execute);
        insertBinding(1L, "agent-1", "agt-1");
        insertTask("tsk-1");
        insertGroupSetting(1L, "grp-1", "model-a");
        insertIdentity("shihao", "zhangsan");
        jdbc.update("UPDATE pm_agent_definition SET im_shared = 1 WHERE id = 'agent-1'");
        jdbc.update("UPDATE sys_config_item SET plain_value = 'true' WHERE config_group = 'agent.im' AND config_key = 'enabled'");
        jdbc.update("UPDATE sys_config_item SET config_name = '自己起的名字' WHERE config_group = 'agent.im' AND config_key = 'writeEnabled'");
        jdbc.update("INSERT INTO pm_agent_conversation (id, agent_id, source, source_ref) VALUES "
                + "('conv-task', 'agent-1', 'IM_TASK', 'tsk-1'), ('conv-user', 'agent-1', 'USER', NULL)");
        jdbc.update("INSERT INTO sys_job_config (job_code, job_name, schedule_type, schedule_value, default_schedule_value, enabled, "
                + "allow_manual_trigger, param_desc, remark) VALUES "
                + "('IM_AGENT_CONNECTOR', 'IM分身连接器', 'FIXED_DELAY', '1000', '1000', 1, 1, "
                + "'无参数；手动触发即执行一轮心跳、拉任务、接单与对账（受 agent.im.enabled 控制，幂等）', 'DynamicJobScheduler 启动种子'), "
                + "('AGENT_EXECUTION_DISPATCH', 'Agent执行派发', 'FIXED_DELAY', '5000', '5000', 1, 1, '派发', 'DynamicJobScheduler 启动种子')");
    }

    private void insertRenamedBinding(long id, String agentId, String platformAgentId) {
        jdbc.update("INSERT INTO pm_agent_integration_binding(id, agent_id, platform_agent_id, platform_gateway, "
                        + "platform_token_encrypted, run_mode, status, created_by, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, 'http://platform.example/agent/v1', 'mcp:v1:cipher', 'SERVER', 'ACTIVE', 'system', "
                        + "'2026-12-24 09:00:00', '2026-12-24 09:00:00', 0)",
                id, agentId, platformAgentId);
    }

    private String configValue(String group, String key, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM sys_config_item WHERE config_group = ? AND config_key = ?", String.class, group, key);
    }

    /** 改名迁移动到的数据：配置项、权限、授权、会话来源、任务配置的完整状态（不含会自动更新的时间戳）。 */
    private List<List<String>> namingState() {
        List<List<String>> state = new ArrayList<>();
        state.addAll(jdbc.query("SELECT config_group, config_key, config_name, plain_value, encrypted_value, remark FROM sys_config_item "
                + "ORDER BY config_group, config_key", (rs, index) -> row(rs, 6)));
        state.addAll(jdbc.query("SELECT permission_code, permission_name, route_path, remark FROM sys_permission ORDER BY permission_code",
                (rs, index) -> row(rs, 4)));
        state.addAll(jdbc.query("SELECT role_id, permission_code FROM sys_role_permission ORDER BY role_id, permission_code",
                (rs, index) -> row(rs, 2)));
        state.addAll(jdbc.query("SELECT id, source, source_ref FROM pm_agent_conversation ORDER BY id", (rs, index) -> row(rs, 3)));
        state.addAll(jdbc.query("SELECT job_code, job_name, param_desc FROM sys_job_config ORDER BY job_code", (rs, index) -> row(rs, 3)));
        return state;
    }

    private int tablesNamed(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE UPPER(table_name) = ?",
                Integer.class, table.toUpperCase(Locale.ROOT));
    }

    private void insertBinding(long id, String agentId, String imAgentId) {
        jdbc.update("INSERT INTO pm_agent_im_binding(id, agent_id, im_agent_id, im_gateway, im_token_encrypted, run_mode, status, "
                        + "created_by, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, 'http://platform.example/agent/v1', 'mcp:v1:cipher', 'SERVER', 'ACTIVE', 'system', "
                        + "'2026-12-24 09:00:00', '2026-12-24 09:00:00', 0)",
                id, agentId, imAgentId);
    }

    private void insertTask(String imTaskId) {
        jdbc.update("INSERT INTO pm_agent_im_task(binding_id, im_task_id, status, created_at, updated_at) "
                + "VALUES (1, ?, 'RECEIVED', '2026-12-24 09:00:00', '2026-12-24 09:00:00')", imTaskId);
    }

    private void insertGroupSetting(long bindingId, String groupId, String model) {
        jdbc.update("INSERT INTO pm_agent_im_group_setting(binding_id, im_group_id, model, updated_by, updated_at) "
                + "VALUES (?, ?, ?, 'shihao', '2026-12-24 09:00:00')", bindingId, groupId, model);
    }

    private void insertIdentity(String imUserId, String username) {
        jdbc.update("INSERT INTO pm_im_identity(im_user_id, username, source, bound_by, bound_at) "
                + "VALUES (?, ?, 'ADMIN', 'admin', '2026-12-24 09:00:00')", imUserId, username);
    }

    /** 配置项、权限、授权和员工开放标记的完整状态，用于比较重复执行前后的差异（不含会自动更新的时间戳）。 */
    private List<List<String>> state() {
        List<List<String>> state = new ArrayList<>();
        state.addAll(jdbc.query("SELECT config_group, config_key, config_name, value_type, plain_value, enabled FROM sys_config_item "
                + "ORDER BY config_group, config_key", (rs, index) -> row(rs, 6)));
        state.addAll(jdbc.query("SELECT permission_code, permission_name, permission_type, parent_code, route_path, sort_order, "
                + "enabled, visible, built_in FROM sys_permission ORDER BY permission_code", (rs, index) -> row(rs, 9)));
        state.addAll(jdbc.query("SELECT role_id, permission_code FROM sys_role_permission ORDER BY role_id, permission_code",
                (rs, index) -> row(rs, 2)));
        state.addAll(jdbc.query("SELECT id, im_shared FROM pm_agent_definition ORDER BY id", (rs, index) -> row(rs, 2)));
        return state;
    }

    private static List<String> row(java.sql.ResultSet rs, int columns) throws java.sql.SQLException {
        List<String> values = new ArrayList<>(columns);
        for (int index = 1; index <= columns; index++) {
            values.add(rs.getString(index));
        }
        return values;
    }

    private int countOtherConfig() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM sys_config_item WHERE config_group <> 'agent.im'", Integer.class);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private List<String> childrenOf(String parent) {
        return jdbc.queryForList("SELECT permission_code FROM sys_permission WHERE parent_code = ? ORDER BY sort_order, id",
                String.class, parent);
    }
}
