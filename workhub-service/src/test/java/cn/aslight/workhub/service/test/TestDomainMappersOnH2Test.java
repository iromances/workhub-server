package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.test.TestCaseHistoryMapper;
import cn.aslight.workhub.dao.test.TestCaseLinkMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestCaseSeqMapper;
import cn.aslight.workhub.dao.test.TestGenerationTaskMapper;
import cn.aslight.workhub.dao.test.TestModuleMapper;
import cn.aslight.workhub.dao.test.TestPointMapper;
import cn.aslight.workhub.dao.test.TestReviewCommentMapper;
import cn.aslight.workhub.dao.test.TestReviewItemMapper;
import cn.aslight.workhub.dao.test.TestReviewMapper;
import cn.aslight.workhub.dao.test.TestReviewSeqMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.dao.test.TestRoundSeqMapper;
import cn.aslight.workhub.model.test.IdCount;
import cn.aslight.workhub.model.test.NameCount;
import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseFilter;
import cn.aslight.workhub.model.test.TestCaseHistoryEntity;
import cn.aslight.workhub.model.test.TestCaseLinkRow;
import cn.aslight.workhub.model.test.TestGenerationModels;
import cn.aslight.workhub.model.test.TestGenerationTaskEntity;
import cn.aslight.workhub.model.test.TestModuleEntity;
import cn.aslight.workhub.model.test.TestPointEntity;
import cn.aslight.workhub.model.test.TestReviewModels;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-e28a2785：测试领域的 Mapper SQL 在 H2（MySQL 模式）上、按真实迁移建出来的表真跑一遍。
 * 服务层的单测都用 Mockito 替掉了 Mapper，列名写错、动态 SQL 拼接出错这类问题只有真执行才看得出来——
 * 例如文本块会去掉行尾空格，{@code SELECT} 后面不换行就和列名粘成 {@code SELECTid}。
 * 各用例共用一个内存库，断言只用各自建出来的编号，不用全表计数。
 */
class TestDomainMappersOnH2Test {
    private static final String SKILL_MIGRATION = "V20261225_010200__skill_center.sql";
    private static final String SKILL_SEED_MARKER = "-- TESTHUB_SKILL_SEED_BEGIN";
    private static final String GENERATION_MIGRATION = "V20261225_010400__test_ai_generation.sql";
    private static final List<String> MIGRATIONS = List.of(
            "V20261225_010000__test_collaboration_entry.sql",
            "V20261225_010100__test_case_library.sql",
            SKILL_MIGRATION,
            "V20261225_010300__test_rounds.sql",
            GENERATION_MIGRATION);

    private static UnpooledDataSource dataSource;
    private static SqlSessionFactory factory;
    private static int no = 0;

    private SqlSession session;
    private JdbcTemplate jdbc;
    private TestCaseMapper cases;
    private TestCaseLinkMapper links;
    private TestCaseHistoryMapper histories;
    private TestCaseSeqMapper caseSeq;
    private TestModuleMapper modules;
    private TestPointMapper points;
    private TestReviewMapper reviews;
    private TestReviewItemMapper items;
    private TestReviewCommentMapper comments;
    private TestReviewSeqMapper reviewSeq;
    private TestRoundMapper rounds;
    private TestRoundCaseMapper roundCases;
    private TestRoundSeqMapper roundSeq;
    private TestGenerationTaskMapper generations;

