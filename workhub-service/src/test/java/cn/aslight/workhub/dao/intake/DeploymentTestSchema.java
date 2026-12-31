package cn.aslight.workhub.dao.intake;

import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** 以正式迁移建立隔离的提测用例库。 */
public final class DeploymentTestSchema {
    private DeploymentTestSchema() {}

    public static SqlSessionFactory deploymentDatabase() {
        var dataSource = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "", "");
        var configuration = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(IntakeTestDeploymentMapper.class);
        return new SqlSessionFactoryBuilder().build(configuration);
    }

    private static final Path SCHEMA = Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql");

    public static String deploymentMigration() throws Exception {
        String ddl = Files.readString(SCHEMA.resolve("V20261117_200000__intake_test_deployment.sql"));
        return ddl.substring(0, ddl.indexOf(';'));
    }

    public static String inputMigration() throws Exception {
        return Files.readString(SCHEMA.resolve("V20261230_092100__intake_test_input_confirmation.sql"))
                + Files.readString(SCHEMA.resolve("V20261231_194000__intake_multi_release.sql"));
    }
}
