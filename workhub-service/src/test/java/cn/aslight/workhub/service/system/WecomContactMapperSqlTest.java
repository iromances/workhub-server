package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.WecomContactMapper;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.WecomDepartmentEntity;
import cn.aslight.workhub.model.system.WecomMemberDepartmentRow;
import cn.aslight.workhub.model.system.WecomMemberEntity;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REQ-1c3cc2f0：通讯录镜像表和同步用到的账号查询在 H2（MySQL 模式）上跑。列定义沿用迁移脚本，去掉引擎和字符集。 */
class WecomContactMapperSqlTest {

    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private WecomContactMapper contactMapper;
    private SysUserMapper userMapper;

    @BeforeEach
    void openDatabase() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : new String[] {
                """
                CREATE TABLE sys_wecom_department (
                  id BIGINT NOT NULL,
                  name VARCHAR(128) NOT NULL,
                  parent_id BIGINT NULL,
                  sort_order INT NOT NULL DEFAULT 0,
                  last_seen_at DATETIME NOT NULL,
                  PRIMARY KEY (id)
                )""",
                """
                CREATE TABLE sys_wecom_member (
                  wecom_userid VARCHAR(128) NOT NULL,
                  name VARCHAR(128) NOT NULL,
                  position VARCHAR(128) NULL,
                  wecom_status INT NULL,
                  main_department_id BIGINT NULL,
                  active TINYINT(1) NOT NULL DEFAULT 1,
                  first_seen_at DATETIME NOT NULL,
                  last_seen_at DATETIME NOT NULL,
                  PRIMARY KEY (wecom_userid)
                )""",
                """
                CREATE TABLE sys_wecom_member_department (
                  wecom_userid VARCHAR(128) NOT NULL,
                  department_id BIGINT NOT NULL,
                  PRIMARY KEY (wecom_userid, department_id)
                )""",
                """
                CREATE TABLE sys_user (
                  id BIGINT NOT NULL AUTO_INCREMENT,
                  user_name VARCHAR(64) NOT NULL,
                  display_name VARCHAR(128) NOT NULL,
                  email VARCHAR(128) NULL,
                  mobile VARCHAR(32) NULL,
                  wecom_userid VARCHAR(128) NULL,
                  avatar_url VARCHAR(512) NULL,
                  password_hash VARCHAR(255) NOT NULL,
                  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                  must_change_password TINYINT(1) NOT NULL DEFAULT 0,
                  login_fail_count INT NOT NULL DEFAULT 0,
                  locked_until DATETIME NULL,
                  last_login_at DATETIME NULL,
                  last_login_ip VARCHAR(64) NULL,
                  deleted TINYINT(1) NOT NULL DEFAULT 0,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  PRIMARY KEY (id),
                  UNIQUE KEY uk_sys_user_user_name (user_name),
                  UNIQUE KEY uk_sys_user_wecom_userid (wecom_userid)
                )"""}) {
            jdbc.execute(ddl);
        }
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(WecomContactMapper.class);
        configuration.addMapper(SysUserMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var session = new SqlSessionTemplate(factory.getObject());
        contactMapper = session.getMapper(WecomContactMapper.class);
        userMapper = session.getMapper(SysUserMapper.class);
    }

    @AfterEach
    void closeDatabase() throws Exception {
        keepAlive.close();
    }

    @Test
    void mirrorRowsAreWrittenPerKeyAndReadBackWithDepartments() {
        contactMapper.insertDepartment(department(1L, "总部", null, 10));
        contactMapper.insertDepartment(department(2L, "研发", 1L, 5));
        contactMapper.updateDepartment(department(1L, "集团总部", null, 1));
        contactMapper.insertMember(member("zhangsan", "张三", "工程师", 1, 2L));
        contactMapper.insertMember(member("lisi", "李四", null, 5, null));
        contactMapper.insertMemberDepartments("zhangsan", List.of(1L, 2L));
        contactMapper.insertMemberDepartments("lisi", List.of(2L));

        assertEquals("集团总部", contactMapper.findDepartments().getFirst().getName());
        assertEquals(1, contactMapper.findDepartments().getFirst().getSortOrder());
        assertEquals(2, contactMapper.findMembers().size());

        contactMapper.deleteMemberDepartments("zhangsan");
        contactMapper.insertMemberDepartments("zhangsan", List.of(2L));
        List<WecomMemberDepartmentRow> rows = contactMapper.findMembersWithDepartments(List.of("zhangsan", "lisi", "unknown"));

        assertEquals(List.of("lisi", "zhangsan"), rows.stream().map(WecomMemberDepartmentRow::getWecomUserid).distinct().toList());
        WecomMemberDepartmentRow lisi = rows.getFirst();
        assertEquals("李四", lisi.getName());
        assertNull(lisi.getPosition());
        assertEquals("研发", lisi.getDepartmentName());
        assertEquals("工程师", rows.get(1).getPosition());
        assertTrue(contactMapper.findActiveMemberWithDepartments("zhangsan").stream()
                .allMatch(row -> "研发".equals(row.getDepartmentName())), "删掉的关系不会残留");

        contactMapper.markMembersLeft(List.of("lisi", "unknown"));
        assertTrue(contactMapper.findActiveMemberWithDepartments("lisi").isEmpty(), "离开的成员不再按在职查询");
        assertEquals(1, contactMapper.findActiveMembersByNameWithDepartments("张三").size());
        assertTrue(contactMapper.findActiveMembersByNameWithDepartments("李四").isEmpty(), "离开的成员不再作为候选");
        assertEquals(Boolean.FALSE, contactMapper.findMembers().stream()
                .filter(member -> "lisi".equals(member.getWecomUserid())).findFirst().orElseThrow().getActive());
        assertEquals(Boolean.TRUE, contactMapper.findMembers().stream()
                .filter(member -> "zhangsan".equals(member.getWecomUserid())).findFirst().orElseThrow().getActive());
    }

    @Test
    void userQueriesCoverUnlinkedFilterBatchLookupAndTakenUserNames() {
        insertUser("admin", "管理员", null, false);
        insertUser("yinjun", "尹军", null, false);
        insertUser("cairui", "蔡锐", "20163", false);
        insertUser("gone", "已删除", "20199", true);

        assertEquals(List.of("yinjun"), userMapper.findUnlinked().stream().map(SysUserEntity::getUserName).toList(),
                "未关联账号不含内置管理员");
        assertEquals(List.of("cairui", "gone"), userMapper.findByWecomUserids(List.of("20163", "20199", "nobody")).stream()
                .map(SysUserEntity::getUserName).toList(), "按 userid 批量查找时已删除账号也能查到");
        assertEquals(4, userMapper.findUserNames().size(), "用户名包含已删除账号");

        assertEquals(1L, userMapper.count(null, null, true));
        assertEquals(List.of("yinjun"), userMapper.findPage(null, null, true, 0, 20).stream()
                .map(SysUserEntity::getUserName).toList());
        assertEquals(3L, userMapper.count(null, null, false), "默认列表不含已删除账号");
    }

    @Test
    void linkedProfileTargetsExcludeOtherPagesDisabledDeletedUnlinkedAndMirroredUsers() {
        insertUser("bound", "已关联", "linked", false);
        insertUser("mirrored", "有镜像", "known", false);
        insertUser("disabled", "停用", "disabled", false);
        insertUser("deleted", "删除", "deleted", true);
        insertUser("empty", "未关联", null, false);
        insertUser("other", "其他页", "other", false);
        userMapper.updateStatus(3L, "DISABLED");
        contactMapper.insertMember(member("known", "有镜像", "工程师", 1, 2L));
        contactMapper.markMembersLeft(List.of("known"));

        assertEquals(List.of("linked"), userMapper.findLinkedUseridsWithoutMirror(List.of(1L, 2L, 3L, 4L, 5L)));
        assertTrue(userMapper.findLinkedUseridsWithoutMirror(List.of(2L)).isEmpty(), "已离职镜像不能被只读查询覆盖");
        assertEquals(1, contactMapper.findMembers().size(), "不初始化完整通讯录");
    }

    private void insertUser(String userName, String displayName, String wecomUserid, boolean deleted) {
        SysUserEntity user = new SysUserEntity();
        user.setUserName(userName);
        user.setDisplayName(displayName);
        user.setWecomUserid(wecomUserid);
        user.setPasswordHash("hashed");
        user.setStatus("ACTIVE");
        user.setMustChangePassword(false);
        userMapper.insert(user);
        if (deleted) {
            jdbc.update("UPDATE sys_user SET deleted = 1 WHERE id = ?", user.getId());
        }
    }

    private static WecomDepartmentEntity department(Long id, String name, Long parentId, int sortOrder) {
        WecomDepartmentEntity department = new WecomDepartmentEntity();
        department.setId(id);
        department.setName(name);
        department.setParentId(parentId);
        department.setSortOrder(sortOrder);
        department.setLastSeenAt(LocalDateTime.of(2026, 12, 18, 16, 0));
        return department;
    }

    private static WecomMemberEntity member(String userid, String name, String position, int status, Long mainDepartmentId) {
        WecomMemberEntity member = new WecomMemberEntity();
        member.setWecomUserid(userid);
        member.setName(name);
        member.setPosition(position);
        member.setWecomStatus(status);
        member.setMainDepartmentId(mainDepartmentId);
        member.setActive(true);
        member.setFirstSeenAt(LocalDateTime.of(2026, 12, 18, 16, 0));
        member.setLastSeenAt(LocalDateTime.of(2026, 12, 18, 16, 0));
        return member;
    }
}