    @BeforeAll
    static void createSchema() throws Exception {
        dataSource = new UnpooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:test_domain_mappers;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var configuration = new Configuration(new Environment("h2", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(TestCaseMapper.class, TestCaseLinkMapper.class, TestCaseHistoryMapper.class,
                TestCaseSeqMapper.class, TestModuleMapper.class, TestPointMapper.class, TestReviewMapper.class,
                TestReviewItemMapper.class, TestReviewCommentMapper.class, TestReviewSeqMapper.class, TestRoundMapper.class,
                TestRoundCaseMapper.class, TestRoundSeqMapper.class, TestGenerationTaskMapper.class)) {
            configuration.addMapper(mapper);
        }
        factory = new SqlSessionFactoryBuilder().build(configuration);

        JdbcTemplate schema = new JdbcTemplate(dataSource);
        // 这些表在共享库里早就有，这里只建迁移要用到的骨架
        schema.execute("CREATE TABLE sys_permission (permission_code VARCHAR(128) PRIMARY KEY, permission_name VARCHAR(128),"
                + " permission_type VARCHAR(32), parent_code VARCHAR(128), route_path VARCHAR(255), sort_order INT,"
                + " enabled TINYINT, remark VARCHAR(255))");
        schema.execute("CREATE TABLE sys_role (id BIGINT AUTO_INCREMENT PRIMARY KEY, role_code VARCHAR(64),"
                + " role_name VARCHAR(64), role_type VARCHAR(32), enabled TINYINT, built_in TINYINT, remark VARCHAR(255))");
        schema.execute("CREATE TABLE sys_role_permission (role_id BIGINT, permission_code VARCHAR(128))");
        // 工单表原有的几列；需求、轮次、用例、禅道缺陷号四列由迁移加上
        schema.execute("CREATE TABLE pm_iteration_ticket (id BIGINT AUTO_INCREMENT PRIMARY KEY, ticket_no VARCHAR(32),"
                + " severity VARCHAR(16) DEFAULT 'P1', status VARCHAR(32) DEFAULT 'OPEN', source_type VARCHAR(32) DEFAULT 'MANUAL')");
        schema.execute("CREATE TABLE sys_config_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, config_group VARCHAR(64),"
                + " config_key VARCHAR(64), config_name VARCHAR(128), value_type VARCHAR(16), plain_value VARCHAR(2000),"
                + " enabled INT, remark VARCHAR(500))");
        schema.execute("CREATE TABLE ai_provider_config (id BIGINT AUTO_INCREMENT PRIMARY KEY, enabled INT)");
        schema.execute("CREATE TABLE ai_use_case_config (id BIGINT AUTO_INCREMENT PRIMARY KEY, use_case_code VARCHAR(64),"
                + " use_case_name VARCHAR(128), domain VARCHAR(32), description VARCHAR(500), provider_config_id BIGINT,"
                + " timeout_seconds INT, json_schema_enabled INT, schema_classpath VARCHAR(255), prompt_template TEXT,"
                + " prompt_variables_desc TEXT, prompt_version INT, prompt_checksum VARCHAR(64), enabled INT, remark VARCHAR(500))");
        schema.execute("CREATE ALIAS SHA2 FOR \"" + TestGenerationMigrationTest.class.getName() + ".sha2\"");
        for (String migration : MIGRATIONS) {
            if (SKILL_MIGRATION.equals(migration)) {
                // 技能种子用 MySQL 的用户变量写法（SET @skill_body := …），H2 不认：只执行种子之前的部分，
                // 再手工放进两个被 AI 场景引用的公司技能
                TestMigrationTestSupport.applySql(schema, TestMigrationTestSupport.beforeLine(
                        TestMigrationTestSupport.migrationSql(SKILL_MIGRATION), SKILL_SEED_MARKER));
                for (String code : List.of("requirement-analysis-and-test-points", "test-case-writing")) {
                    schema.update("INSERT INTO pm_skill (skill_code, name, description, scope, owner_key, created_by)"
                            + " VALUES (?, ?, ?, 'COMPANY', '', 'system')", code, code, "什么时候用 " + code);
                }
                continue;
            }
            if (GENERATION_MIGRATION.equals(migration)) {
                // 提示词同样用用户变量写法：换成字面量再执行
                TestMigrationTestSupport.applySql(schema,
                        TestGenerationMigrationTest.inlineTemplates(TestMigrationTestSupport.migrationSql(migration)));
                continue;
            }
            TestMigrationTestSupport.apply(schema, migration);
        }
    }

    @BeforeEach
    void openSession() throws SQLException {
        session = factory.openSession(true);
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(session.getConnection(), true));
        cases = session.getMapper(TestCaseMapper.class);
        links = session.getMapper(TestCaseLinkMapper.class);
        histories = session.getMapper(TestCaseHistoryMapper.class);
        caseSeq = session.getMapper(TestCaseSeqMapper.class);
        modules = session.getMapper(TestModuleMapper.class);
        points = session.getMapper(TestPointMapper.class);
        reviews = session.getMapper(TestReviewMapper.class);
        items = session.getMapper(TestReviewItemMapper.class);
        comments = session.getMapper(TestReviewCommentMapper.class);
        reviewSeq = session.getMapper(TestReviewSeqMapper.class);
        rounds = session.getMapper(TestRoundMapper.class);
        roundCases = session.getMapper(TestRoundCaseMapper.class);
        roundSeq = session.getMapper(TestRoundSeqMapper.class);
        generations = session.getMapper(TestGenerationTaskMapper.class);
    }

    @AfterEach
    void closeSession() {
        session.close();
    }

