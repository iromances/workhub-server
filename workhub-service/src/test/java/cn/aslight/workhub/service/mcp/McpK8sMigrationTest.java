package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpK8sClusterMapper;
import cn.aslight.workhub.dao.mcp.McpK8sTargetMapper;
import cn.aslight.workhub.model.mcp.McpK8sClusterEntity;
import cn.aslight.workhub.model.mcp.McpK8sTargetEntity;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 在 H2 MySQL 模式执行生产迁移，验证 K8s 只读目标的三张表结构、唯一约束，以及 Mapper SQL 兼容性。
 */
class McpK8sMigrationTest {

    private static final String MIGRATION = "V20261225_160000__workhub_k8s_readonly_targets.sql";

    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private SqlSessionFactory factory;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000";
        keepAlive = DriverManager.getConnection(url);
        var source = new org.h2.jdbcx.JdbcDataSource();
        source.setURL(url);
        jdbc = new JdbcTemplate(source);
        runMigration();
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(McpK8sClusterMapper.class);
        configuration.addMapper(McpK8sTargetMapper.class);
        configuration.setEnvironment(new org.apache.ibatis.mapping.Environment("test",
                new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), source));
        factory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    private void runMigration() throws Exception {
        ScriptUtils.executeSqlScript(keepAlive,
                new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/" + MIGRATION));
    }

    @Test
    void migrationCreatesEmptyTablesWithUniqueNamesAndKeys() {
        for (String table : List.of("mcp_k8s_cluster", "mcp_k8s_target", "mcp_k8s_target_business_line")) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table);
        }
        jdbc.update("INSERT INTO mcp_k8s_cluster (name, api_base_url, token_encrypted) VALUES ('测试集群', 'https://a', 't')");
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO mcp_k8s_cluster (name, api_base_url, token_encrypted) VALUES ('测试集群', 'https://b', 't')"));
        jdbc.update("INSERT INTO mcp_k8s_target (target_key, cluster_id, name, environment_code, namespace) "
                + "VALUES ('bl000005-test-k8s-test-ol', 1, '目标', 'TEST', 'test-ol')");
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO mcp_k8s_target (target_key, cluster_id, name, environment_code, namespace) "
                        + "VALUES ('bl000005-test-k8s-test-ol', 1, '另一个', 'TEST', 'test-ol')"));
        jdbc.update("INSERT INTO mcp_k8s_target_business_line (target_id, business_line_code) VALUES (1, 'BL000005')");
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO mcp_k8s_target_business_line (target_id, business_line_code) VALUES (1, 'BL000005')"));
    }

    @Test
    void mapperSqlWorksAgainstMigratedSchema() {
        try (SqlSession session = factory.openSession(true)) {
            var clusterMapper = session.getMapper(McpK8sClusterMapper.class);
            var targetMapper = session.getMapper(McpK8sTargetMapper.class);

            McpK8sClusterEntity cluster = new McpK8sClusterEntity();
            cluster.setName("测试集群");
            cluster.setApiBaseUrl("https://rancher.example.com/k8s/clusters/c-1");
            cluster.setCaCertPem("-----BEGIN CERTIFICATE-----");
            cluster.setTokenEncrypted("mcp:v1:abc");
            cluster.setEnabled(true);
            clusterMapper.insert(cluster);
            assertNotNull(cluster.getId());
            McpK8sClusterEntity loadedCluster = clusterMapper.findById(cluster.getId());
            assertEquals("测试集群", loadedCluster.getName());
            assertEquals("mcp:v1:abc", loadedCluster.getTokenEncrypted());
            assertEquals("测试集群", clusterMapper.findByName("测试集群").getName());
            assertNull(clusterMapper.findByName("不存在"));

            McpK8sTargetEntity target = new McpK8sTargetEntity();
            target.setTargetKey("bl000005-test-k8s-test-ol");
            target.setClusterId(cluster.getId());
            target.setName("目标");
            target.setEnvironmentCode("TEST");
            target.setNamespace("test-ol");
            target.setWorkloadsJson("[\"ol-gateway\"]");
            target.setProfilesJson("[{\"key\":\"diagnostic\",\"maxLines\":200,\"timeoutSeconds\":10,\"maxBytes\":65536,\"maxEvents\":50}]");
            target.setEnabled(true);
            targetMapper.insert(target);
            assertNotNull(target.getId());
            targetMapper.insertBusinessLineBinding(target.getId(), "BL000005");
            targetMapper.insertBusinessLineBinding(target.getId(), "BL000008");

            McpK8sTargetEntity loaded = targetMapper.findById(target.getId());
            assertEquals(cluster.getId(), loaded.getClusterId());
            assertEquals("[\"ol-gateway\"]", loaded.getWorkloadsJson());
            assertEquals(List.of("BL000005", "BL000008"), targetMapper.findBusinessLineCodes(target.getId()));
            assertEquals(target.getId(), targetMapper.findByTargetKey("bl000005-test-k8s-test-ol").getId());
            assertEquals(1, targetMapper.countByTargetKey("bl000005-test-k8s-test-ol"));
            assertEquals(1, clusterMapper.countTargets(cluster.getId()));

            assertEquals(1, targetMapper.findAll(null, null, true).size());
            assertEquals(1, targetMapper.findAll("BL000008", null, true).size());
            assertEquals(1, targetMapper.findAll(null, "TEST", true).size());
            assertEquals(0, targetMapper.findAll("BL000007", null, true).size());
            assertEquals(0, targetMapper.findAll(null, "sit", true).size());

            // 停用后不再出现在启用列表，但仍能按 id 读到
            loaded.setEnabled(false);
            assertEquals(1, targetMapper.update(loaded));
            assertEquals(0, targetMapper.findAll(null, null, true).size());
            assertEquals(1, targetMapper.findAll(null, null, false).size());

            assertEquals(2, targetMapper.deleteBusinessLineBindings(target.getId()));
            assertEquals(1, targetMapper.deleteById(target.getId()));
            assertEquals(0, clusterMapper.countTargets(cluster.getId()));
            assertEquals(1, clusterMapper.deleteById(cluster.getId()));
        }
    }
}
