package cn.aslight.workhub.service.system;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-25 清理内置角色的迁移在 H2（MODE=MySQL）下的验收：需求处理人、支付配置管理员、普通用户、
 * 需求提出人、运维查看员五个角色的授权与人员关联一并删除；运维查看员（OPS_VIEWER）的在用人员改挂到
 * 运维管理员（OPS_ADMIN），已在运维管理员里的人不重复插入；其余角色与授权不受影响；重复执行结果不变。
 * 真实 MySQL 上的执行由发布时的 Flyway 完成，本测试保证迁移文本被改动后数据逻辑不悄悄走样。
 */
class RemoveUnusedBuiltinRolesMigrationTest {
    private static final String MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261225_120000__remove_unused_builtin_roles.sql";

    private JdbcDataSource source;
    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE sys_role (id BIGINT PRIMARY KEY, role_code VARCHAR(64))");
        jdbc.execute("CREATE TABLE sys_user_role (user_id BIGINT, role_id BIGINT)");
        jdbc.execute("CREATE TABLE sys_role_permission (role_id BIGINT, permission_code VARCHAR(128))");
        // 五个待删角色，加上运维管理员与一个无关角色（DEV）做对照
        jdbc.update("INSERT INTO sys_role (id, role_code) VALUES (4, 'DEMAND_HANDLER'), (5, 'OPS_VIEWER'), (6, 'OPS_ADMIN'), "
                + "(7, 'PAYMENT_ADMIN'), (8, 'NORMAL_USER'), (17, 'DEV'), (23, 'REQUESTER')");
        // 100：只有运维查看员，迁后改挂运维管理员；101：已兼有运维管理员，不重复插入；102：只有普通用户，迁后无角色；
        // 103：只有开发人员，不受影响
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (100, 5), (101, 5), (101, 6), (102, 8), (103, 17)");
        jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES "
                + "(5, 'agent:view'), (6, 'agent:view'), (17, 'agent:view'), (23, 'intake:view')");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void removesTheFiveRolesReassignsViewersAndIsRepeatable() {
        assertEquals(4, PermissionTestSchema.statements(MIGRATION).size(), "改挂一条、清理人员、清理授权、删角色");
        apply();
        assertMigrated();

        // 幂等：再执行一遍结果不变
        apply();
        assertMigrated();
    }

    private void apply() {
        PermissionTestSchema.statements(MIGRATION).forEach(jdbc::execute);
    }

    private void assertMigrated() {
        assertEquals(Map.of(100L, Set.of("OPS_ADMIN"), 101L, Set.of("OPS_ADMIN"), 103L, Set.of("DEV")),
                rolesByUser(), "运维查看员的用户改挂运维管理员且不重复；无关用户不动");
        assertEquals(0, jdbc.queryForList("SELECT role_id FROM sys_user_role WHERE user_id = 102", Integer.class).size(),
                "普通用户的用户只解除授权，不再有任何角色");
        assertEquals(List.of("DEV", "OPS_ADMIN"), roles().stream().sorted().toList(), "五个角色已删，其余保留");
        assertEquals(List.of("agent:view"), grantsOf(17L), "无关角色的授权不受影响");
        assertEquals(List.of("agent:view"), grantsOf(6L), "运维管理员自己的授权不受影响");
        assertEquals(List.of(), grantsOf(4L), "已删角色不再有授权记录");
        assertTrue(jdbc.queryForList("SELECT permission_code FROM sys_role_permission WHERE role_id = 23", String.class).isEmpty(),
                "需求提出人的授权一并删除");
    }

    private Map<Long, Set<String>> rolesByUser() {
        return jdbc.queryForList("SELECT ur.user_id AS uid, r.role_code AS code FROM sys_user_role ur "
                        + "JOIN sys_role r ON r.id = ur.role_id").stream()
                .collect(Collectors.groupingBy(row -> ((Number) row.get("uid")).longValue(),
                        Collectors.mapping(row -> (String) row.get("code"), Collectors.toCollection(HashSet::new))));
    }

    private List<String> roles() {
        return jdbc.queryForList("SELECT role_code FROM sys_role", String.class);
    }

    private List<String> grantsOf(long roleId) {
        return jdbc.queryForList("SELECT permission_code FROM sys_role_permission WHERE role_id = ?", String.class, roleId);
    }
}