    @Test
    void caseQueriesFilterByOwnershipIntakeStatusAndKeepVersions() {
        TestCaseEntity line = insert(testCase("BL000001", "", 0L, "业务线级登录", "P0", "FUNCTION", null));
        TestCaseEntity system = insert(testCase("BL000001", "saps", 0L, "系统级退款", "P1", "API", "testhub:generated-case:2"));
        TestCaseEntity module = insert(testCase("BL000001", "saps", 31L, "对账单导出", "P2", "FUNCTION", null));
        TestCaseEntity imported = insert(testCase("BL000001", "saps", 0L, "导入的对账单", "P1", "FUNCTION", "testhub:generated-case:1"));
        // 主键回填后实体上的编号就是库里的
        assertEquals(line.getId(), cases.findById(line.getId()).getId());

        assertEquals(List.of(imported.getId(), module.getId(), system.getId(), line.getId()),
                ids(cases.findPage(filter(null, null, false, null, null, null, null, null)), TestCaseEntity::getId), "新的在前");
        assertEquals(List.of(imported.getId(), module.getId(), system.getId()),
                ids(cases.findPage(filter("saps", null, false, null, null, null, null, null)), TestCaseEntity::getId), "按系统筛，含挂在模块下的");
        assertEquals(List.of(imported.getId(), system.getId()),
                ids(cases.findPage(filter("saps", null, true, null, null, null, null, null)), TestCaseEntity::getId), "只要直接挂在系统下的");
        assertEquals(List.of(line.getId()),
                ids(cases.findPage(filter(null, null, true, null, null, null, null, null)), TestCaseEntity::getId), "业务线级：系统名是空串");
        assertEquals(List.of(module.getId()),
                ids(cases.findPage(filter(null, List.of(31L), false, null, null, null, null, null)), TestCaseEntity::getId), "按模块");

        link(line, 303L, "NEW");
        link(module, 303L, "NEW");
        link(system, 304L, "REUSE");
        assertEquals(List.of(module.getId(), line.getId()),
                ids(cases.findPage(filter(null, null, false, 303L, null, null, null, null)), TestCaseEntity::getId), "挂在这个需求上的");

        assertEquals(1, cases.updateStatus(system.getId(), "REVIEWED", "tester", 0L));
        assertEquals(0, cases.updateStatus(system.getId(), TestCaseEntity.DRAFT, "tester", 0L), "版本号对不上，一个字不改");
        assertEquals(1, cases.updateStatus(imported.getId(), "REVIEWED", "tester", 0L));
        assertEquals(List.of(imported.getId(), system.getId()),
                ids(cases.findPage(filter(null, null, false, null, "REVIEWED", null, null, null)), TestCaseEntity::getId));
        assertEquals(2, cases.findPage(filter(null, null, false, null, null, "P1", null, null)).size());
        assertEquals(List.of(system.getId()),
                ids(cases.findPage(filter(null, null, false, null, null, null, "API", null)), TestCaseEntity::getId));
        assertEquals(List.of(imported.getId(), module.getId()),
                ids(cases.findPage(filter(null, null, false, null, null, null, null, "对账")), TestCaseEntity::getId), "按标题模糊匹配");
        assertEquals(2, cases.count(filter(null, null, false, null, null, null, null, "对账")));

        assertEquals(Set.of(line.getId(), module.getId()),
                new HashSet<>(ids(cases.findByIds(List.of(line.getId(), module.getId(), 999L)), TestCaseEntity::getId)));
        assertEquals(List.of("testhub:generated-case:1"),
                cases.findOrigins(List.of("testhub:generated-case:1", "testhub:generated-case:9")), "只在库里的来源编号");
        TestCaseEntity loaded = cases.findById(line.getId());
        assertEquals("[]", loaded.getStepsJson());
        assertEquals(0L, loaded.getVersion());
        assertEquals(List.of(line.getId(), module.getId()), ids(cases.findByIntakeId(303L), TestCaseEntity::getId), "按挂接顺序");

        assertTrue(counts(cases.countActiveByModuleIds(List.of(0L, 31L))).get(31L) >= 1L);
        assertTrue(counts(cases.countRegressionByModuleIds(List.of(0L))).getOrDefault(0L, 0L) >= 3L, "回归集只算 P0、P1");
        assertEquals(2L, cases.countActiveAtSystemLevel("BL000001", "saps"), "直接挂在系统下的在用用例");
        assertEquals(1L, cases.countActiveAtSystemLevel("BL000001", ""), "业务线级：系统名是空串");
        assertEquals(List.of("saps"), cases.findSystemNames("BL000001"), "系统名为空串的是业务线级，不算系统");
        Map<String, Long> leaf = nameCounts(cases.countActiveAtLeafLevel("BL000001"));
        assertEquals(2L, leaf.get("saps"));
        assertEquals(1L, leaf.get(""));

        loaded.setTitle("业务线级登录-改");
        loaded.setUpdatedBy("tester");
        assertEquals(1, cases.update(loaded));
        assertEquals(0, cases.update(loaded), "同一个版本只能改一次");
        TestCaseEntity after = cases.findById(line.getId());
        assertEquals("业务线级登录-改", after.getTitle());
        assertEquals(1L, after.getVersion());
        assertEquals("tester", after.getUpdatedBy());
        assertEquals(1, cases.updateStatusBatch(List.of(line.getId(), system.getId(), 999L), "REVIEWED", "tester"), "已经是目标状态的不动");

        // 挂接
        assertEquals(List.of(303L), links.findByCaseId(line.getId()).stream().map(TestCaseLinkRow::getIntakeId).toList());
        assertEquals("REUSE", links.find(system.getId(), 304L).getLinkType());
        assertNull(links.find(line.getId(), 304L));
        assertEquals(Set.of(line.getId(), module.getId()), new HashSet<>(links.findLinkedCaseIds(303L,
                List.of(line.getId(), system.getId(), module.getId(), 999L))));
        assertEquals(1, links.updateLinkType(system.getId(), 304L, "NEW"));
        assertEquals("NEW", links.find(system.getId(), 304L).getLinkType());
        assertEquals(1, links.delete(system.getId(), 304L));
        assertEquals(0, links.delete(system.getId(), 304L));

        // 修改记录和取号
        assertEquals(1, histories.insert(history(line.getId(), "CREATE", "新建")));
        assertEquals(1, histories.insert(history(line.getId(), "UPDATE", "改标题")));
        assertEquals(List.of("改标题", "新建"), histories.findByCaseId(line.getId(), 10).stream()
                .map(TestCaseHistoryEntity::getChangeSummary).toList(), "新的在前");
        assertEquals(List.of("改标题"), histories.findByCaseId(line.getId(), 1).stream()
                .map(TestCaseHistoryEntity::getChangeSummary).toList());
        assertEquals(1, caseSeq.insertSeq("202612"));
        assertEquals(0, caseSeq.lockSeq("202612"));
        assertEquals(1, caseSeq.updateSeq("202612", 7));
        caseSeq.insertSeq("202612");
        assertEquals(7, caseSeq.lockSeq("202612"), "已经取过号的月份不会被重置");
    }

