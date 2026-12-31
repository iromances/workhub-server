package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeTestDeployment.Row;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static cn.aslight.workhub.dao.intake.DeploymentTestSchema.*;
import static org.junit.jupiter.api.Assertions.*;

/** 用真实提测表和 Mapper 验证范围与顺序。H2 中仅补齐本查询所需的 MySQL JSON 函数。 */
public class IntakeTestDeploymentMapperTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static String extract(String document, String path) {
        return JSON.readTree(document).at(path.substring(1).replace('.', '/')).toString();
    }

    public static String unquote(String value) {
        return JSON.readTree(value).asText();
    }

    @Test
    void oneClaimSurvivesConcurrentPollersAndOldRowsNeverAcquirePermission() throws Exception {
        var factory = deploymentDatabase();
        try (var session = factory.openSession(true); var statement = session.getConnection().createStatement()) {
            statement.execute(deploymentMigration());
            statement.execute("""
                    INSERT INTO pm_intake_test_deployment(id,intake_id,active_key,plan_json,status,queue_id,build_number,requested_by)
                    VALUES('old',1,'x:before','{}','RUNNING',1,2,'dev')
                    """);
            statement.execute(inputMigration());
            var db = session.getMapper(IntakeTestDeploymentMapper.class);
            assertNull(db.inputConfirmation("old"));
            assertEquals(0, db.decideInput(db.find("old"), "Release", "SENDING", "CLAIMED"));
            var running = new Row("new", 2L, "x:test", "{}", "RUNNING", 12L, 34L,
                    "http://localhost/job/test/34/", null, "running", "dev", null, null);
            try (var transaction = factory.openSession(false)) {
                var tx = transaction.getMapper(IntakeTestDeploymentMapper.class);
                tx.insert(running);
                tx.armInput("new");
                transaction.rollback();
            }
            assertNull(db.find("new"));
            assertNull(db.inputConfirmation("new"));
            db.insert(running);
            db.armInput("new");
            assertEquals(0, db.decideInput(running, "Release", "SENDING", "CLAIMED"));
            db.claim("new");
            assertEquals(1, db.update(running));
            Row otherBuild = new Row("new", 2L, "x:test", "{}", "RUNNING", 12L, 35L,
                    null, null, null, "dev", null, null);
            assertEquals(0, db.decideInput(otherBuild, "Release", "SENDING", "CLAIMED"));
            var ready = new CyclicBarrier(2);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.Callable<Integer> task = () -> {
                    try (var worker = factory.openSession(true)) {
                        ready.await(5, TimeUnit.SECONDS);
                        return worker.getMapper(IntakeTestDeploymentMapper.class)
                                .decideInput(running, "Release", "SENDING", "CLAIMED");
                    }
                };
                var a = pool.submit(task);
                var b = pool.submit(task);
                assertEquals(1, a.get(8, TimeUnit.SECONDS) + b.get(8, TimeUnit.SECONDS));
            }
            assertEquals("SENDING", db.inputConfirmation("new").state());
            assertEquals(0, db.decideInput(running, "Release", "SENDING", "CLAIMED"));
            assertEquals(0, db.finishInput("new", "Other", "ACCEPTED", "ACCEPTED"));
            assertEquals(1, db.finishInput("new", "Release", "UNCERTAIN", "UNCERTAIN"));
            assertEquals(0, db.decideInput(running, "Release", "SENDING", "CLAIMED"));
            assertEquals(1, db.inputContinued("new"));
            assertEquals("UNCERTAIN", db.inputConfirmation("new").reasonCode());
            assertEquals(0, db.finishInput("new", "Release", "ACCEPTED", "ACCEPTED"));
            Row done = new Row("new", 2L, null, "{}", "SUCCESS", 12L, 34L,
                    running.buildUrl(), "abc", "done", "dev", null, null);
            assertEquals(1, db.update(done));
            assertEquals(0, db.update(running));
            assertEquals("SUCCESS", db.find("new").status());
            assertNull(db.find("new").activeKey());

            // 另一台实例先观察到节点消失，迟到的 POST 回执仍应补齐原因且不得再次取得资格。
            var second = new Row("second", 2L, "x:test", "{}", "RUNNING", 13L, 35L,
                    "http://localhost/job/test/35/", null, "running", "dev", null, null);
            db.insert(second);
            db.armInput("second");
            db.claim("second");
            db.update(second);
            assertEquals(1, db.decideInput(second, "Other", "SENDING", "CLAIMED"));
            assertEquals(1, db.inputContinued("second"));
            assertEquals(1, db.finishInput("second", "Other", "ACCEPTED", "ACCEPTED"));
            assertEquals("CONTINUED", db.inputConfirmation("second").state());
            assertEquals("ACCEPTED", db.inputConfirmation("second").reasonCode());
            assertEquals(0, db.decideInput(second, "Other", "SENDING", "CLAIMED"));
        }
    }

    @Test
    void keepsNewerUnknownAndConcurrentAttemptsForTheExactTargetAcrossRequirements() throws Exception {
        try (var session = deploymentDatabase().openSession();
             var statement = session.getConnection().createStatement()) {
            statement.execute(deploymentMigration());
            statement.execute(inputMigration());
            String name = IntakeTestDeploymentMapperTest.class.getName();
            statement.execute("CREATE ALIAS JSON_EXTRACT FOR '" + name + ".extract'");
            statement.execute("CREATE ALIAS JSON_UNQUOTE FOR '" + name + ".unquote'");
            statement.execute("""
                    INSERT INTO pm_intake_test_deployment(id, intake_id, plan_json, status, requested_by, created_at)
                    VALUES
                    ('1',1,'{"binding":{"businessLineCode":"L","environmentCode":"TEST","projectPath":"g/p","deployTarget":"east"}}','SUCCESS','u','2026-01-01'),
                    ('2',1,'{"binding":{"businessLineCode":"L","environmentCode":"TEST","projectPath":"g/p","deployTarget":"east"}}','SUCCESS','u','2026-01-02'),
                    ('3',2,'{"binding":{"businessLineCode":"L","environmentCode":"TEST","projectPath":"g/p","deployTarget":"east"}}','UNKNOWN','u','2026-01-03'),
                    ('4',3,'{"binding":{"businessLineCode":"L","environmentCode":"TEST","projectPath":"g/p","deployTarget":"west"}}','SUCCESS','u','2026-01-04'),
                    ('5',4,'{"binding":{"businessLineCode":"L","environmentCode":"TEST","projectPath":"g/s/p","deployTarget":"east"}}','SUCCESS','u','2026-01-04'),
                    ('6',5,'{"binding":{"businessLineCode":"L","environmentCode":"SIT","projectPath":"g/p","deployTarget":"east"}}','SUCCESS','u','2026-01-04'),
                    ('7',6,'{"binding":{"businessLineCode":"X","environmentCode":"TEST","projectPath":"g/p","deployTarget":"east"}}','SUCCESS','u','2026-01-04')
                    """);
            statement.executeUpdate("UPDATE pm_intake_test_deployment SET updated_at=created_at");
            var mapper = session.getMapper(IntakeTestDeploymentMapper.class);
            var rows = mapper.latestForTarget("L", "TEST", "g/p", "east");
            assertEquals(List.of("3", "2"), rows.stream().map(Row::id).toList());
            assertEquals("UNKNOWN", rows.getFirst().status());

            // 最早提交的任务在后两次结束后才完成，不能按创建时间把它排除掉。
            statement.executeUpdate("UPDATE pm_intake_test_deployment SET updated_at='2026-01-05' WHERE id='1'");
            session.clearCache();
            var reordered = mapper.latestForTarget("L", "TEST", "g/p", "east");
            assertEquals(List.of("1", "3"), reordered.stream().map(Row::id).toList());

            statement.executeUpdate("UPDATE pm_intake_test_deployment SET active_key='other:job',status='RUNNING',updated_at=created_at WHERE id='1'");
            session.clearCache();
            assertEquals("1", mapper.latestForTarget("L", "TEST", "g/p", "east").getFirst().id());
        }
    }
}
