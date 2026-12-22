package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget;
import cn.aslight.workhub.mcp.db.AgentDatabaseQuery;
import cn.aslight.workhub.mcp.security.AgentSensitiveFields;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** 在 H2 MySQL 模式运行交付脚本中的原始 SELECT，验证第一手 JDBC 结果。MySQL 专有的定义者授权需另行验收。 */
class PremiumMaskedViewsTest {
    @Test
    void materializedValuesAreValidatedInsideEachViewWithoutFetchingClearCipherOrDigest() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var admin = DriverManager.getConnection(url, "sa", "");
             var ddl = admin.createStatement()) {
            for (String schema : new String[]{"agent_safe", "scf_self_order", "scf_self_payment", "scf_self_saps"}) {
                ddl.execute("CREATE SCHEMA " + schema);
            }
            ddl.execute("""
                    CREATE TABLE scf_self_order.application_customer(
                      application_no VARCHAR, name_masked VARCHAR, mobile_masked VARCHAR, id_card_no_masked VARCHAR,
                      company_contact_masked VARCHAR, company_contact_mobile_masked VARCHAR,
                      company_legal_name_masked VARCHAR, company_legal_cert_no_masked VARCHAR, company_legal_mobile_masked VARCHAR)
                    """);
            ddl.execute("""
                    INSERT INTO scf_self_order.application_customer VALUES
                    ('A1','张*','138****5678','110101********1234','王**','139****4321','李**','110101********543X','137****7890'),
                    ('A2','张三','13812345678','110101199001011234','张三','x','李四','invalid','')
                    """);
            ddl.execute("""
                    CREATE TABLE scf_self_payment.card_binding(
                      serial_no VARCHAR, acct_name_masked VARCHAR, phone_masked VARCHAR, id_no_masked VARCHAR, card_no_masked VARCHAR)
                    """);
            ddl.execute("""
                    INSERT INTO scf_self_payment.card_binding VALUES
                    ('B1','刘**','138****5678','110101********1234','622202******8888'),
                    ('B2','刘三','13812345678','110101199001011234','6222021234568888')
                    """);
            ddl.execute("""
                    CREATE TABLE scf_self_saps.customer_order(
                      order_no VARCHAR, trans_amount DECIMAL(12,2), order_time TIMESTAMP, customer_name_masked VARCHAR)
                    """);
            ddl.execute("""
                    INSERT INTO scf_self_saps.customer_order VALUES
                    ('C1',12.34,NULL,'周**'), ('C2',12.34,NULL,'周三')
                    """);
            ddl.execute("""
                    CREATE TABLE scf_self_order.contract_process_record(
                      contract_process_id BIGINT, step VARCHAR, deal_status VARCHAR, req_json VARCHAR, resp_json VARCHAR)
                    """);
            ddl.execute("""
                    INSERT INTO scf_self_order.contract_process_record VALUES
                    (1,'callback','SUCCESS','{"mobile":"13812345678","token":"TEST_ONLY"}','{"remark":"张三"}'),
                    (2,'张三','13812345678',NULL,'')
                    """);
            var script = Files.readString(Path.of("..", "docs", "研发规范", "数字员工数据库脱敏", "scf-views-v1.sql"));
            var views = script.replaceAll("(?m)^--.*$", "")
                    .replace("CREATE DEFINER = 'wh_mask_definer'@'localhost' SQL SECURITY DEFINER VIEW", "CREATE VIEW")
                    .strip().split(";");
            assertEquals(4, views.length);
            for (String sql : views) ddl.execute(sql);
            ddl.execute("CREATE USER wh_agent_reader PASSWORD 'synthetic'");
            for (String view : new String[]{"v_application_customer_v1", "v_card_binding_v1", "v_customer_order_v1",
                    "v_contract_process_record_v1"}) {
                ddl.execute("GRANT SELECT ON agent_safe." + view + " TO wh_agent_reader");
            }
            try (var reader = DriverManager.getConnection(url, "wh_agent_reader", "synthetic");
                 var statement = reader.createStatement()) {
                assertThrows(SQLException.class, () -> statement.executeQuery("SELECT * FROM scf_self_payment.card_binding"));
                verify(statement, "v_application_customer_v1", "A1", "张**", "138****5678", "110***********1234",
                        "王**", "139****4321", "李**", "110***********543X", "137****7890");
                verify(statement, "v_card_binding_v1", "B1", "刘**", "138****5678", "110***********1234", "************8888");
                verify(statement, "v_customer_order_v1", "C1", "12.34", null, "周**");
                assertThrows(SQLException.class, () -> statement.executeQuery("SELECT req_json FROM scf_self_order.contract_process_record"));
                verify(statement, "v_contract_process_record_v1", "1", "callback", "SUCCESS", "1", "1");
            }
            verifyDocumentedBinding(url);
        }
    }

    private void verifyDocumentedBinding(String url) throws Exception {
        var guide = Files.readString(Path.of("..", "docs", "研发规范", "数字员工数据库脱敏", "README.md"));
        String yaml = guide.split("```yaml")[1].split("```")[0];
        var properties = new YamlPropertiesFactoryBean();
        properties.setResources(new ByteArrayResource(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var settings = new Binder(new MapConfigurationPropertySource(properties.getObject()))
                .bind("workhub.mcp.agent-database", AgentDatabaseSettings.class).get();
        var source = settings.getSources().getFirst();
        var policy = source.policy();
        var view = policy.view("v_card_binding_v1");
        assertEquals(List.of("serial_no"), view.orderBy());
        assertEquals(List.of("serial_no"), view.filters());
        var profile = new DatabaseTarget.DatabaseProfile("readonly", 5, 5, 65536);
        var target = new DatabaseTarget(source.targetKey(), source.businessLineCode(), List.of(source.businessLineCode()),
                source.environmentCode(), "fixture", "payment", List.of(), "isolated.invalid", 3306, policy.schema(),
                source.username(), "synthetic", null, List.of(profile));
        try (var reader = DriverManager.getConnection(url, source.username(), "synthetic");
             var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(anyString(), eq(source.username()), eq("synthetic"))).thenReturn(reader);
            var mapper = new ObjectMapper();
            var query = new AgentDatabaseQuery(mapper, mock(McpAuditLogger.class));
            var sql = "select " + String.join(",", view.columns()) + " from v_card_binding_v1 where serial_no='B1'";
            var result = mapper.readTree(query.execute(target, profile, policy, sql, List.of(), "fixture", () -> {}));
            assertEquals("DATABASE_VIEW", result.at("/masking/stage").asText());
            var row = result.at("/result/rows/0");
            assertEquals("B1", row.path("serial_no").asText());
            assertEquals("刘**", row.path("acct_name_masked").asText());
            assertEquals("138****5678", row.path("phone_masked").asText());
            assertEquals("110***********1234", row.path("id_no_masked").asText());
            assertEquals("************8888", row.path("card_no_masked").asText());
        }
    }

    private void verify(Statement statement, String view, String... values) throws SQLException {
        try (var result = statement.executeQuery("SELECT * FROM agent_safe." + view + " ORDER BY 1")) {
            assertTrue(result.next());
            var meta = result.getMetaData();
            assertEquals(values.length, meta.getColumnCount());
            for (int i = 1; i <= values.length; i++) {
                assertTrue(AgentSensitiveFields.permittedProjection(meta.getColumnName(i)), meta.getColumnName(i));
                assertEquals(values[i - 1], result.getString(i));
            }
            assertTrue(result.next());
            for (int i = 1; i <= values.length; i++) {
                if (meta.getColumnName(i).endsWith("_masked")) assertNull(result.getObject(i));
            }
            if (view.equals("v_contract_process_record_v1")) {
                assertEquals("OTHER", result.getString("step"));
                assertEquals("OTHER", result.getString("deal_status"));
                assertEquals(0, result.getInt("request_present"));
                assertEquals(0, result.getInt("response_present"));
            }
            assertFalse(result.next());
        }
    }
}