    @Test
    void moduleQueriesKeepPathsDepthsAndSiblingUniqueness() {
        TestModuleEntity root = module("BL000002", "saps", 0L, "账单", "/", 1);
        TestModuleEntity child = module("BL000002", "saps", root.getId(), "对账单", "/" + root.getId() + "/", 2);
        TestModuleEntity sameName = module("BL000002", "saps", 0L, "对账单", "/", 1);
        TestModuleEntity otherSystem = module("BL000002", "xxt", 0L, "对账单", "/", 1);

        assertEquals(4, modules.findByBusinessLineCode("BL000002").size());
        assertEquals(3, modules.findByOwner("BL000002", "saps").size());
        assertEquals("对账单", modules.findById(child.getId()).getModuleName());
        assertEquals(List.of(sameName.getId()),
                ids(modules.findEnabledSiblingsByName("BL000002", "saps", 0L, "对账单"), TestModuleEntity::getId));
        assertEquals(1, modules.updateStatus(sameName.getId(), TestModuleEntity.DISABLED, 0L));
        assertEquals(List.of(), modules.findEnabledSiblingsByName("BL000002", "saps", 0L, "对账单"), "停用的不算重名");

        assertEquals(child.getId(),
                modules.findEnabledByNameInSystems("BL000002", List.of("saps", "xxt"), "对账单").getId(), "层级深的优先");
        assertEquals(otherSystem.getId(), modules.findEnabledByNameInSystems("BL000002", List.of("xxt"), "对账单").getId());
        assertNull(modules.findEnabledByNameInSystems("BL000002", List.of("nope"), "对账单"));

        assertEquals(List.of(child.getId()),
                ids(modules.findDescendants("BL000002", "saps", "/" + root.getId() + "/"), TestModuleEntity::getId));
        assertEquals(1, modules.countEnabledChildren(root.getId()));
        assertEquals(0, modules.countEnabledChildren(child.getId()));
        assertEquals(List.of("saps", "xxt"), modules.findSystemNames("BL000002"));

        assertEquals(1, modules.rename(child.getId(), "对账明细", 5, 0L));
        assertEquals(0, modules.rename(child.getId(), "再改", 5, 0L), "版本号对不上");
        assertEquals("对账明细", modules.findById(child.getId()).getModuleName());
        assertNull(modules.findEnabledByNameInSystems("BL000002", List.of("saps"), "对账单"), "改了名的找不到，停用的也找不到");

        // 把另一个顶层模块挪到 root 下，再把 root 的下级整体换前缀
        TestModuleEntity invoice = module("BL000002", "saps", 0L, "开票", "/", 1);
        assertEquals(1, modules.move(invoice.getId(), root.getId(), "/" + root.getId() + "/", 2, 0L));
        TestModuleEntity moved = modules.findById(invoice.getId());
        assertEquals(root.getId(), moved.getParentId());
        assertEquals("/" + root.getId() + "/", moved.getPath());
        assertEquals(2, moved.getDepth());
        assertEquals(2, modules.shiftDescendants("BL000002", "saps", "/" + root.getId() + "/", "/9/", 1));
        TestModuleEntity shifted = modules.findById(child.getId());
        assertEquals("/9/", shifted.getPath());
        assertEquals(3, shifted.getDepth());
    }

    @Test
    void testPointQueriesCountCoverageAndOnlyTouchTheirOwnIntake() {
        TestPointEntity covered = point(303L, "已覆盖", TestPointEntity.CONFIRMED, 901L, 1);
        TestPointEntity open = point(303L, "已确认没写用例", TestPointEntity.CONFIRMED, null, 2);
        TestPointEntity pending = point(303L, "待确认", TestPointEntity.PENDING, null, 3);
        point(304L, "别的需求的", TestPointEntity.PENDING, null, 1);

        assertEquals(List.of(covered.getId(), open.getId(), pending.getId()),
                ids(points.findByIntakeId(303L), TestPointEntity::getId), "按排序号");
        assertEquals(3, points.maxSortOrder(303L));
        assertEquals(0, points.maxSortOrder(999L));
        Map<String, Long> byStatus = statusCounts(points.countByStatus(303L));
        assertEquals(2L, byStatus.get(TestPointEntity.CONFIRMED));
        assertEquals(1L, byStatus.get(TestPointEntity.PENDING));
        assertEquals(1L, points.countCovered(303L), "覆盖率分子：已确认且有用例");

        assertEquals(1, points.updateStatus(pending.getId(), 303L, TestPointEntity.IGNORED));
        assertEquals(0, points.updateStatus(pending.getId(), 304L, TestPointEntity.PENDING), "不能改别的需求的测试点");
        assertEquals(1, points.updateCaseId(open.getId(), 303L, 902L));
        assertEquals(2L, points.countCovered(303L));
        assertEquals(TestPointEntity.IGNORED, points.findById(pending.getId()).getStatus());
    }

