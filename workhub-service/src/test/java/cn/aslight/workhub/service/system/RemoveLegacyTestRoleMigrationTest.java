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
 * 清理重复「测试人员」角色的迁移在 H2（MODE=MySQL）下的验收：测试协作新建的内置角色 TESTER 与早期手工
 * 创建的自定义角色 TEST 同名，本迁移把 TEST 的在用人员改挂 TESTER（已在 TESTER 里的人不重复插入），
 * 删除 TEST 的人员关联、授权与角色本身，其余角色与授权不受影响；重复执行结果不变。
 * 真实 MySQL 上的执行由发布时的 Flyway 完成，本测试保证迁移文本被改动后数据逻辑不悄悄走样。
 */
class RemoveLegacyTestRoleMigrationTest {
    private static final String MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261226_110000__remove_legacy_test_role.sql";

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
        // 19 = 旧自定义 TEST，30 = 新内置 TESTER，17 = 无关角色（DEV）做对照
        jdbc.update("INSERT INTO sys_role (id, role_code) VALUES (19, 'TEST'), (30, 'TESTER'), (17, 'DEV')");
        // 200：只有旧 TEST，迁后改挂 TESTER；201：已兼有 TEST 与 TESTER，不重复插入；202：只有 DEV，不受影响
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (200, 19), (201, 19), (201, 30), (202, 17)");
        jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES "
                + "(19, 'intake:view'), (30, 'test:center:view'), (17, 'agent:view')");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void removesLegacyTestReassignsHoldersToTesterAndIsRepeatable() {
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
        assertEquals(Map.of(200L, Set.of("TESTER"), 201L, Set.of("TESTER"), 202L, Set.of("DEV")),
                rolesByUser(), "旧 TEST 的用户改挂 TESTER 且不重复；无关用户不动");
        assertEquals(List.of("DEV", "TESTER"), roles().stream().sorted().toList(), "旧 TEST 已删，其余保留");
        assertEquals(0, jdbc.queryForList("SELECT role_id FROM sys_user_role WHERE user_id IN (200, 201) AND role_id = 19",
                Integer.class).size(), "旧 TEST 的人员关联已清");
        assertEquals(List.of("test:center:view"), grantsOf(30L), "新 TESTER 自己的授权不受影响");
        assertEquals(List.of("agent:view"), grantsOf(17L), "无关角色的授权不受影响");
        assertEquals(List.of(), grantsOf(19L), "已删角色不再有授权记录");
        assertTrue(roles().stream().noneMatch(code -> code.equals("TEST")), "同名角色只剩内置 TESTER");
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
