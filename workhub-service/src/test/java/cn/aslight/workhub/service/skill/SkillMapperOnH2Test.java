package cn.aslight.workhub.service.skill;

import cn.aslight.workhub.dao.skill.SkillMapper;
import cn.aslight.workhub.dao.skill.SkillRefMapper;
import cn.aslight.workhub.dao.skill.SkillVersionMapper;
import cn.aslight.workhub.model.skill.SkillEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.service.test.TestMigrationTestSupport;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-e28a2785 T-12：技能的 Mapper SQL 在 H2（MySQL 模式）上真跑一遍——可见范围、停用过滤、带版本号的更新。
 * 其余测试用 Mockito 替掉了 Mapper，SQL 本身对不对只能靠这里。
 */
class SkillMapperOnH2Test {
    private static final String MIGRATION = "V20261225_010200__skill_center.sql";
    private static final String SEED_MARKER = "-- TESTHUB_SKILL_SEED_BEGIN";
    private static SqlSessionFactory factory;

    private SqlSession session;
    private SkillMapper skills;
    private SkillVersionMapper versions;
    private SkillRefMapper refs;

    @BeforeAll
    static void createSchema() throws Exception {
        var dataSource = new UnpooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:skill_mapper;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var configuration = new Configuration(new Environment("h2", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(SkillMapper.class);
        configuration.addMapper(SkillVersionMapper.class);
        configuration.addMapper(SkillRefMapper.class);
        factory = new SqlSessionFactoryBuilder().build(configuration);
        String sql = TestMigrationTestSupport.migrationSql(MIGRATION);
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            // 迁移里还要登记权限码，先把三张系统表的骨架搭出来
            statement.execute("CREATE TABLE sys_permission (permission_code VARCHAR(128) PRIMARY KEY, permission_name VARCHAR(128), permission_type VARCHAR(32), parent_code VARCHAR(128), route_path VARCHAR(255), sort_order INT, enabled TINYINT, remark VARCHAR(255))");
            statement.execute("CREATE TABLE sys_role (id BIGINT AUTO_INCREMENT PRIMARY KEY, role_code VARCHAR(64), role_name VARCHAR(64), role_type VARCHAR(32), enabled TINYINT, built_in TINYINT, remark VARCHAR(255))");
            statement.execute("CREATE TABLE sys_role_permission (role_id BIGINT, permission_code VARCHAR(128))");
            for (String part : TestMigrationTestSupport.statements(TestMigrationTestSupport.beforeLine(sql, SEED_MARKER))) statement.execute(part);
        }
    }

    @BeforeEach
    void openSession() throws java.sql.SQLException {
        session = factory.openSession(true);
        // 三个用例共用一个内存库，每个用例从空表开始
        try (var statement = session.getConnection().createStatement()) {
            statement.execute("DELETE FROM pm_skill_ref");
            statement.execute("DELETE FROM pm_skill_version");
            statement.execute("DELETE FROM pm_skill");
        }
        skills = session.getMapper(SkillMapper.class);
        versions = session.getMapper(SkillVersionMapper.class);
        refs = session.getMapper(SkillRefMapper.class);
    }

    @AfterEach
    void closeSession() {
        session.close();
    }

    @Test
    void listShowsCompanySkillsAndOnlyMyOwnPrivateSkills() {
        insertSkill("COMPANY", "", "testing-expert");
        Long mine = insertSkill("PERSONAL", "tester", "my-notes");
        Long foreign = insertSkill("PERSONAL", "other", "secret-notes");
        insertSkill("COMPANY", "", "test-case-writing");

        // 不传归属：公司技能 + 这个人的私人技能
        assertEquals(3, skills.count(null, "tester", null, null));
        assertEquals(3, skills.count(null, "other", null, null));
        assertEquals(List.of(mine), ids(skills.findPage("PERSONAL", "tester", null, null, 10, 0)));
        assertEquals(List.of(foreign), ids(skills.findPage("PERSONAL", "other", null, null, 10, 0)));
        assertEquals(2, skills.count("COMPANY", "tester", null, null), "公司技能和谁在查无关");
        // 关键字只在自己看得到的范围里找
        assertEquals(1, skills.count(null, "tester", "notes", null));
        assertEquals(List.of(mine), ids(skills.findPage(null, "tester", "notes", null, 10, 0)));

        assertEquals(1, skills.updateStatus(mine, "DISABLED", 0L));
        assertEquals(0, skills.count(null, "tester", "notes", "ENABLED"), "停用的按状态筛掉");
        assertEquals(1, skills.count(null, "tester", "notes", "DISABLED"));
    }

    @Test
    void enabledSkillsOfASceneOrAgentExcludeDisabledOnes() {
        Long kept = insertSkill("COMPANY", "", "testing-expert");
        Long disabled = insertSkill("COMPANY", "", "test-case-writing");
        refs.insert(ref(kept, "AI_SCENE", "intake.test-case.generate"));
        refs.insert(ref(disabled, "AI_SCENE", "intake.test-case.generate"));
        refs.insert(ref(kept, "AGENT", "agent-1"));

        assertEquals(List.of(kept, disabled), ids(skills.findEnabledByRef("AI_SCENE", "intake.test-case.generate")));
        assertEquals(1, skills.updateStatus(disabled, "DISABLED", 0L));

        assertEquals(List.of(kept), ids(skills.findEnabledByRef("AI_SCENE", "intake.test-case.generate")), "停用的技能解析不到");
        assertEquals(List.of(kept), ids(skills.findEnabledByIds(List.of(kept, disabled))));
        assertEquals(List.of(kept), ids(skills.findEnabledByRef("AGENT", "agent-1")));
        assertEquals(List.of(), skills.findEnabledByRef("AGENT", "nobody"));
    }

    @Test
    void updatesCarryTheVersionAndPublishingMovesTheSkillToCompany() {
        Long id = insertSkill("PERSONAL", "tester", "my-notes");
        SkillModels.Version body = new SkillModels.Version();
        body.setSkillId(id);
        body.setVersionNo(1);
        body.setBodyMd("# 正文");
        body.setBodyHash("abc");
        body.setCreatedBy("tester");
        versions.insert(body);

        assertEquals(0, skills.updateWithCurrentVersion(id, "新名字", "新说明", body.getId(), 2, 5L), "版本号对不上，一个字不改");
        assertEquals(1, skills.updateWithCurrentVersion(id, "新名字", "新说明", body.getId(), 2, 0L));

        SkillEntity reloaded = skills.findById(id);
        assertEquals("新名字", reloaded.getName());
        assertEquals(body.getId(), reloaded.getCurrentVersionId());
        assertEquals(2, reloaded.getCurrentVersionNo());
        assertEquals(1L, reloaded.getVersion());
        assertEquals(1, versions.findBySkillId(id).size());
        assertEquals("# 正文", versions.find(id, 1).getBodyMd());
        assertNotNull(skills.findPersonalByCode("tester", "my-notes"));
        assertNull(skills.findCompanyByCode("my-notes"));

        assertEquals(1, skills.publish(id, 1L));
        assertEquals("", skills.findById(id).getOwnerKey(), "公司技能的归属是空串");
        assertNotNull(skills.findCompanyByCode("my-notes"));
        assertNull(skills.findPersonalByCode("tester", "my-notes"));
        assertEquals(List.of("my-notes"), skills.findTakenCodes("COMPANY", "", List.of("my-notes", "free-code")));
        assertEquals(List.of(), skills.findTakenCodes("PERSONAL", "tester", List.of("my-notes")));
    }

    private Long insertSkill(String scope, String owner, String code) {
        SkillEntity skill = new SkillEntity();
        skill.setSkillCode(code);
        skill.setName("技能 " + code);
        skill.setDescription("什么时候用 " + code);
        skill.setScope(scope);
        skill.setOwnerKey(owner);
        skill.setStatus(SkillEntity.ENABLED);
        skill.setCurrentVersionNo(1);
        skill.setSource(SkillEntity.SOURCE_MANUAL);
        skill.setCreatedBy(owner.isBlank() ? "author" : owner);
        skills.insert(skill);
        return skill.getId();
    }

    private static SkillModels.Ref ref(Long skillId, String refType, String refKey) {
        SkillModels.Ref ref = new SkillModels.Ref();
        ref.setSkillId(skillId);
        ref.setRefType(refType);
        ref.setRefKey(refKey);
        ref.setCreatedBy("tester");
        return ref;
    }

    private static List<Long> ids(List<SkillEntity> rows) {
        return rows.stream().map(SkillEntity::getId).toList();
    }
}