    @Test
    void reviewQueriesCountConclusionsAndCloseOnce() {
        TestReviewModels.Review review = review("登录相关用例评审");
        TestReviewModels.Item aliceCase1 = item(review.getId(), 901L, "alice");
        TestReviewModels.Item bobCase1 = item(review.getId(), 901L, "bob");
        TestReviewModels.Item aliceCase2 = item(review.getId(), 902L, "alice");

        assertEquals(review.getReviewNo(), reviews.findById(review.getId()).getReviewNo());
        assertEquals(1, reviews.findPage(null, TestReviewModels.OPEN, 10, 0).stream()
                .filter(row -> review.getId().equals(row.getId())).count());
        assertEquals(1, reviews.findPage("用例评审", null, 10, 0).stream().filter(row -> review.getId().equals(row.getId())).count());
        assertEquals(0, reviews.findPage("登录", TestReviewModels.CLOSED, 10, 0).size());
        assertEquals(0, reviews.findPage("不存在的评审", null, 10, 0).size());
        assertEquals(1, reviews.count("登录相关", TestReviewModels.OPEN));
        assertEquals(0, reviews.count("登录相关", TestReviewModels.CLOSED));

        assertEquals(3, items.findByReviewId(review.getId()).size());
        assertEquals(aliceCase1.getId(), items.find(review.getId(), 901L, "alice").getId());
        assertNull(items.find(review.getId(), 901L, "carol"));
        assertEquals(2L, counts(items.countCasesByReview(List.of(review.getId()))).get(review.getId()), "同一用例多人评只算一条");
        assertNull(counts(items.countConcludedCasesByReview(List.of(review.getId()))).get(review.getId()), "都还没给完结论");
        assertEquals(1, items.conclude(aliceCase1.getId(), TestReviewModels.PASS, "可以", LocalDateTime.now()));
        assertEquals(1, items.conclude(bobCase1.getId(), TestReviewModels.PASS, null, LocalDateTime.now()));
        assertEquals(1L, counts(items.countConcludedCasesByReview(List.of(review.getId()))).get(review.getId()), "第一条两个人都给了结论算一条；第二条还没人给，不算");
        assertEquals(1, items.conclude(aliceCase2.getId(), TestReviewModels.REJECT, "预期不明确", LocalDateTime.now()));
        assertEquals(2L, counts(items.countConcludedCasesByReview(List.of(review.getId()))).get(review.getId()));
        assertEquals(TestReviewModels.REJECT, items.find(review.getId(), 902L, "alice").getConclusion());
        assertEquals("预期不明确", items.find(review.getId(), 902L, "alice").getComment());

        TestReviewModels.Comment comment = comment(review.getId(), 902L, "alice", "预期结果要写成可观察的现象");
        assertEquals(1, comments.insert(comment));
        assertEquals(List.of(comment.getId()), comments.findByReviewId(review.getId()).stream()
                .map(TestReviewModels.Comment::getId).toList());

        assertEquals(1, reviews.close(review.getId(), "tester", LocalDateTime.now()));
        assertEquals(0, reviews.close(review.getId(), "tester", LocalDateTime.now()), "只能结束一次");
        assertEquals(TestReviewModels.CLOSED, reviews.findById(review.getId()).getStatus());
        assertEquals("tester", reviews.findById(review.getId()).getClosedBy());

        assertEquals(1, reviewSeq.insertSeq("202612"));
        assertEquals(0, reviewSeq.lockSeq("202612"));
        assertEquals(1, reviewSeq.updateSeq("202612", 3));
        assertEquals(3, reviewSeq.lockSeq("202612"));
    }

