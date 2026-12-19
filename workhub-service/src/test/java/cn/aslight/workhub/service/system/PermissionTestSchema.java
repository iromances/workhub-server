package cn.aslight.workhub.service.system;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 权限矩阵相关测试的公用底座：迁移前的表结构、运行库快照、迁移脚本的拆分与执行。
 * 快照只有权限点目录与角色授权，不含账号与业务数据。
 */
public final class PermissionTestSchema {
    public static final String MIGRATION = "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261218_190000__permission_menu_matrix.sql";
    public static final String SNAPSHOT = "src/test/resources/permission-matrix/permission-snapshot-20261218.tsv";
    static final int SUPER_ADMIN = 1;
    public static final String DIR = "DIR";
    public static final String MENU = "MENU";
    public static final String BUTTON = "BUTTON";

    private PermissionTestSchema() {
    }

    /** 迁移前的结构：列名、类型宽度与唯一键和 V2 一致，省略索引。 */
    public static void createPreMigrationSchema(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE sys_role (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  role_code VARCHAR(64) NOT NULL,
                  role_name VARCHAR(128) NOT NULL,
                  role_type VARCHAR(32) NOT NULL DEFAULT 'CUSTOM',
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  built_in TINYINT(1) NOT NULL DEFAULT 0,
                  remark VARCHAR(255) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  CONSTRAINT uk_sys_role_code UNIQUE (role_code)
                )
                """);
        jdbc.execute("""
                CREATE TABLE sys_permission (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  permission_code VARCHAR(128) NOT NULL,
                  permission_name VARCHAR(128) NOT NULL,
                  permission_type VARCHAR(32) NOT NULL,
                  parent_code VARCHAR(128) NULL,
                  route_path VARCHAR(255) NULL,
                  api_method VARCHAR(16) NULL,
                  api_pattern VARCHAR(255) NULL,
                  sort_order INT NOT NULL DEFAULT 0,
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  remark VARCHAR(255) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  CONSTRAINT uk_sys_permission_code UNIQUE (permission_code)
                )
                """);
        jdbc.execute("""
                CREATE TABLE sys_user_role (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  user_id BIGINT NOT NULL,
                  role_id BIGINT NOT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  CONSTRAINT uk_sys_user_role UNIQUE (user_id, role_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE sys_role_permission (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  role_id BIGINT NOT NULL,
                  permission_code VARCHAR(128) NOT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  CONSTRAINT uk_sys_role_permission UNIQUE (role_id, permission_code)
                )
                """);
        jdbc.execute("""
                CREATE TABLE sys_user (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  user_name VARCHAR(64) NOT NULL,
                  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                  deleted TINYINT(1) NOT NULL DEFAULT 0
                )
                """);
        jdbc.execute("CREATE TABLE sys_login_log (id INT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE sys_operation_log (id INT PRIMARY KEY)");
    }

    /** 灌入快照；超级管理员拥有全部权限点。 */
    public static void loadSnapshot(JdbcTemplate jdbc) {
        Snapshot snapshot = readSnapshot();
        for (PermissionRow row : snapshot.permissions()) {
            jdbc.update("INSERT INTO sys_permission (id, permission_code, permission_name, permission_type, parent_code, route_path, sort_order, enabled, remark) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    row.id(), row.code(), row.name(), row.type(), row.parent(), row.route(), row.sortOrder(), true, row.remark());
        }
        for (RoleRow role : snapshot.roles()) {
            jdbc.update("INSERT INTO sys_role (id, role_code, role_name, role_type, enabled, built_in, remark) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    role.id(), role.code(), role.name(), role.type(), role.enabled(), role.builtIn(), role.remark());
        }
        for (Map.Entry<Integer, Set<String>> grant : snapshot.grants().entrySet()) {
            for (String code : grant.getValue()) {
                jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (?, ?)", grant.getKey(), code);
            }
        }
        for (PermissionRow row : snapshot.permissions()) {
            jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (?, ?)", SUPER_ADMIN, row.code());
        }
    }

    public static Snapshot readSnapshot() {
        List<PermissionRow> permissions = new ArrayList<>();
        List<RoleRow> roles = new ArrayList<>();
        Map<Integer, Set<String>> grants = new LinkedHashMap<>();
        for (String line : readLines(SNAPSHOT)) {
            if (line.isBlank()) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            switch (columns[0]) {
                case "P" -> permissions.add(new PermissionRow(Long.parseLong(columns[1]), columns[2], columns[3], columns[4],
                        nullable(columns[5]), nullable(columns[6]), Integer.parseInt(columns[7]), nullable(columns[8])));
                case "R" -> roles.add(new RoleRow(Long.parseLong(columns[1]), columns[2], columns[3], columns[4],
                        Integer.parseInt(columns[5]), Integer.parseInt(columns[6]), nullable(columns[7])));
                case "G" -> grants.computeIfAbsent(Integer.parseInt(columns[1]), key -> new LinkedHashSet<>())
                        .addAll(List.of(columns[2].split(" ")));
                default -> {
                    // 文件头的 # 注释
                }
            }
        }
        assertEquals(121, permissions.size(), "快照应有 121 个权限点");
        assertEquals(15, roles.size(), "快照应有 15 个角色");
        return new Snapshot(permissions, roles, grants);
    }

    /** 迁移后的结构：迁移前的表加结构变更，供 Mapper 测试使用。 */
    public static void createMigratedSchema(JdbcTemplate jdbc) {
        createPreMigrationSchema(jdbc);
        applyStructure(jdbc);
    }

    /** 只执行迁移里的结构变更。 */
    public static void applyStructure(JdbcTemplate jdbc) {
        statements().stream().filter(PermissionTestSchema::isStructure).forEach(jdbc::execute);
    }

    public static void applyData(JdbcTemplate jdbc) {
        statements().stream().filter(statement -> !isStructure(statement)).forEach(jdbc::execute);
    }

    /** 按分号拆分语句，去掉 -- 行注释；脚本里的字符串不含分号与转义引号。 */
    public static List<String> statements() {
        return statements(MIGRATION);
    }

    /** 读取指定的迁移脚本并拆分语句，之后迁移的验收用例沿用同一套拆分规则。 */
    public static List<String> statements(String migration) {
        String sql;
        try {
            sql = Files.readString(Path.of(migration), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取迁移脚本失败：" + migration, e);
        }
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < sql.length(); index++) {
            char symbol = sql.charAt(index);
            if (!quoted && symbol == '-' && sql.startsWith("--", index)) {
                int lineEnd = sql.indexOf('\n', index);
                index = lineEnd < 0 ? sql.length() : lineEnd;
                continue;
            }
            if (symbol == '\'') {
                quoted = !quoted;
            }
            if (symbol == ';' && !quoted) {
                addStatement(statements, current);
            } else {
                current.append(symbol);
            }
        }
        addStatement(statements, current);
        return statements;
    }

    private static boolean isStructure(String statement) {
        return statement.stripLeading().toUpperCase().startsWith("ALTER TABLE");
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        String statement = current.toString().strip();
        if (!statement.isEmpty()) {
            statements.add(statement);
        }
        current.setLength(0);
    }

    /** 角色 → 全部授权编码（含树外、停用）。 */
    public static Map<Long, Set<String>> grantsByRole(JdbcTemplate jdbc) {
        Map<Long, Set<String>> grants = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT role_id, permission_code FROM sys_role_permission ORDER BY role_id, permission_code")) {
            grants.computeIfAbsent(((Number) column(row, "role_id")).longValue(), key -> new LinkedHashSet<>())
                    .add((String) column(row, "permission_code"));
        }
        return grants;
    }

    /** 权限点与授权的完整状态，用于比较重复执行前后的差异。 */
    public static List<Map<String, Object>> fullState(JdbcTemplate jdbc) {
        List<Map<String, Object>> state = new ArrayList<>(jdbc.queryForList(
                "SELECT permission_code, permission_name, permission_type, parent_code, route_path, sort_order, enabled, visible, built_in, remark "
                        + "FROM sys_permission ORDER BY permission_code"));
        state.addAll(jdbc.queryForList(
                "SELECT role_id, permission_code FROM sys_role_permission ORDER BY role_id, permission_code"));
        return state;
    }

    public static Map<String, Integer> countsByType(JdbcTemplate jdbc) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT permission_type, COUNT(*) AS cnt FROM sys_permission GROUP BY permission_type ORDER BY permission_type")) {
            counts.put((String) column(row, "permission_type"), intColumn(row, "cnt"));
        }
        return counts;
    }

    public static Map<String, Object> permission(JdbcTemplate jdbc, String code) {
        return jdbc.queryForMap("SELECT * FROM sys_permission WHERE permission_code = ?", code);
    }

    /** H2 返回的列名大小写随模式而异，按忽略大小写取值。 */
    public static Object column(Map<String, Object> row, String column) {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(column)) {
                return entry.getValue();
            }
        }
        throw new IllegalArgumentException("没有这一列：" + column);
    }

    public static int intColumn(Map<String, Object> row, String column) {
        return ((Number) column(row, column)).intValue();
    }

    public static String stringColumn(Map<String, Object> row, String column) {
        return (String) column(row, column);
    }

    private static List<String> readLines(String resource) {
        try {
            return Files.readAllLines(Path.of(resource), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取快照失败：" + resource, e);
        }
    }

    private static String nullable(String value) {
        return "-".equals(value) ? null : value;
    }

    public static void assertCodeSatisfiesRule(String code) {
        assertTrue(code.matches("[a-z0-9][a-z0-9-]*(:[a-z0-9][a-z0-9-]*)+"), "编码不符合规则：" + code);
        assertTrue(code.length() <= 128, "编码过长：" + code);
    }

    /** 快照里的权限点全部处于启用状态。 */
    record PermissionRow(Long id, String code, String name, String type, String parent, String route, int sortOrder, String remark) {
    }

    record RoleRow(Long id, String code, String name, String type, int enabled, int builtIn, String remark) {
    }

    record Snapshot(List<PermissionRow> permissions, List<RoleRow> roles, Map<Integer, Set<String>> grants) {
    }
}
