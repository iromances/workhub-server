package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeTestDeployment.Row;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
    void keepsNewerUnknownAndConcurrentAttemptsForTheExactTargetAcrossRequirements() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL";
        var dataSource = new UnpooledDataSource("org.h2.Driver", url, "", "");
        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(IntakeTestDeploymentMapper.class);
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession();
             var statement = session.getConnection().createStatement()) {
            String migration = Files.readString(Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql/"
                    + "V20261117_200000__intake_test_deployment.sql"));
            statement.execute(migration.substring(0, migration.indexOf(';')));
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