    @Test
    void roundQueriesGuardEveryWriteWithAVersionOrAState() {
        TestRoundEntity first = round(303L, 1, "第一轮");
        TestRoundEntity second = round(303L, 2, "第二轮");
        round(304L, 1, "别的需求的第一轮");

        assertEquals(List.of(second.getId(), first.getId()), ids(rounds.findByIntakeId(303L), TestRoundEntity::getId), "新的在前");
        assertEquals(second.getId(), rounds.findLatest(303L).getId());
        assertEquals(2, rounds.findMaxSeqNo(303L));
        assertEquals(0, rounds.findMaxSeqNo(999L));
        assertEquals(first.getId(), rounds.findByRoundNo(first.getRoundNo()).getId());

        TestRoundCaseEntity passed = roundCase(first.getId(), 901L);
        TestRoundCaseEntity failed = roundCase(first.getId(), 902L);
        roundCase(second.getId(), 903L);
        TestRoundCaseEntity unreported = roundCase(second.getId(), 904L);

        assertEquals(1, roundCases.updateResult(passed.getId(), "PASS", "符合预期", "tester", 0L));
        assertEquals(0, roundCases.updateResult(passed.getId(), "FAIL", "改主意", "tester", 0L), "人工记结果带版本号");
        assertEquals(0, roundCases.reportByAgent(passed.getId(), "FAIL", "x", "run-0", "agent"), "人工已经记过结果的，员工回写不了");
        assertEquals(1, roundCases.updateAssignee(failed.getId(), "alice", 0L));
        assertEquals(List.of(902L), roundCases.findCaseIdsNotPassed(303L, 1), "第一轮里不是通过的用例");
        assertEquals(1, roundCases.reportByAgent(failed.getId(), "FAIL", "报 500", "run-1", "agent"));
        assertEquals(0, roundCases.reportByAgent(failed.getId(), "PASS", "再回写一次", "run-1", "agent"), "一条用例一轮只回写一次");
        assertEquals("alice", roundCases.findById(failed.getId()).getAssigneeUserName());
        assertEquals("AGENT", roundCases.findById(failed.getId()).getResultSource());
        assertEquals("run-1", roundCases.findById(failed.getId()).getAgentRunId());

        Map<String, Long> byResult = statusCounts(roundCases.countByResult(first.getId()));
        assertEquals(1L, byResult.get("PASS"));
        assertEquals(1L, byResult.get("FAIL"));
        assertEquals(2, roundCases.countByRoundId(second.getId()));
        assertNotNull(roundCases.find(second.getId(), 903L));
        assertNull(roundCases.find(second.getId(), 999L));

        assertEquals(2, roundCases.markUnreportedError(second.getId(), "run-1", "员工结束了但没回写"));
        assertEquals(0, roundCases.markUnreportedError(second.getId(), "run-1", "重跑"), "只认还没出结果的");
        assertEquals("ERROR", roundCases.findById(unreported.getId()).getResult());
        assertEquals("员工结束了但没回写", roundCases.findById(unreported.getId()).getAiReason());
        assertEquals(1, roundCases.setTicket(failed.getId(), 77L));
        assertEquals(0, roundCases.setTicket(failed.getId(), 78L), "一条轮次用例只能提一张缺陷");

        assertEquals(1, rounds.updateSwitch(first.getId(), true, 0L));
        assertEquals(0, rounds.updateSwitch(first.getId(), false, 0L), "开关也带版本号");
        assertEquals(1, rounds.recordWaiver(first.getId(), "上线紧急，先放行", "boss"));
        assertEquals("上线紧急，先放行", rounds.findById(first.getId()).getWaiverReason());
        assertEquals("boss", rounds.findById(first.getId()).getWaivedBy());
        assertEquals(1, rounds.close(first.getId(), "{\"roundNo\":\"x\"}", "tester", 2L));
        assertEquals(0, rounds.close(first.getId(), "{}", "tester", 3L), "关闭后不能再关");
        assertEquals("CLOSED", rounds.findById(first.getId()).getStatus());
        assertEquals("{\"roundNo\":\"x\"}", rounds.findById(first.getId()).getReportJson());

        assertEquals(1, rounds.startExecution(second.getId(), "agent", "run-1", "[11]", 0L));
        assertEquals(0, rounds.startExecution(second.getId(), "agent", "run-2", "[]", 0L), "同一轮不能同时启动两次");
        TestRoundEntity running = rounds.findByExecuteRunId("run-1");
        assertEquals(second.getId(), running.getId());
        assertEquals("RUNNING", running.getExecuteStatus());
        assertEquals("[11]", running.getSkillIdsJson());
        assertTrue(ids(rounds.findExecuting(), TestRoundEntity::getId).contains(second.getId()));
        assertEquals(1, rounds.finishExecution(second.getId(), "COMPLETED", "回写 0 条，没回写 2 条"));
        assertEquals(0, rounds.finishExecution(second.getId(), "FAILED", "重跑"), "收口只认还在执行中的");
        assertEquals(1, rounds.updateExecutionSummary(second.getId(), "回写 0 条，没回写 2 条"));
        assertEquals("回写 0 条，没回写 2 条", rounds.findById(second.getId()).getExecuteSummary());

        // 门禁用的工单查询：只认这个需求、来源是测试缺陷、P0/P1、没关闭的
        long blocking = ticket("T-BLOCK-1", "P0", "OPEN", "TEST_BUG", 303L, first.getId());
        ticket("T-LOW", "P2", "OPEN", "TEST_BUG", 303L, null);
        ticket("T-CLOSED", "P1", "CLOSED", "TEST_BUG", 303L, null);
        ticket("T-DEV", "P0", "OPEN", "DEV", 303L, null);
        ticket("T-OTHER", "P1", "OPEN", "TEST_BUG", 304L, null);
        List<TestRoundModels.TicketRef> blockingTickets = rounds.findBlockingTickets(303L);
        assertEquals(1, blockingTickets.size(), "低优先级、已关闭、不是测试缺陷、别的需求的都不算");
        assertEquals(blocking, blockingTickets.get(0).getId());
        assertEquals("T-BLOCK-1", blockingTickets.get(0).getTicketNo());
        assertEquals(List.of(blocking), rounds.findTicketsOfRound(first.getId()).stream()
                .map(TestRoundModels.TicketRef::getId).toList());

        assertEquals(1, roundSeq.insertSeq("202612"));
        assertEquals(0, roundSeq.lockSeq("202612"));
        assertEquals(1, roundSeq.updateSeq("202612", 5));
        assertEquals(5, roundSeq.lockSeq("202612"));
    }

