package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpGovernanceMapper;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.db.AgentViewPolicy;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentChatProgress;
import cn.aslight.workhub.service.agent.AgentMcpAuthentication;
import cn.aslight.workhub.service.agent.AgentRunStore;
import cn.aslight.workhub.service.agent.AgentToolContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 通过两版 HTTP MCP 协议和真实 JDBC 结果集验证。只把连接工厂替换为隔离的 MySQL 模式 H2。 */
class AgentDatabaseGatewayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TURN = "synthetic-turn";
    private static final String MODERN = "2026-07-28";
    private static final String QUERY = "run_readonly_query";
    private static final McpCallerContext EMPLOYEE = McpCallerContext.employee("run", "agent");
    private static final String ENV = "WORKHUB_AGENT_DB_TEST";
    private final AgentMcpAuthentication auth = mock(AgentMcpAuthentication.class);
    private final AgentRunStore runs = mock(AgentRunStore.class);
    private final AgentAccessService access = mock(AgentAccessService.class);
    private final McpGovernanceConfigService rules = mock(McpGovernanceConfigService.class);
    private final McpResourceService resources = mock(McpResourceService.class);
    private final AgentDatabaseSettings settings = new AgentDatabaseSettings();
    private final MockEnvironment environment = new MockEnvironment().withProperty(ENV, "test-only");
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final McpRuntimeService runtime = new McpRuntimeService(resources, null, null);
    private final JdbcDataSource db = new JdbcDataSource();
    private final List<String> usernames = new ArrayList<>();
    private Connection admin;
    private MockedStatic<DriverManager> driver;
    @TempDir Path directory;

    @BeforeEach
    void start() throws Exception {
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        admin = db.getConnection("sa", "");
        try (var ddl = admin.createStatement()) {
            ddl.execute("create schema agent_safe");
            ddl.execute("create schema business_demo");
            ddl.execute("""
                    create table business_demo.event_record(
                    event_id bigint, mobile varchar(32), mobile_masked varchar(32), remark varchar(100), payload varchar(500),
                    name_cipher varchar(80), bankcard_digest varchar(80), status varchar(30), amount int)
                    """);
            ddl.execute("""
                    insert into business_demo.event_record values
                    (10001, '13812345678', '138****5678', '张三来电，身份证件待确认',
                     '{"code":"TIMEOUT","items":[{"agentMobile":13812345678,"name":"张三","token":"TEST_TOKEN"}]}',
                     'TEST_CIPHER','TEST_DIGEST','OK',121),
                    (10002, '13912345678', '13912345678', '未知备注', '{"name":"李四"}',
                     'TEST_CIPHER','TEST_DIGEST','OK',121)
                    """);
            ddl.execute("""
                    create view agent_safe.v_event as select event_id,
                    case when mobile_masked regexp '^1[3-9][0-9][*]{4}[0-9]{4}$'
                    then mobile_masked else '***' end as mobile_masked,
                    case when status='OK' then 'OK' else 'OTHER' end as status, amount
                    from business_demo.event_record
                    """);
            ddl.execute("create user view_reader password 'test-only'");
            ddl.execute("grant select on agent_safe.v_event to view_reader");
            ddl.execute("create user regular_reader password 'test-only'");
            ddl.execute("grant select on business_demo.event_record to regular_reader");
        }
        driver = mockStatic(DriverManager.class);
        driver.when(() -> DriverManager.getConnection(anyString(), anyString(), anyString())).thenAnswer(call -> {
            String username = call.getArgument(1);
            usernames.add(username);
            return db.getConnection(username, call.getArgument(2));
        });
        var run = mock(AgentRunEntity.class);
        when(run.id()).thenReturn("run");
        when(run.agentId()).thenReturn("agent");
        when(auth.requireActive(EMPLOYEE, TURN)).thenReturn(run);
        when(runs.toolContext("run")).thenReturn(new AgentToolContext("run", "agent", "operator", null,
                new AgentRunSpec("test", List.of(new AgentScope("BL000001", "TEST")))));
        when(rules.employeeMaskPatterns()).thenReturn(List.of("SYNTHETIC-SECRET"));
        runtime.setAgentDatabases(new AgentDatabaseGateway(auth, runs, access, settings, environment, rules,
                new McpAuditLogger(JSON, directory.resolve("audit.jsonl"))));
        request.setParameter("turn", TURN);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        as(EMPLOYEE);
        catalog(false, 100, 65536);
    }

    @AfterEach
    void close() throws Exception {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
        if (driver != null) driver.close();
        if (admin != null) admin.close();
    }

    private void as(McpCallerContext caller) {
        var user = UsernamePasswordAuthenticationToken.authenticated(caller.userName(), null, List.of());
        user.setDetails(caller);
        SecurityContextHolder.getContext().setAuthentication(user);
    }

    private void catalog(boolean tagged, int rows, int bytes) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("key", "premium");
        target.put("name", "premium");
        target.put("businessLineCode", "BL000001");
        target.put("environmentCode", "TEST");
        target.put("featureTags", tagged ? List.of("agent-masked-view") : List.of());
        target.put("host", "isolated.invalid");
        target.put("port", 3306);
        target.put("schema", "business_demo");
        target.put("username", "regular_reader");
        target.put("password", "test-only");
        target.put("profiles", List.of(Map.of("key", "readonly", "maxRows", rows, "queryTimeoutSeconds", 5, "maxResultBytes", bytes)));
        when(resources.catalog()).thenReturn(new McpCatalogResponse(
                List.of(Map.of("code", "BL000001", "name", "保费分期", "enabled", true)),
                List.of(Map.of("code", "TEST", "name", "测试", "enabled", true)),
                List.of(target), List.of(), Map.of(), Map.of()));
    }

    private AgentDatabaseSettings.Source source(String username, String env) {
        var view = new AgentViewPolicy.View("v_event", List.of("event_id", "mobile_masked", "status", "amount"),
                List.of("event_id", "status"), List.of("event_id"));
        return new AgentDatabaseSettings.Source("premium", "BL000001", "TEST", username, env,
                new AgentViewPolicy("agent_safe", "20261223-v1", List.of(view)));
    }

    private void enableViews() {
        settings.setSources(List.of(source("view_reader", ENV)));
        catalog(true, 100, 65536);
    }

    private JsonNode call(String tool, Map<String, Object> args, boolean modern) throws Exception {
        var body = JSON.createObjectNode().put("id", 1).put("jsonrpc", "2.0").put("method", "tools/call");
        var params = body.putObject("params").put("name", tool);
        params.set("arguments", JSON.valueToTree(args));
        if (modern) params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion", MODERN)
                .putObject("io.modelcontextprotocol/clientCapabilities");
        var response = runtime.handleHttp(body.toString(), modern ? MODERN : "2025-11-25", "tools/call", tool);
        assertEquals(200, response.status(), response.body());
        JsonNode result = JSON.readTree(response.body()).get("result");
        assertNotNull(result, response.body());
        assertEquals(modern, result.has("resultType"));
        return result;
    }

    private JsonNode query(String sql, boolean modern) throws Exception {
        return call(QUERY, Map.of("targetKey", "premium", "profileKey", "readonly", "sql", sql,
                "forceMask", false, "stage", "APPLICATION"), modern);
    }

    private JsonNode result(JsonNode message) throws Exception {
        assertFalse(message.path("isError").asBoolean(), message.toString());
        return JSON.readTree(message.at("/content/0/text").asText());
    }

    private void failed(JsonNode message, String code) {
        assertTrue(message.path("isError").asBoolean(), message.toString());
        assertTrue(message.at("/content/0/text").asText().startsWith(code), message.toString());
        noSensitiveValues(message.toString());
    }

    private static void noSensitiveValues(String text) {
        for (String marker : List.of("13812345678", "13912345678", "张三", "李四", "TEST_TOKEN", "TEST_CIPHER",
                "TEST_DIGEST", "test-only", "SYNTHETIC-SECRET", TURN, "ERROR_RAW", "isolated.invalid")) {
            assertFalse(text.contains(marker), marker);
        }
    }

    @Test
    void applicationLayerDeliversOnlySanitizedRowsOnBothProtocols() throws Exception {
        for (boolean modern : List.of(false, true)) {
            var envelope = query("""
                    select mobile as contact, remark as value_text, payload, name_cipher as a, bankcard_digest as b,
                    'SYNTHETIC-SECRET' as extra, '13812345678', amount from business_demo.event_record
                    where event_id=10001 and mobile='13812345678'
                    """, modern);
            noSensitiveValues(envelope.toString());
            var body = result(envelope);
            assertEquals("APPLICATION", body.at("/masking/stage").asText());
            var row = body.at("/result/rows/0");
            assertEquals("138****5678", row.path("contact").asText());
            assertEquals("[已隐藏]", row.path("value_text").asText());
            assertEquals("******", row.path("a").asText());
            assertEquals("******", row.path("b").asText());
            assertEquals("[已隐藏]", row.path("extra").asText());
            assertEquals(121, row.path("amount").asInt());
            assertEquals("TIMEOUT", JSON.readTree(row.path("payload").asText()).path("code").asText());
            assertEquals("138****5678", JSON.readTree(row.path("payload").asText()).at("/items/0/agentMobile").asText());
        }
        assertEquals(List.of("regular_reader", "regular_reader"), usernames);
        noSensitiveValues(Files.readString(directory.resolve("audit.jsonl")));
    }

    @Test
    void unknownDynamicEncryptionFieldsFailClosedEvenWhenAliased() throws Exception {
        try (var ddl = admin.createStatement()) {
            ddl.execute("alter table business_demo.event_record add local_field varchar(40)");
            ddl.execute("alter table business_demo.event_record add local_field_cipher varchar(40)");
            ddl.execute("update business_demo.event_record set local_field='张三',local_field_cipher='TEST_CIPHER'");
        }
        var answer = result(query("select local_field as value1, local_field_cipher as value2, status "
                + "from business_demo.event_record", true));
        noSensitiveValues(answer.toString());
        assertEquals("[已隐藏]", answer.at("/result/rows/0/value1").asText());
        assertEquals("******", answer.at("/result/rows/0/value2").asText());
        assertEquals("OK", answer.at("/result/rows/0/status").asText());
    }

    @Test
    void restrictedReaderSeesOnlyViewEvenBeforeJavaMaskingAndRuntimeUsesThatConnection() throws Exception {
        enableViews();
        try (var connection = db.getConnection("view_reader", "test-only");
             var stmt = connection.createStatement()) {
            assertThrows(SQLException.class, () -> stmt.executeQuery("select mobile from business_demo.event_record"));
            try (var raw = stmt.executeQuery("select * from agent_safe.v_event order by event_id")) {
                assertEquals(4, raw.getMetaData().getColumnCount());
                assertTrue(raw.next());
                assertEquals("138****5678", raw.getString("mobile_masked"));
                assertTrue(raw.next());
                assertEquals("***", raw.getString("mobile_masked"));
            }
        }
        var body = result(query("select event_id,mobile_masked,status,amount from agent_safe.v_event where event_id=10001", true));
        assertEquals("DATABASE_VIEW", body.at("/masking/stage").asText());
        assertEquals("138****5678", body.at("/result/rows/0/mobile_masked").asText());
        assertEquals("OK", body.at("/result/rows/0/status").asText());
        assertEquals(2, result(query("select count(*) from v_event where status='OK'", false)).at("/result/rows/0/total").intValue());
        failed(query("select mobile from business_demo.event_record", true), "QUERY_NOT_ALLOWED");
        failed(query("select remark from v_event", false), "QUERY_NOT_ALLOWED");
        assertEquals(List.of("view_reader", "view_reader"), usernames);
        noSensitiveValues(Files.readString(directory.resolve("audit.jsonl")));
    }

    @Test
    void aMisfilledViewColumnIsRemovedByTheGeneratedStatementBeforeJavaCanSeeIt() throws Exception {
        enableViews();
        try (var ddl = admin.createStatement()) {
            ddl.execute("drop view agent_safe.v_event");
            ddl.execute("create view agent_safe.v_event as select event_id, mobile_masked, status, amount "
                    + "from business_demo.event_record");
            ddl.execute("grant select on agent_safe.v_event to view_reader");
        }
        var reply = result(query("select event_id,mobile_masked from v_event order by event_id", true));
        assertEquals("138****5678", reply.at("/result/rows/0/mobile_masked").asText());
        // 第二行的展示列实际是未打码手机号。只有 SQL 已将其变为 NULL 才能通过，Java 打码会得到字符串。
        assertTrue(reply.at("/result/rows/1/mobile_masked").isNull(), reply.toString());
        assertEquals(List.of("view_reader"), usernames);
        noSensitiveValues(reply.toString());
    }

    @Test
    void discoveryAndDictionaryNeverShowOrdinaryTablesOrConnectionDetailsForProtectedTarget() throws Exception {
        as(McpCallerContext.internalService());
        request.removeParameter("turn");
        assertEquals("business_demo", result(call("list_mcp_targets", Map.of(), false)).at("/databaseTargets/0/schema").asText());
        as(EMPLOYEE);
        request.setParameter("turn", TURN);
        enableViews();
        for (String tool : List.of("list_mcp_targets", "get_business_line_context")) {
            var response = result(call(tool, Map.of("businessLine", "BL000001"), true));
            noSensitiveValues(response.toString());
            assertEquals("agent_safe", response.at("/databaseTargets/0/schema").asText());
            assertEquals("DATABASE_VIEW", response.at("/databaseTargets/0/maskingStage").asText());
        }
        var dictionary = result(call("describe_business_schema", Map.of("businessLine", "BL000001",
                "environmentCode", "TEST", "tables", "agent_safe.v_event"), false));
        assertEquals("v_event", dictionary.at("/tables/0/name").asText());
        assertFalse(dictionary.toString().contains("business_demo"));
        assertTrue(dictionary.at("/tables/0/columns/0/filterable").asBoolean());
        failed(call("describe_business_schema", Map.of("businessLine", "BL000001",
                "environmentCode", "TEST", "tables", "business_demo.event_record"), true), "QUERY_NOT_ALLOWED");
        assertTrue(usernames.isEmpty());
        settings.setSources(List.of());
        assertTrue(result(call("list_mcp_targets", Map.of(), false)).get("databaseTargets").isEmpty());
        failed(query("select event_id from v_event", false), "MASKED_SOURCE_REQUIRED");
    }

    @Test
    void failClosedOnMissingBindingCredentialPrivilegesOrView() throws Exception {
        String sql = "select event_id from v_event";
        catalog(true, 100, 65536);
        failed(query(sql, false), "MASKED_SOURCE_REQUIRED");
        settings.setSources(List.of(source("regular_reader", ENV)));
        failed(query(sql, false), "MASKED_SOURCE_REQUIRED");
        settings.setSources(List.of(source("view_reader", "WORKHUB_AGENT_DB_MISSING")));
        failed(query(sql, false), "MASKED_SOURCE_REQUIRED");
        enableViews();
        catalog(false, 100, 65536);
        failed(query(sql, false), "MASKED_SOURCE_REQUIRED");
        assertTrue(usernames.isEmpty());
        settings.setRequireViews(true);
        try (var ddl = admin.createStatement()) {
            ddl.execute("revoke select on agent_safe.v_event from view_reader");
            failed(query(sql, true), "MASKED_SOURCE_REQUIRED");
            ddl.execute("drop view agent_safe.v_event");
            ddl.execute("create table agent_safe.v_event(event_id bigint)");
            ddl.execute("grant select on agent_safe.v_event to view_reader");
            failed(query(sql, true), "MASKED_SOURCE_REQUIRED");
        }
        assertEquals(List.of("view_reader", "view_reader"), usernames);
    }

    @Test
    void leaseAndCurrentScopeAreCheckedAgainBeforeDelivery() throws Exception {
        var active = auth.requireActive(EMPLOYEE, TURN);
        when(auth.requireActive(EMPLOYEE, TURN)).thenReturn(active).thenThrow(new AccessDeniedException("ERROR_RAW"));
        failed(query("select payload from business_demo.event_record", false), "AGENT_ACCESS_DENIED");
        assertEquals(1, usernames.size());
        assertTrue(Files.readString(directory.resolve("audit.jsonl")).contains("AGENT_ACCESS_DENIED"));
        noSensitiveValues(Files.readString(directory.resolve("audit.jsonl")));
    }

    @Test
    void chatObservationUsesTheMaskedReceiptWithoutRunningTheQueryTwice() throws Exception {
        var progress = mock(AgentChatProgress.class);
        var call = mock(AgentChatProgress.Call.class);
        runtime.setChatProgress(progress);
        when(progress.startMcp(QUERY, TURN)).thenReturn(call);
        var reply = result(query("select mobile from business_demo.event_record where event_id=10001", true));
        assertTrue(reply.at("/result/dataMasked").asBoolean());
        assertEquals(1, reply.at("/result/rows").size());
        var receipt = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(call).completed(receipt.capture());
        var text = assertInstanceOf(String.class, receipt.getValue());
        noSensitiveValues(text);
        assertEquals(reply, JSON.readTree(text));
        assertEquals(1, usernames.size());
        as(McpCallerContext.internalService());
        failed(query("select 1", false), "AGENT_ACCESS_DENIED");
        verify(progress, times(1)).startMcp(QUERY, TURN);
        assertEquals(1, usernames.size());
    }

    @Test
    void legacyTurnAndUnauthorizedScopeCannotUseOrdinaryRoute() throws Exception {
        as(McpCallerContext.internalService());
        failed(query("select 1", false), "AGENT_ACCESS_DENIED");
        as(EMPLOYEE);
        doThrow(new AccessDeniedException("ERROR_RAW")).when(access).requireScope(any(), any());
        failed(query("select 1", false), "AGENT_ACCESS_DENIED");
        request.removeParameter("turn");
        failed(query("select 1", true), "AGENT_ACCESS_DENIED");
        assertTrue(usernames.isEmpty());
    }

    @Test
    void driverFailuresAndInvalidCustomRulesDoNotReturnSqlOrPartialRows() throws Exception {
        failed(query("select ERROR_RAW from business_demo.event_record where mobile='13812345678'", false), "QUERY_FAILED");
        when(rules.employeeMaskPatterns()).thenReturn(List.of("["));
        failed(query("select 1", true), "MASKING_FAILED");
        assertEquals(1, usernames.size());
        noSensitiveValues(Files.readString(directory.resolve("audit.jsonl")));
    }

    @Test
    void rowAndByteLimitsApplyToTheActualSanitizedResponse() throws Exception {
        catalog(false, 1, 65536);
        var first = result(query("select payload from business_demo.event_record", true));
        assertTrue(first.at("/result/truncatedByRows").asBoolean());
        assertEquals(1, first.at("/result/rows").size());
        catalog(false, 100, 380);
        var response = query("select payload, remark, name_cipher from business_demo.event_record", true);
        var clipped = result(response);
        assertTrue(response.at("/content/0/text").textValue().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 380);
        assertTrue(clipped.at("/result/truncatedByBytes").asBoolean());
        assertFalse(clipped.at("/result/truncatedByRows").asBoolean());
        noSensitiveValues(response.toString());
        catalog(false, 100, 20);
        failed(query("select payload from business_demo.event_record", false), "MASKING_FAILED");
    }

    @Test
    void concurrentCallersDoNotShareIdentitiesOrCatalogOnOneRuntime() throws Exception {
        enableViews();
        var authorization = mock(McpAuthorizationService.class);
        when(authorization.authorizeToolCall(any(), any(), any(), any()))
                .thenReturn(new McpAuthorizationService.AuthorizedScope("MCP", null, null));
        when(authorization.filterCatalogForCaller(any(), any()))
                .thenReturn(new McpResourceCatalog(null, null, List.of(), null, null, null));
        runtime.setMcpAuthorizationService(authorization);
        runtime.setGatewayAuditLogger(mock(McpAuditLogger.class));
        var external = new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT,
                McpCallerContext.ClientTier.INTERNAL_CLIENT, 1L, "employee", "测试", List.of(), List.of(), "id", "pat", 1L);
        var start = new CyclicBarrier(3);
        var registry = runtime.registry();
        try (var executor = Executors.newFixedThreadPool(3)) {
            var jobs = List.of(external, McpCallerContext.internalService(), EMPLOYEE).stream().map(caller ->
                    executor.submit(() -> {
                        var req = new MockHttpServletRequest();
                        if (caller.isEmployee()) req.setParameter("turn", TURN);
                        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
                        as(caller);
                        try {
                            start.await(10, TimeUnit.SECONDS);
                            for (boolean modern : List.of(true, false)) {
                                var reply = result(call("list_mcp_targets", Map.of(), modern));
                                noSensitiveValues(reply.toString());
                                if (caller.isExternal()) assertTrue(reply.path("databaseTargets").isEmpty());
                                else assertEquals(caller.isEmployee() ? "agent_safe" : "business_demo",
                                        reply.at("/databaseTargets/0/schema").asText());
                            }
                        } finally {
                            SecurityContextHolder.clearContext();
                            RequestContextHolder.resetRequestAttributes();
                        }
                        return true;
                    })).toList();
            for (var job : jobs) assertTrue(job.get(15, TimeUnit.SECONDS));
        }
        assertSame(registry, runtime.registry());
        verify(authorization, times(2)).filterCatalogForCaller(eq(external), any());
    }

    @Test
    void ordinaryDictionaryCannotProvideSamplesOrLeakCachedSchemaToViewCaller() throws Exception {
        var dictionary = mock(DatabaseDiagnosticService.class);
        runtime.setSchemaServiceFactory(c -> dictionary);
        when(dictionary.describeAgentSchema(any())).thenReturn(Map.of("tables", List.of(Map.of(
                "name", "event_record", "comment", "张三", "columns", List.of(Map.of(
                        "name", "mobile", "comment", "13812345678", "type", "enum('TEST_TOKEN')"))))));
        var params = Map.<String, Object>of("businessLine", "BL000001", "environmentCode", "TEST");
        var regular = result(call("describe_business_schema", params, false));
        noSensitiveValues(regular.toString());
        assertEquals("event_record", regular.at("/tables/0/name").asText());
        assertEquals("", regular.at("/tables/0/comment").asText());
        assertEquals("[已隐藏]", regular.at("/tables/0/columns/0/type").asText());
        enableViews();
        var restricted = result(call("describe_business_schema", params, true));
        assertFalse(restricted.toString().contains("event_record"));
        assertEquals("v_event", restricted.at("/tables/0/name").asText());
        verify(dictionary, times(1)).describeAgentSchema(argThat(request ->
                request.target().username().equals("regular_reader") && request.profileKey().equals("readonly")));
        verify(dictionary, never()).describeBusinessSchema(any());
    }

    @Test
    void changingProtectionOrScopeWhileRowsAreBeingPreparedStopsDelivery() throws Exception {
        when(rules.employeeMaskPatterns()).thenReturn(List.of("SYNTHETIC-SECRET")).thenReturn(List.of("NEW_RULE"));
        failed(query("select payload from business_demo.event_record", true), "MASKING_FAILED");
        enableViews();
        doNothing().doThrow(new AccessDeniedException("ERROR_RAW")).when(access).requireScope(any(), any());
        failed(query("select status from v_event", false), "AGENT_ACCESS_DENIED");
        assertEquals(List.of("regular_reader", "view_reader"), usernames);
        noSensitiveValues(Files.readString(directory.resolve("audit.jsonl")));
    }

    @Test
    void sharedDatabaseAndChangedConfigurationHaveNoImplicitAuthorization() throws Exception {
        resources.catalog().databaseTargets().getFirst().put("businessLineCodes", List.of("BL000001", "BL000099"));
        failed(query("select mobile from business_demo.event_record", true), "AGENT_ACCESS_DENIED");
        assertTrue(result(call("list_mcp_targets", Map.of(), true)).path("databaseTargets").isEmpty());
        settings.setRequireViews(true);
        failed(query("select event_id from v_event", false), "MASKED_SOURCE_REQUIRED");
        assertTrue(usernames.isEmpty());
        var mapping = source("view_reader", ENV);
        assertThrows(IllegalArgumentException.class, () -> settings.setSources(List.of(mapping, mapping)));
        settings.setSources(List.of(new AgentDatabaseSettings.Source("premium", "BL000001", "OTHER",
                "view_reader", ENV, mapping.policy())));
        failed(query("select status from v_event", false), "MASKED_SOURCE_REQUIRED");
        assertTrue(usernames.isEmpty());
    }

    @Test
    void exactlyOneByteLessThanACompleteEnvelopeTruncatesAtARowBoundary() throws Exception {
        String sql = "select remark, payload from business_demo.event_record order by event_id";
        int full = query(sql, true).at("/content/0/text").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        catalog(false, 10, full);
        JsonNode exact = result(query(sql, false));
        assertEquals(2, exact.at("/result/rows").size());
        assertEquals(2, exact.at("/masking/hiddenCells").intValue());
        assertFalse(exact.at("/result/truncatedByBytes").asBoolean());
        catalog(false, 10, full - 1);
        JsonNode clipped = result(query(sql, true));
        assertEquals(1, clipped.at("/result/rows").size());
        assertEquals(1, clipped.at("/masking/hiddenCells").intValue());
        assertTrue(clipped.at("/result/truncatedByBytes").asBoolean());
    }

    @Test
    void externalMaskSwitchCannotDisableEmployeeRulesAndMalformedRulesStopQueries() throws Exception {
        var mapper = mock(McpGovernanceMapper.class);
        var config = new McpGovernanceConfigEntity();
        config.setForceMaskExternal(false);
        config.setExtraMaskPatternsJson("[\"SYNTHETIC-SECRET\"]");
        when(mapper.findSingleton()).thenReturn(config);
        var actual = new McpGovernanceConfigService(mapper, null, List.of(), List.of(), null, "");
        runtime.setAgentDatabases(new AgentDatabaseGateway(auth, runs, access, settings, environment, actual,
                new McpAuditLogger(JSON, directory.resolve("audit.jsonl"))));
        var answer = result(query("select mobile, remark, payload from business_demo.event_record", false));
        noSensitiveValues(answer.toString());
        assertEquals("138****5678", answer.at("/result/rows/0/mobile").asText());
        for (String invalid : List.of("{}", "[] trailing", "[false]", "[null]", "[\"[\"]")) {
            config.setExtraMaskPatternsJson(invalid);
            failed(query("select mobile from business_demo.event_record", true), "MASKING_FAILED");
        }
        assertEquals(List.of("regular_reader"), usernames);
        noSensitiveValues(Files.readString(directory.resolve("audit.jsonl")));
    }

    @Test
    void applicationPropertyBindingPreservesExplicitPolicy() {
        String p = "workhub.mcp.agent-database.sources[0].";
        var props = new MockEnvironment().withProperty(p + "target-key", "premium")
                .withProperty(p + "business-line-code", "BL000001").withProperty(p + "environment-code", "TEST")
                .withProperty(p + "username", "view_reader").withProperty(p + "password-env", ENV)
                .withProperty(p + "policy.schema", "agent_safe").withProperty(p + "policy.version", "v2")
                .withProperty(p + "policy.views[0].name", "v_event")
                .withProperty(p + "policy.views[0].columns", "event_id,mobile_masked,status")
                .withProperty(p + "policy.views[0].filters", "event_id");
        var bound = Binder.get(props).bind("workhub.mcp.agent-database", AgentDatabaseSettings.class).get();
        assertEquals(List.of("event_id"), bound.getSources().getFirst().policy().view("v_event").filters());
    }
}
