package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import static cn.aslight.workhub.dao.im.ImAgentIntegrationSchema.NEW_TABLES;
import static cn.aslight.workhub.service.system.PermissionTestSchema.grantsByRole;
import static cn.aslight.workhub.service.system.PermissionTestSchema.intColumn;
import static cn.aslight.workhub.service.system.PermissionTestSchema.permission;
import static cn.aslight.workhub.service.system.PermissionTestSchema.stringColumn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-f28567e3 T-01：一期迁移在 H2（MODE=MySQL）上的验收。输入是运行库快照加上权限矩阵迁移和「Agent团队」目录迁移之后的状态，
 * 核对加列、四张新表、配置项、菜单与授权，数据部分的可重复性，以及唯一索引的边界。
 * MySQL 8.4 上的执行由发布时的 Flyway 完成，本测试保证迁移文本被改动后数据逻辑不悄悄走样。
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
        // 迁移前已有员工：存量员工默认不开放到 IM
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
        assertThrows(DuplicateKeyException.class, () -> insertIdentity("lisi", "zhangsan"), "一个账号只对应一个 IM 用户");
        assertEquals(1, count("pm_im_identity"));
    }

    private void insertBinding(long id, String agentId, String imAgentId) {
        jdbc.update("INSERT INTO pm_agent_im_binding(id, agent_id, im_agent_id, im_gateway, im_token_encrypted, run_mode, status, "
                        + "created_by, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, 'http://im.example/agent/v1', 'mcp:v1:cipher', 'SERVER', 'ACTIVE', 'system', "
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