    @Test
    void generationTaskQueriesOnlyMoveForwardThroughTheirStates() {
        TestGenerationTaskEntity points = generation(403L, "TEST_POINT", TestGenerationModels.PENDING);
        TestGenerationTaskEntity cases = generation(403L, "TEST_CASE", TestGenerationModels.PENDING);
        TestGenerationTaskEntity running = generation(403L, "TEST_POINT", TestGenerationModels.RUNNING);

        assertEquals(running.getId(), generations.findLatest(403L, "TEST_POINT").getId(), "最近的在前");
        assertEquals(cases.getId(), generations.findOpen(403L, "TEST_CASE").getId(), "进行中的才算是未结束");
        assertEquals(1, generations.start(points.getId()));
        assertEquals(0, generations.start(points.getId()), "只能从排队中启动一次");
        assertEquals("RUNNING", generations.findById(points.getId()).getStatus());
        assertEquals(1, generations.recordSkills(points.getId(), "[11,12]"));
        assertEquals("[11,12]", generations.findById(points.getId()).getSkillIdsJson());
        assertEquals(1, generations.succeed(points.getId(), "{\"testPoints\":[]}"));
        assertEquals(0, generations.succeed(points.getId(), "{\"testPoints\":[{\"title\":\"再来\"}]}"), "成功后不能再改结果");
        assertEquals(0, generations.fail(points.getId(), "晚了"));
        assertEquals(1, generations.fail(running.getId(), "模型服务不可用"));
        assertEquals("模型服务不可用", generations.findById(running.getId()).getErrorMessage());
        assertNull(generations.findOpen(403L, "TEST_POINT"), "结束的不再算未结束");

        assertEquals(1, generations.confirm(points.getId(), 2, "tester"));
        assertEquals(0, generations.confirm(points.getId(), 1, "tester"), "只能确认一次");
        assertEquals(2, generations.findById(points.getId()).getConfirmedCount());
        assertEquals("tester", generations.findById(points.getId()).getConfirmedBy());
        assertEquals(0, generations.confirm(cases.getId(), 1, "tester"), "没生成成功的不能确认");
    }

    // ---- 造数据 ----

    private static String nextNo() {
        return String.format("%06d", ++no);
    }

    private static TestCaseEntity testCase(String line, String system, Long moduleId, String title, String priority,
                                           String type, String origin) {
        TestCaseEntity entity = new TestCaseEntity();
        entity.setCaseNo("TCH" + nextNo());
        entity.setBusinessLineCode(line);
        entity.setSystemName(system);
        entity.setModuleId(moduleId);
        entity.setTitle(title);
        entity.setStepsJson("[]");
        entity.setPriority(priority);
        entity.setCaseType(type);
        entity.setStatus(TestCaseEntity.DRAFT);
        entity.setSource(TestCaseEntity.SOURCE_MANUAL);
        entity.setOrigin(origin);
        entity.setOwnerUserName("tester");
        entity.setCreatedBy("tester");
        return entity;
    }

    private TestCaseEntity insert(TestCaseEntity entity) {
        assertEquals(1, cases.insert(entity));
        assertNotNull(entity.getId(), "自增主键回填");
        return entity;
    }

    private static TestCaseFilter filter(String systemName, List<Long> moduleIds, boolean leafLevel, Long intakeId,
                                         String status, String priority, String caseType, String keyword) {
        return TestCaseFilter.of("BL000001", systemName, moduleIds, leafLevel, intakeId, status, priority, caseType, keyword, 1, 50);
    }

    private void link(TestCaseEntity entity, Long intakeId, String linkType) {
        TestCaseLinkRow row = new TestCaseLinkRow();
        row.setCaseId(entity.getId());
        row.setIntakeId(intakeId);
        row.setLinkType(linkType);
        row.setCreatedBy("tester");
        assertEquals(1, links.insert(row));
    }

    private static TestCaseHistoryEntity history(Long caseId, String actionType, String summary) {
        TestCaseHistoryEntity entity = new TestCaseHistoryEntity();
        entity.setCaseId(caseId);
        entity.setActionType(actionType);
        entity.setChangeSummary(summary);
        entity.setOperatorUserName("tester");
        return entity;
    }

    private TestModuleEntity module(String line, String system, Long parentId, String name, String path, int depth) {
        TestModuleEntity entity = new TestModuleEntity();
        entity.setBusinessLineCode(line);
        entity.setSystemName(system);
        entity.setParentId(parentId);
        entity.setModuleName(name);
        entity.setPath(path);
        entity.setDepth(depth);
        // 服务里插入前会算好排序号（同级启用模块的个数）；列不允许为空
        entity.setSortOrder(0);
        entity.setStatus(TestModuleEntity.ENABLED);
        entity.setCreatedBy("tester");
        assertEquals(1, modules.insert(entity));
        assertNotNull(entity.getId());
        return entity;
    }

