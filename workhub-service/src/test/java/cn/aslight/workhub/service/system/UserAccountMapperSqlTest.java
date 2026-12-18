package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysAuditMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.SysUserRoleMapper;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.SysUserHistoryRow;
import cn.aslight.workhub.model.system.SysUserRoleCode;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REQ-f2d8aa4f：账号分页、角色批量查询、企微占用查询和账号历史的 Mapper SQL 在 H2（MySQL 模式）上跑。 */
class UserAccountMapperSqlTest {

    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private SysUserMapper userMapper;
    private SysUserRoleMapper userRoleMapper;
    private SysAuditMapper auditMapper;

    /** 列定义沿用 V1、V2 迁移里的同名表，去掉 H2 不需要的引擎、字符集和 ON UPDATE 子句。 */
    @BeforeEach
    void openDatabase() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : new String[] {
                """
                CREATE TABLE sys_user (
                  id BIGINT NOT NULL AUTO_INCREMENT,
                  user_name VARCHAR(64) NOT NULL,
                  display_name VARCHAR(128) NOT NULL,
                  password_hash VARCHAR(255) NOT NULL,
                  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  email VARCHAR(128) NULL,
                  mobile VARCHAR(32) NULL,
                  wecom_userid VARCHAR(128) NULL,
                  avatar_url VARCHAR(512) NULL,
                  must_change_password TINYINT(1) NOT NULL DEFAULT 0,
                  login_fail_count INT NOT NULL DEFAULT 0,
                  locked_until DATETIME NULL,
                  last_login_at DATETIME NULL,
                  last_login_ip VARCHAR(64) NULL,
                  deleted TINYINT(1) NOT NULL DEFAULT 0,
                  PRIMARY KEY (id),
                  UNIQUE KEY uk_sys_user_user_name (user_name),
                  UNIQUE KEY uk_sys_user_wecom_userid (wecom_userid)
                )""",
                """
                CREATE TABLE sys_role (
                  id BIGINT NOT NULL AUTO_INCREMENT,
                  role_code VARCHAR(64) NOT NULL,
                  role_name VARCHAR(128) NOT NULL,
                  role_type VARCHAR(32) NOT NULL DEFAULT 'CUSTOM',
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  built_in TINYINT(1) NOT NULL DEFAULT 0,
                  remark VARCHAR(255) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  PRIMARY KEY (id)
                )""",
                """
                CREATE TABLE sys_user_role (
                  id BIGINT NOT NULL AUTO_INCREMENT,
                  user_id BIGINT NOT NULL,
                  role_id BIGINT NOT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  PRIMARY KEY (id),
                  UNIQUE KEY uk_sys_user_role (user_id, role_id)
                )""",
                """
                CREATE TABLE sys_login_log (
                  id BIGINT NOT NULL AUTO_INCREMENT,
                  user_name VARCHAR(64) NOT NULL,
                  login_result VARCHAR(32) NOT NULL,
                  fail_reason VARCHAR(255) NULL,
                  ip VARCHAR(64) NULL,
                  user_agent VARCHAR(512) NULL,
                  occurred_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  PRIMARY KEY (id)
                )""",
                """
                CREATE TABLE sys_operation_log (
                  id BIGINT NOT NULL AUTO_INCREMENT,
                  operator_user_name VARCHAR(64) NOT NULL,
                  permission_code VARCHAR(128) NULL,
                  action_type VARCHAR(64) NOT NULL,
                  target_type VARCHAR(64) NOT NULL,
                  target_id VARCHAR(128) NULL,
                  before_snapshot TEXT NULL,
                  after_snapshot TEXT NULL,
                  result VARCHAR(32) NOT NULL,
                  error_message TEXT NULL,
                  ip VARCHAR(64) NULL,
                  occurred_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  PRIMARY KEY (id)
                )"""}) {
            jdbc.execute(ddl);
        }
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(SysUserMapper.class);
        configuration.addMapper(SysUserRoleMapper.class);
        configuration.addMapper(SysAuditMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var session = new SqlSessionTemplate(factory.getObject());
        userMapper = session.getMapper(SysUserMapper.class);
        userRoleMapper = session.getMapper(SysUserRoleMapper.class);
        auditMapper = session.getMapper(SysAuditMapper.class);
    }

    @AfterEach
    void closeDatabase() throws Exception {
        keepAlive.close();
    }

    @Test
    void listPagingCountsAndSlicesByTheSameFilters() {
        for (int index = 1; index <= 5; index++) {
            SysUserEntity user = insertUser("zhangsan" + index, "账号" + index);
            if (index == 3) {
                user.setStatus("DISABLED");
                userMapper.update(user);
            }
        }

        assertEquals(5L, userMapper.count(null, null, false));
        assertEquals(List.of(1L, 2L), ids(userMapper.findPage(null, null, false, 0, 2)));
        assertEquals(List.of(5L), ids(userMapper.findPage(null, null, false, 4, 2)));
        assertTrue(userMapper.findPage(null, null, false, 6, 2).isEmpty());
        assertEquals(5L, userMapper.count("zhangsan", null, false));
        assertEquals(5L, userMapper.count("", "", false));
        assertEquals(1L, userMapper.count("san3", null, false), "关键字匹配用户名");
        assertEquals(1L, userMapper.count("账号3", null, false), "关键字也匹配昵称");
        assertEquals(1L, userMapper.count(null, "DISABLED", false));
        assertEquals(List.of(3L), ids(userMapper.findPage(null, "DISABLED", false, 0, 20)));

        SysUserEntity page = userMapper.findPage("san3", null, false, 0, 20).getFirst();
        assertEquals("账号3", page.getDisplayName());
        assertEquals("13800138003", page.getMobile());
        assertEquals(Boolean.FALSE, page.getDeleted());
        assertEquals(Boolean.FALSE, page.getMustChangePassword());
    }

    @Test
    void roleCodesAreLoadedForManyUsersInRoleOrderAndWecomLookupSeesDeletedAccounts() {
        insertUser("zhangsan1", "账号1");
        insertUser("zhangsan2", "账号2");
        SysUserEntity third = insertUser("zhangsan3", "账号3");
        SysUserEntity removed = insertUser("zhangsan4", "账号4");
        jdbc.update("INSERT INTO sys_role (id, role_code, role_name) VALUES (2, 'DEV', '开发'), (1, 'SUPER_ADMIN', '超管')");
        userRoleMapper.insertUserRoles(1L, List.of(2L));
        userRoleMapper.insertUserRoles(1L, List.of(1L));
        userRoleMapper.insertUserRoles(third.getId(), List.of(1L));
        jdbc.update("UPDATE sys_user SET deleted = 1 WHERE id = ?", removed.getId());

        List<SysUserRoleCode> rows = userRoleMapper.findRoleCodesByUserIds(List.of(1L, 2L, 3L, 999L));

        assertEquals(List.of(new SysUserRoleCode(1L, "SUPER_ADMIN"), new SysUserRoleCode(1L, "DEV"),
                new SysUserRoleCode(third.getId(), "SUPER_ADMIN")), rows);
        assertEquals("zhangsan4", userMapper.findByWecomUserid("wecom-zhangsan4").getUserName());
        assertNull(userMapper.findByWecomUserid("nobody"));
    }

    @Test
    void historyMergesBothLogsNewestFirstAndFiltersByCategory() {
        auditMapper.insertLoginLog("zhangsan1", "SUCCESS", null, "10.0.0.1", "UA-Chrome");
        auditMapper.insertLoginLog("zhangsan1", "FAILED", "密码错误", "10.0.0.2", "UA-Firefox");
        auditMapper.insertLoginLog("zhangsan2", "SUCCESS", null, "10.0.0.9", "UA-Other");
        auditMapper.insertOperationLog("admin", "system:user:manage", "STATUS", "SYS_USER", "1",
                "状态=启用", "状态=停用", "SUCCESS", null, "10.0.0.3");
        auditMapper.insertOperationLog("admin", "system:user:manage", "UPDATE", "SYS_USER", "1",
                null, "更新账号 zhangsan1", "SUCCESS", null, "10.0.0.4");
        auditMapper.insertOperationLog("admin", "system:user:manage", "STATUS", "SYS_USER", "2",
                "状态=启用", "状态=停用", "SUCCESS", null, "10.0.0.5");
        at("sys_login_log", 1L, "2026-12-18 10:00:00");
        at("sys_login_log", 2L, "2026-12-18 10:00:05");
        at("sys_operation_log", 1L, "2026-12-18 10:00:05");
        at("sys_operation_log", 2L, "2026-12-18 10:00:10");

        assertEquals(4L, auditMapper.countUserHistory("zhangsan1", "1", true, true, "ALL"));
        List<SysUserHistoryRow> rows = auditMapper.findUserHistory("zhangsan1", "1", true, true, "ALL", 0, 10);

        assertEquals(List.of("OPERATION:UPDATE", "LOGIN:LOGIN_FAILED", "OPERATION:STATUS", "LOGIN:LOGIN_SUCCESS"),
                rows.stream().map(row -> row.getKind() + ":" + row.getAction()).toList());
        SysUserHistoryRow failed = rows.get(1);
        assertEquals("密码错误", failed.getDetail());
        assertEquals("zhangsan1", failed.getOperatorUserName());
        assertEquals("10.0.0.2", failed.getIp());
        assertEquals("UA-Firefox", failed.getUserAgent());
        assertNull(failed.getBeforeSnapshot());
        assertEquals(Timestamp.valueOf("2026-12-18 10:00:05"), Timestamp.valueOf(failed.getOccurredAt()));
        SysUserHistoryRow status = rows.get(2);
        assertEquals("状态=启用", status.getBeforeSnapshot());
        assertEquals("状态=停用", status.getAfterSnapshot());
        assertNull(status.getUserAgent());
        assertEquals("更新账号 zhangsan1", rows.getFirst().getAfterSnapshot());

        assertEquals(List.of("LOGIN:LOGIN_FAILED", "OPERATION:STATUS"), auditMapper.findUserHistory("zhangsan1", "1", true, true, "ALL", 1, 2)
                .stream().map(row -> row.getKind() + ":" + row.getAction()).toList());
        assertEquals(2L, auditMapper.countUserHistory("zhangsan1", "1", true, false, "LOGIN"));
        SysUserHistoryRow olderLogin = auditMapper.findUserHistory("zhangsan1", "1", true, false, "LOGIN", 1, 1).getFirst();
        assertEquals("LOGIN", olderLogin.getKind());
        assertEquals("LOGIN_SUCCESS", olderLogin.getAction(), "只查登录分支时同样按时间倒序，偏移 1 是较早的那条");
        assertEquals(1L, auditMapper.countUserHistory("zhangsan1", "1", false, true, "STATUS"));
        assertEquals(1L, auditMapper.countUserHistory("zhangsan1", "1", false, true, "PROFILE"));
        assertEquals(0L, auditMapper.countUserHistory("zhangsan1", "1", false, true, "PASSWORD"));
        assertEquals(0L, auditMapper.countUserHistory("zhangsan1", "1", false, true, "ROLE"));
        assertEquals(0L, auditMapper.countUserHistory("zhangsan1", "1", false, true, "OTHER"));
        assertEquals(0L, auditMapper.countUserHistory("nobody", "999", true, true, "ALL"), "别的账号的登录和操作都不计入");
    }

    private SysUserEntity insertUser(String userName, String displayName) {
        SysUserEntity user = new SysUserEntity();
        user.setUserName(userName);
        user.setDisplayName(displayName);
        user.setPasswordHash("hashed");
        user.setEmail(userName + "@corp.com");
        user.setMobile("1380013800" + userName.charAt(userName.length() - 1));
        user.setWecomUserid("wecom-" + userName);
        user.setStatus("ACTIVE");
        user.setMustChangePassword(false);
        userMapper.insert(user);
        return user;
    }

    private void at(String table, Long id, String time) {
        jdbc.update("UPDATE " + table + " SET occurred_at = ? WHERE id = ?", Timestamp.valueOf(time), id);
    }

    private static List<Long> ids(List<SysUserEntity> users) {
        return users.stream().map(SysUserEntity::getId).toList();
    }
}