    private TestPointEntity point(Long intakeId, String title, String status, Long caseId, int sortOrder) {
        TestPointEntity entity = new TestPointEntity();
        entity.setIntakeId(intakeId);
        entity.setTitle(title);
        entity.setStatus(status);
        entity.setCaseId(caseId);
        entity.setSortOrder(sortOrder);
        entity.setSceneType(TestPointEntity.SCENE_NORMAL);
        entity.setRiskLevel(TestPointEntity.RISK_LOW);
        entity.setSource(TestPointEntity.SOURCE_MANUAL);
        entity.setCreatedBy("tester");
        assertEquals(1, points.insert(entity));
        assertNotNull(entity.getId());
        return entity;
    }

    private TestReviewModels.Review review(String title) {
        TestReviewModels.Review review = new TestReviewModels.Review();
        review.setReviewNo("TRH" + nextNo());
        review.setTitle(title);
        review.setStatus(TestReviewModels.OPEN);
        review.setReviewersJson("[\"alice\",\"bob\"]");
        review.setCreatedBy("tester");
        assertEquals(1, reviews.insert(review));
        assertNotNull(review.getId());
        return review;
    }

    private TestReviewModels.Item item(Long reviewId, Long caseId, String reviewer) {
        TestReviewModels.Item item = new TestReviewModels.Item();
        item.setReviewId(reviewId);
        item.setCaseId(caseId);
        item.setReviewerUserName(reviewer);
        assertEquals(1, items.insert(item));
        return item;
    }

    private static TestReviewModels.Comment comment(Long reviewId, Long caseId, String author, String content) {
        TestReviewModels.Comment comment = new TestReviewModels.Comment();
        comment.setReviewId(reviewId);
        comment.setCaseId(caseId);
        comment.setAuthorUserName(author);
        comment.setContent(content);
        return comment;
    }

    private TestRoundEntity round(Long intakeId, int seqNo, String title) {
        TestRoundEntity entity = new TestRoundEntity();
        entity.setRoundNo("TRH" + nextNo());
        entity.setIntakeId(intakeId);
        entity.setSeqNo(seqNo);
        entity.setTitle(title);
        entity.setRoundType("FUNCTION");
        entity.setStatus("OPEN");
        entity.setAutoExecuteEnabled(false);
        entity.setCreatedBy("tester");
        assertEquals(1, rounds.insert(entity));
        assertNotNull(entity.getId());
        return entity;
    }

    private TestRoundCaseEntity roundCase(Long roundId, Long caseId) {
        TestRoundCaseEntity entity = new TestRoundCaseEntity();
        entity.setRoundId(roundId);
        entity.setCaseId(caseId);
        entity.setIntakeId(303L);
        entity.setCreatedBy("tester");
        assertEquals(1, roundCases.insert(entity));
        assertNotNull(entity.getId());
        return entity;
    }

    private long ticket(String ticketNo, String severity, String status, String sourceType, Long intakeId, Long roundId) {
        if (roundId == null) {
            jdbc.update("INSERT INTO pm_iteration_ticket (ticket_no, severity, status, source_type, intake_id) VALUES (?, ?, ?, ?, ?)",
                    ticketNo, severity, status, sourceType, intakeId);
        } else {
            jdbc.update("INSERT INTO pm_iteration_ticket (ticket_no, severity, status, source_type, intake_id, test_round_id)"
                    + " VALUES (?, ?, ?, ?, ?, ?)", ticketNo, severity, status, sourceType, intakeId, roundId);
        }
        return jdbc.queryForObject("SELECT id FROM pm_iteration_ticket WHERE ticket_no = ?", Long.class, ticketNo);
    }

    private TestGenerationTaskEntity generation(Long intakeId, String type, String status) {
        TestGenerationTaskEntity entity = new TestGenerationTaskEntity();
        entity.setIntakeId(intakeId);
        entity.setTaskType(type);
        entity.setStatus(status);
        entity.setInputJson("{\"testPointIds\":[],\"skillIds\":[]}");
        entity.setCreatedBy("tester");
        assertEquals(1, generations.insert(entity));
        assertNotNull(entity.getId());
        return entity;
    }

    private static <T> List<Long> ids(List<T> rows, Function<T, Long> id) {
        return rows.stream().map(id).toList();
    }

    private static Map<Long, Long> counts(List<IdCount> rows) {
        return rows.stream().collect(Collectors.toMap(IdCount::getId, IdCount::getTotal, (a, b) -> a));
    }

    private static Map<String, Long> statusCounts(List<StatusCount> rows) {
        return rows.stream().collect(Collectors.toMap(StatusCount::getStatus, StatusCount::getTotal, (a, b) -> a));
    }

    private static Map<String, Long> nameCounts(List<NameCount> rows) {
        return rows.stream().collect(Collectors.toMap(NameCount::getName, NameCount::getTotal, (a, b) -> a));
    }
}
