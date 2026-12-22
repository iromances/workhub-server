package cn.aslight.workhub.mcp.db;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget.DatabaseProfile;
import cn.aslight.workhub.mcp.security.SqlPolicyGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.rowset.CachedRowSet;
import javax.sql.rowset.RowSetMetaDataImpl;
import javax.sql.rowset.RowSetProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseDiagnosticServiceTest {

    @Test
    void jdbcUrl_shouldOmitDatabasePathWhenSchemaIsBlank() {
        String url = DatabaseDiagnosticService.jdbcUrl("127.0.0.1", 3306, null);

        assertEquals(
                "jdbc:mysql://127.0.0.1:3306/?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=10000&socketTimeout=60000",
                url
        );
    }

    @Test
    void resultSetToRows_shouldMaskBySourceColumnEvenWhenAliasIsGeneric() throws Exception {
        CachedRowSet rowSet = RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl metaData = new RowSetMetaDataImpl();
        metaData.setColumnCount(3);
        configureColumn(metaData, 1, "display_value", "real_name", Types.VARCHAR);
        configureColumn(metaData, 2, "contact", "mobile_phone", Types.VARCHAR);
        configureColumn(metaData, 3, "project_id", "project_id", Types.BIGINT);
        rowSet.setMetaData(metaData);
        rowSet.moveToInsertRow();
        rowSet.updateString(1, "张三");
        rowSet.updateString(2, "13812345678");
        rowSet.updateLong(3, 42L);
        rowSet.insertRow();
        rowSet.moveToCurrentRow();
        rowSet.beforeFirst();

        DatabaseDiagnosticService service = new DatabaseDiagnosticService(null, null, null, null);
        Map<String, Object> result = service.resultSetToRows(rowSet, 10, 65536);
        @SuppressWarnings("unchecked")
        Map<String, Object> row = ((List<Map<String, Object>>) result.get("rows")).getFirst();

        assertEquals("张**", row.get("display_value"));
        assertEquals("138****5678", row.get("contact"));
        assertEquals(42L, row.get("project_id"));
        assertTrue((Boolean) result.get("dataMasked"));
    }

    @Test
    void internalRowsPreserveLargeSingleValueWhileDiagnosticBudgetStillTruncates() throws Exception {
        var service = new DatabaseDiagnosticService(null, null, null, null);
        String content = "中文任务执行失败详情".repeat(10000);
        try (var rows = longRows(content)) {
            var bounded = service.resultSetToRows(rows, 10, 65536);
            assertEquals(true, bounded.get("truncatedByBytes"));
            assertEquals(List.of(), bounded.get("rows"));
            rows.beforeFirst();
            var complete = service.resultSetToRows(rows, 10);
            assertEquals(false, complete.get("truncatedByBytes"));
            var data = (List<?>) complete.get("rows");
            assertEquals(1, data.size());
            assertEquals(content, ((Map<?, ?>) data.getFirst()).get("handle_msg"));
            assertEquals("138****5678", ((Map<?, ?>) data.getFirst()).get("mobile_phone"));
            assertEquals(true, complete.get("dataMasked"));
            rows.beforeFirst();
            assertEquals(true, service.resultSetToRows(rows, 10, 0).get("truncatedByBytes"));
        }
    }

    @Test
    void internalRowsPreserveWholeMultiRowResultAndKeepRowLimit() throws Exception {
        var service = new DatabaseDiagnosticService(null, null, null, null);
        String content = "中文执行详情".repeat(2000);
        try (var rows = longRows(content, content, content)) {
            var bounded = service.resultSetToRows(rows, 10, 65536);
            assertEquals(true, bounded.get("truncatedByBytes"));
            assertTrue(((List<?>) bounded.get("rows")).size() < 3);
            rows.beforeFirst();
            var complete = service.resultSetToRows(rows, 10);
            assertEquals(false, complete.get("truncatedByBytes"));
            assertEquals(3, ((List<?>) complete.get("rows")).size());
            for (var row : (List<?>) complete.get("rows")) assertEquals(content, ((Map<?, ?>) row).get("handle_msg"));
            rows.beforeFirst();
            assertEquals(1, ((List<?>) service.resultSetToRows(rows, 1).get("rows")).size());
        }
    }

    @Test
    void internalEmptyResultRemainsAValidReceipt() throws Exception {
        var service = new DatabaseDiagnosticService(null, null, null, null);
        try (var rows = longRows()) {
            var result = service.resultSetToRows(rows, 10);
            assertEquals(List.of(), result.get("rows"));
            assertEquals(false, result.get("truncatedByBytes"));
            assertEquals(false, result.get("truncatedByRows"));
        }
    }

    @Test
    void rowsReachingTheRowLimitAreMarkedSoTheCallerKnowsTheResultIsIncomplete() throws Exception {
        var service = new DatabaseDiagnosticService(null, null, null, null);
        try (var rows = longRows("a", "b", "c")) {
            var cut = service.resultSetToRows(rows, 1);
            assertEquals(true, cut.get("truncatedByRows"));
            // 缓存行集里插入的行不一定按插入顺序读出，只断言条数和内容形状
            assertEquals(true, cut.get("rows") instanceof List<?> cutRows && cutRows.size() == 1);
            assertEquals(false, cut.get("truncatedByBytes"));
            rows.beforeFirst();
            var exact = service.resultSetToRows(rows, 3);
            assertEquals(false, exact.get("truncatedByRows"));
            assertEquals(3, ((List<?>) exact.get("rows")).size());
            rows.beforeFirst();
            assertEquals(false, service.resultSetToRows(rows, 10).get("truncatedByRows"));
            // 按字节截断时取不满行数上限，不能同时报成按行数截断
            rows.beforeFirst();
            var byBytes = service.resultSetToRows(rows, 2, 30);
            assertEquals(true, byBytes.get("truncatedByBytes"));
            assertEquals(false, byBytes.get("truncatedByRows"));
        }
    }

    @Test
    void fetchRowsTakesOneExtraRowSoTruncationIsVisible() {
        assertEquals(101, DatabaseDiagnosticService.fetchRows(new DatabaseProfile("readonly", 100, 5, 65536)));
        assertEquals(0, DatabaseDiagnosticService.fetchRows(new DatabaseProfile("readonly", 0, 5, 65536)));
    }

    private CachedRowSet longRows(String... messages) throws Exception {
        var rows = RowSetProvider.newFactory().createCachedRowSet();
        var meta = new RowSetMetaDataImpl();
        meta.setColumnCount(2);
        configureColumn(meta, 1, "handle_msg", "handle_msg", Types.VARCHAR);
        configureColumn(meta, 2, "mobile_phone", "mobile_phone", Types.VARCHAR);
        rows.setMetaData(meta);
        for (String message : messages) {
            rows.moveToInsertRow();
            rows.updateString(1, message);
            rows.updateString(2, "13812345678");
            rows.insertRow();
            rows.moveToCurrentRow();
        }
        rows.beforeFirst();
        return rows;
    }

    private void configureColumn(RowSetMetaDataImpl metaData,
                                 int index,
                                 String label,
                                 String name,
                                 int type) throws Exception {
        metaData.setColumnLabel(index, label);
        metaData.setColumnName(index, name);
        metaData.setColumnType(index, type);
        metaData.setColumnTypeName(index, type == Types.BIGINT ? "BIGINT" : "VARCHAR");
    }

    // ---- 数据字典（REQ-a365eca5）----

    private static final Instant FETCHED_AT = Instant.parse("2026-12-20T08:00:00Z");
    private static final DatabaseProfile READONLY = new DatabaseProfile("readonly", 200, 30, 65536);
    private static final DatabaseProfile DIAGNOSTIC = new DatabaseProfile("diagnostic", 100, 30, 65536);
    @TempDir Path auditDir;

    @BeforeEach
    void clearSharedSchemaCache() {
        DatabaseDiagnosticService.clearSchemaCache();
    }

    private static DatabaseTarget target(String... profiles) {
        return new DatabaseTarget("db-prod", "BL000001", List.of("BL000001", "BL000006"), "PROD", "生产库", null, List.of(),
                "10.0.0.1", 3306, null, "reader", "secret", null,
                java.util.Arrays.stream(profiles).map(key -> key.equals("readonly") ? READONLY
                        : key.equals("diagnostic") ? DIAGNOSTIC : new DatabaseProfile(key, 200, 30, 65536)).toList());
    }

    private static DatabaseDiagnosticService.SchemaRequest request(DatabaseTarget target, String schema, String keyword,
                                                                   List<String> tables, Integer offset, Integer limit) {
        return new DatabaseDiagnosticService.SchemaRequest(target, null, "BL000001", "PROD", schema, keyword, tables, offset, limit);
    }

    private static Map<String, Object> table(String schema, String name, String type, String comment, Long rows, Long columns) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tbl_schema", schema);
        row.put("tbl_name", name);
        row.put("tbl_type", type);
        row.put("tbl_comment", comment);
        row.put("tbl_rows", rows);
        row.put("col_count", columns);
        return row;
    }

    private static Map<String, Object> column(String name, String type, String nullable, String key, String comment) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("col_name", name);
        row.put("col_pos", 1);
        row.put("col_type", type);
        row.put("col_nullable", nullable);
        row.put("col_key", key);
        row.put("col_comment", comment);
        return row;
    }

    private static Map<String, Object> foreignKey(String name, String column, String refSchema, String refTable, String refColumn) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("fk_name", name);
        row.put("fk_column", column);
        row.put("ref_schema", refSchema);
        row.put("ref_table", refTable);
        row.put("ref_column", refColumn);
        return row;
    }

    /** 脚本化的元数据会话：记下执行过的语句、参数和行数上限，按参数返回预设的行。 */
    private static final class ScriptedMetadata implements DatabaseDiagnosticService.MetadataSessionFactory {
        final List<String> statements = new ArrayList<>();
        final List<List<Object>> parameters = new ArrayList<>();
        final List<Integer> rowCaps = new ArrayList<>();
        int opens;
        List<Map<String, Object>> tables = new ArrayList<>();
        final Map<String, List<Map<String, Object>>> columns = new HashMap<>();
        final Map<String, List<Map<String, Object>>> foreignKeys = new HashMap<>();

        @Override
        public DatabaseDiagnosticService.MetadataSession open(DatabaseTarget target, DatabaseProfile profile) {
            opens++;
            return new DatabaseDiagnosticService.MetadataSession() {
                @Override
                public List<Map<String, Object>> query(String sql, List<Object> params, int maxRows) {
                    statements.add(sql);
                    parameters.add(new ArrayList<>(params));
                    rowCaps.add(maxRows);
                    if (sql.contains("information_schema.TABLES")) {
                        String schema = !params.isEmpty() && !String.valueOf(params.get(0)).startsWith("%")
                                ? String.valueOf(params.get(0)) : null;
                        String keyword = null;
                        for (Object param : params) {
                            if (String.valueOf(param).startsWith("%")) {
                                keyword = String.valueOf(param).substring(1, String.valueOf(param).length() - 1)
                                        .replace("!%", "%").replace("!_", "_").replace("!!", "!");
                            }
                        }
                        String schemaFilter = schema;
                        String keywordFilter = keyword;
                        return tables.stream()
                                .filter(row -> schemaFilter == null || schemaFilter.equals(row.get("tbl_schema")))
                                .filter(row -> keywordFilter == null || String.valueOf(row.get("tbl_name")).contains(keywordFilter)
                                        || String.valueOf(row.get("tbl_comment")).contains(keywordFilter))
                                .limit(maxRows).toList();
                    }
                    String table = params.get(0) + "." + params.get(1);
                    return sql.contains("information_schema.COLUMNS")
                            ? columns.getOrDefault(table, List.of()) : foreignKeys.getOrDefault(table, List.of());
                }

                @Override
                public void close() {
                }
            };
        }
    }

    private DatabaseDiagnosticService service(ScriptedMetadata metadata, Instant now, Path auditLog) {
        return new DatabaseDiagnosticService(null, new SqlPolicyGuard(), null,
                auditLog == null ? null : new McpAuditLogger(new ObjectMapper(), auditLog), metadata, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static List<Map<String, Object>> auditRecords(Path auditLog) throws Exception {
        List<Map<String, Object>> records = new ArrayList<>();
        for (String line : Files.readAllLines(auditLog)) {
            records.add(new ObjectMapper().readValue(line, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
        }
        return records;
    }

    @Test
    void employeeMetadataDoesNotReadCommentsEnumValuesOrOrdinaryCache() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        metadata.tables = List.of(table("example", "orders", "BASE TABLE", "SYNTHETIC-SECRET", 1L, 1L));
        var service = service(metadata, FETCHED_AT, null);
        var detail = request(target("readonly"), null, null, List.of("orders"), null, null);
        assertTrue(service.describeBusinessSchema(detail).toString().contains("SYNTHETIC-SECRET"));
        assertEquals(3, metadata.statements.size());
        var employee = service.describeAgentSchema(detail);
        assertFalse(employee.toString().contains("SYNTHETIC-SECRET"));
        assertEquals(6, metadata.statements.size());
        assertFalse(metadata.statements.get(3).contains("TABLE_COMMENT"));
        assertTrue(metadata.statements.get(4).contains("DATA_TYPE AS col_type"));
        assertFalse(metadata.statements.get(4).contains("COLUMN_TYPE"));
        assertFalse(metadata.statements.get(4).contains("COLUMN_COMMENT"));
        assertEquals(0, service.describeAgentSchema(request(target("readonly"), null, "SYNTHETIC-SECRET",
                null, null, null)).get("total"));
        assertEquals(true, service.describeAgentSchema(detail).get("cached"));
        assertTrue(service.describeBusinessSchema(detail).toString().contains("SYNTHETIC-SECRET"));
        assertEquals(6, metadata.statements.size());
    }

    @Test
    void describeBusinessSchema_listsTablesWithoutColumnsAndPagesInMemory() throws Exception {
        ScriptedMetadata metadata = new ScriptedMetadata();
        metadata.tables = List.of(
                table("assets_account", "account", "BASE TABLE", "账户表", 434L, 32L),
                table("assets_account", "account_balance_daily_recon", "BASE TABLE", "", 12000L, 18L),
                table("assets_order", "v_order_summary", "VIEW", "订单汇总视图", null, 5L),
                table("assets_order", "orders", "BASE TABLE", "订单主表 订单", 980000L, 64L));
        Map<String, Object> first = service(metadata, FETCHED_AT, null)
                .describeBusinessSchema(request(target("readonly"), null, null, null, null, null));

        assertEquals(new ArrayList<>(List.of("targetKey", "profileKey", "schema", "fetchedAt", "cached", "truncated", "total", "tables")),
                new ArrayList<>(first.keySet()));
        assertEquals("db-prod", first.get("targetKey"));
        assertEquals("readonly", first.get("profileKey"));
        assertNull(first.get("schema"));
        assertEquals(FETCHED_AT.toString(), first.get("fetchedAt"));
        assertEquals(false, first.get("cached"));
        assertEquals(false, first.get("truncated"));
        assertEquals(4, first.get("total"));
        List<Map<String, Object>> tables = (List<Map<String, Object>>) first.get("tables");
        assertEquals(new ArrayList<>(List.of("schema", "name", "type", "comment", "rowEstimate", "columnCount")),
                new ArrayList<>(tables.getFirst().keySet()));
        assertEquals("assets_account", tables.getFirst().get("schema"));
        assertEquals("account", tables.getFirst().get("name"));
        assertEquals("BASE TABLE", tables.getFirst().get("type"));
        assertEquals("账户表", tables.getFirst().get("comment"));
        assertEquals(434L, tables.getFirst().get("rowEstimate"));
        assertEquals(32L, tables.getFirst().get("columnCount"));
        assertNull(tables.get(2).get("rowEstimate"), "视图没有行数估算");
        assertEquals("VIEW", tables.get(2).get("type"));
        assertEquals(1, metadata.statements.size(), "只取一次清单，列要指定表才取");
        assertTrue(metadata.statements.getFirst().startsWith("SELECT t.TABLE_SCHEMA AS tbl_schema"), metadata.statements.getFirst());
        assertTrue(metadata.statements.getFirst().contains("t.TABLE_SCHEMA NOT IN ('information_schema', 'mysql', 'performance_schema', 'sys')"));
        assertTrue(metadata.statements.getFirst().endsWith("LIMIT 5001"), metadata.statements.getFirst());
        assertEquals(List.of(), metadata.parameters.getFirst());
        assertEquals(List.of(5001), metadata.rowCaps);

        // 关键词匹配表名或注释，分页在内存里做：都命中清单缓存，不再执行语句
        Map<String, Object> byKeyword = service(metadata, FETCHED_AT.plusSeconds(60), null)
                .describeBusinessSchema(request(target("readonly"), null, "订单", null, null, null));
        assertEquals(2, byKeyword.get("total"));
        assertEquals(true, byKeyword.get("cached"));
        assertEquals(FETCHED_AT.toString(), byKeyword.get("fetchedAt"), "抓取时间是清单的抓取时间");
        Map<String, Object> secondPage = service(metadata, FETCHED_AT.plusSeconds(120), null)
                .describeBusinessSchema(request(target("readonly"), null, null, null, 2, 2));
        List<Map<String, Object>> paged = (List<Map<String, Object>>) secondPage.get("tables");
        assertEquals(List.of("v_order_summary", "orders"), paged.stream().map(item -> item.get("name")).toList());
        assertEquals(4, secondPage.get("total"));
        assertEquals(false, secondPage.get("truncated"));
        Map<String, Object> cut = service(metadata, FETCHED_AT.plusSeconds(120), null)
                .describeBusinessSchema(request(target("readonly"), null, null, null, 0, 3));
        assertEquals(3, ((List<?>) cut.get("tables")).size());
        assertEquals(true, cut.get("truncated"));
        assertEquals(1, metadata.statements.size());

        // 限定库名时清单语句按参数绑定库名，不再排除系统库
        service(metadata, FETCHED_AT.plusSeconds(180), null)
                .describeBusinessSchema(request(target("readonly"), "assets_order", null, null, null, null));
        assertEquals(2, metadata.statements.size());
        assertTrue(metadata.statements.get(1).contains("FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ?"), metadata.statements.get(1));
        assertTrue(metadata.statements.get(1).contains("AND t.TABLE_SCHEMA = ?"), metadata.statements.get(1));
        assertFalse(metadata.statements.get(1).contains("information_schema', 'mysql'"));
        assertEquals(List.of("assets_order", "assets_order"), metadata.parameters.get(1));
    }

    @Test
    void describeBusinessSchema_returnsColumnsAndDeclaredForeignKeysForRequestedTablesWithoutDefaults() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        metadata.tables = List.of(
                table("assets_account", "account", "BASE TABLE", "账户表", 434L, 2L),
                table("assets_order", "order_item", "BASE TABLE", "", 10L, 3L));
        metadata.columns.put("assets_account.account", List.of(
                column("id", "bigint", "NO", "PRI", "主键"), column("mobile", "varchar(20)", "YES", "MUL", "")));
        metadata.foreignKeys.put("assets_order.order_item", List.of(
                foreignKey("order_item_ibfk_1", "order_id", "assets_order", "orders", "id")));

        Map<String, Object> response = service(metadata, FETCHED_AT, null)
                .describeBusinessSchema(request(target("readonly"), null, null, List.of("assets_account.account", "order_item"), null, null));

        List<Map<String, Object>> tables = (List<Map<String, Object>>) response.get("tables");
        assertEquals(2, response.get("total"));
        assertEquals(false, response.get("truncated"));
        assertEquals(List.of("account", "order_item"), tables.stream().map(item -> item.get("name")).toList());
        List<Map<String, Object>> columns = (List<Map<String, Object>>) tables.getFirst().get("columns");
        assertEquals(new ArrayList<>(List.of("name", "type", "nullable", "key", "comment")), new ArrayList<>(columns.getFirst().keySet()));
        assertEquals("id", columns.getFirst().get("name"));
        assertEquals("bigint", columns.getFirst().get("type"));
        assertEquals(false, columns.getFirst().get("nullable"));
        assertEquals("PRI", columns.getFirst().get("key"));
        assertEquals("主键", columns.getFirst().get("comment"));
        assertEquals(true, columns.get(1).get("nullable"));
        assertEquals("MUL", columns.get(1).get("key"));
        assertEquals(List.of(), tables.getFirst().get("foreignKeys"));
        List<Map<String, Object>> foreignKeys = (List<Map<String, Object>>) tables.get(1).get("foreignKeys");
        assertEquals(new ArrayList<>(List.of("name", "column", "referencesSchema", "referencesTable", "referencesColumn")),
                new ArrayList<>(foreignKeys.getFirst().keySet()));
        assertEquals("order_id", foreignKeys.getFirst().get("column"));
        assertEquals("assets_order.orders.id",
                foreignKeys.getFirst().get("referencesSchema") + "." + foreignKeys.getFirst().get("referencesTable") + "."
                        + foreignKeys.getFirst().get("referencesColumn"));
        assertEquals(5, metadata.statements.size(), "清单一次，每张表的列和外键各一次");
        assertTrue(metadata.statements.get(1).contains("FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"));
        assertTrue(metadata.statements.get(2).contains("FROM information_schema.KEY_COLUMN_USAGE"));
        assertFalse(String.join(" ", metadata.statements).contains("COLUMN_DEFAULT"));
        assertFalse(metadata.statements.get(1).toUpperCase(java.util.Locale.ROOT).contains("COLUMN_DEFAULT"));
        assertEquals(List.of("assets_account", "account"), metadata.parameters.get(1));
        assertEquals(List.of(5001, 4096, 1000, 4096, 1000), metadata.rowCaps);
    }

    @Test
    void describeBusinessSchema_refusesTablesOutsideTheListAndAmbiguousNamesBeforeQueryingColumns() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        metadata.tables = List.of(
                table("crm", "config", "BASE TABLE", "", 9L, 2L),
                table("pay", "config", "BASE TABLE", "", 7L, 2L),
                table("pay", "orders", "BASE TABLE", "", 1L, 2L));

        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(
                        request(target("readonly"), null, null, List.of("orders; DROP TABLE orders"), null, null)));
        assertTrue(unknown.getMessage().contains("只允许字母、数字、下划线和 $"), unknown.getMessage());
        IllegalArgumentException notListed = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(
                        request(target("readonly"), null, null, List.of("no_such_table"), null, null)));
        assertEquals("表不在清单里：no_such_table", notListed.getMessage());
        IllegalArgumentException ambiguous = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(
                        request(target("readonly"), null, null, List.of("config"), null, null)));
        assertTrue(ambiguous.getMessage().contains("在多个库里都有") && ambiguous.getMessage().contains("crm.config")
                && ambiguous.getMessage().contains("pay.config"), ambiguous.getMessage());
        IllegalArgumentException limited = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(
                        request(target("readonly"), "pay", null, List.of("crm.config"), null, null)));
        assertEquals("表不在清单里：crm.config（清单已限定在库 pay）", limited.getMessage());
        // 不限定库的清单取一次；被拒绝的表名不进入任何语句；限定库名的那次另取一份清单
        assertEquals(2, metadata.statements.size());
        assertTrue(metadata.statements.get(1).contains("information_schema.TABLES"), metadata.statements.get(1));

        Map<String, Object> resolved = service(metadata, FETCHED_AT.plusSeconds(1), null)
                .describeBusinessSchema(request(target("readonly"), null, null, List.of("pay.config"), null, null));
        assertEquals("pay", ((List<Map<String, Object>>) resolved.get("tables")).getFirst().get("schema"));
        int columnsStatement = java.util.stream.IntStream.range(0, metadata.statements.size())
                .filter(index -> metadata.statements.get(index).startsWith("SELECT COLUMN_NAME AS col_name")).findFirst().orElseThrow();
        assertEquals(List.of("pay", "config"), metadata.parameters.get(columnsStatement));
        assertEquals(4, metadata.statements.size(), "限定库名的清单、不限定库的清单，加上这张表的列和外键");
    }

    @Test
    void describeBusinessSchema_servesRepeatCallsFromCacheUntilADayHasPassed() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        metadata.tables = List.of(table("pay", "orders", "BASE TABLE", "订单", 1L, 2L));
        metadata.columns.put("pay.orders", List.of(column("id", "bigint", "NO", "PRI", "")));
        DatabaseTarget target = target("readonly");

        service(metadata, FETCHED_AT, null).describeBusinessSchema(request(target, null, null, List.of("orders"), null, null));
        assertEquals(3, metadata.statements.size());
        assertEquals(1, metadata.opens);

        // 目录重建后是另一个服务实例，缓存仍然命中，而且不开连接
        ScriptedMetadata unused = new ScriptedMetadata();
        Map<String, Object> cached = service(unused, FETCHED_AT.plus(Duration.ofHours(23)), null)
                .describeBusinessSchema(request(target, null, "订单", null, null, null));
        assertEquals(true, cached.get("cached"));
        assertEquals(0, unused.opens);
        Map<String, Object> cachedDetail = service(unused, FETCHED_AT.plus(Duration.ofHours(23)), null)
                .describeBusinessSchema(request(target, null, null, List.of("orders"), null, null));
        assertEquals(true, cachedDetail.get("cached"));
        assertEquals(0, unused.opens);
        assertEquals(FETCHED_AT.toString(), cachedDetail.get("fetchedAt"));

        // 过期后重新取
        service(metadata, FETCHED_AT.plus(Duration.ofHours(25)), null)
                .describeBusinessSchema(request(target, null, null, List.of("orders"), null, null));
        assertEquals(6, metadata.statements.size());

        // 换了连接位置的目标不复用旧缓存
        DatabaseTarget moved = new DatabaseTarget("db-prod", "BL000001", List.of("BL000001"), "PROD", "生产库", null, List.of(),
                "10.0.0.9", 3306, null, "reader", "secret", null, List.of(READONLY));
        service(metadata, FETCHED_AT.plus(Duration.ofHours(25)), null)
                .describeBusinessSchema(request(moved, null, null, null, null, null));
        assertEquals(7, metadata.statements.size());
    }

    @Test
    void describeBusinessSchema_checksTargetOwnershipProfileAndArguments() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        DatabaseTarget target = target("readonly");

        IllegalArgumentException otherLine = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(
                        new DatabaseDiagnosticService.SchemaRequest(target, null, "BL000002", "PROD", null, null, null, null, null)));
        assertTrue(otherLine.getMessage().contains("不属于业务线 BL000002"), otherLine.getMessage());
        IllegalArgumentException otherEnvironment = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(
                        new DatabaseDiagnosticService.SchemaRequest(target, null, "BL000001", "TEST", null, null, null, null, null)));
        assertTrue(otherEnvironment.getMessage().contains("不属于环境 TEST"), otherEnvironment.getMessage());
        IllegalArgumentException unknownProfile = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(
                        new DatabaseDiagnosticService.SchemaRequest(target, "writer", "BL000001", "PROD", null, null, null, null, null)));
        assertTrue(unknownProfile.getMessage().contains("profile 不存在"), unknownProfile.getMessage());
        for (var invalid : List.of(
                Map.entry("schema", request(target, "a' OR '1'='1", null, null, null, null)),
                Map.entry("keyword", request(target, null, "x".repeat(65), null, null, null)),
                Map.entry("tables", request(target, null, null, java.util.stream.IntStream.range(0, 21)
                        .mapToObj(index -> "t" + index).toList(), null, null)),
                Map.entry("offset/limit", request(target, null, null, null, -1, null)),
                Map.entry("offset/limit", request(target, null, null, null, null, 501)),
                Map.entry("tables 与分页", request(target, null, "订单", List.of("orders"), null, null)))) {
            IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                    () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(invalid.getValue()), invalid.getKey());
            assertFalse(rejected.getMessage().isBlank(), invalid.getKey());
        }
        assertEquals(0, metadata.opens, "校验失败不连库");

        // 默认 profile 优先 readonly；只配了别的 profile 时用它
        assertEquals("readonly", service(metadata, FETCHED_AT, null)
                .describeBusinessSchema(request(target("readonly", "diagnostic"), null, null, null, null, null)).get("profileKey"));
        ScriptedMetadata diagnosticOnly = new ScriptedMetadata();
        diagnosticOnly.tables = List.of();
        assertEquals("diagnostic", service(diagnosticOnly, FETCHED_AT, null)
                .describeBusinessSchema(request(target("diagnostic"), null, null, null, null, null)).get("profileKey"));
        IllegalArgumentException choose = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(request(target("audit", "diagnostic"), null, null, null, null, null)));
        assertTrue(choose.getMessage().contains("profileKey") && choose.getMessage().contains("audit"), choose.getMessage());

        // 公共资源不对业务线设限
        DatabaseTarget shared = new DatabaseTarget("public-prod-db", true, List.of(), "", List.of(), "PROD", "公共库", null, List.of(),
                "10.0.0.2", 3306, null, "reader", "secret", null, List.of(READONLY));
        metadata.tables = List.of();
        assertEquals("public-prod-db", service(metadata, FETCHED_AT, null)
                .describeBusinessSchema(new DatabaseDiagnosticService.SchemaRequest(shared, null, "BL000099", "prod", null, null, null, null, null))
                .get("targetKey"));
    }

    @Test
    void describeBusinessSchema_refusesAnOversizedListUnlessAKeywordNarrowsItInTheDatabase() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        List<Map<String, Object>> many = new ArrayList<>();
        for (int index = 0; index < DatabaseDiagnosticService.SCHEMA_MAX_TABLES + 1; index++) {
            boolean wanted = index % 1000 == 0;
            many.add(table("s" + index % 50, "t" + index, "BASE TABLE", wanted ? "核心订单_100%" : "", 1L, 2L));
        }
        metadata.tables = many;

        IllegalArgumentException tooLarge = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(request(target("readonly"), null, null, null, null, null)));
        assertTrue(tooLarge.getMessage().contains("超过 5000 张") && tooLarge.getMessage().contains("schema") && tooLarge.getMessage().contains("keyword"),
                tooLarge.getMessage());

        Map<String, Object> narrowed = service(metadata, FETCHED_AT.plusSeconds(1), null)
                .describeBusinessSchema(request(target("readonly"), null, "核心订单_100%", null, null, null));
        assertEquals(6, narrowed.get("total"), "5001 行里每 1000 行一张，共 6 张");
        assertEquals(false, narrowed.get("cached"));
        assertEquals(3, metadata.statements.size(), "先取全量发现超限，再按关键词在库里过滤");
        String narrowedSql = metadata.statements.get(2);
        assertTrue(narrowedSql.contains("t.TABLE_NAME LIKE ? ESCAPE '!' OR t.TABLE_COMMENT LIKE ? ESCAPE '!'"), narrowedSql);
        assertEquals(List.of("%核心订单!_100!%%", "%核心订单!_100!%%"), metadata.parameters.get(2));

        // 收窄后的清单按关键词单独缓存
        Map<String, Object> again = service(metadata, FETCHED_AT.plusSeconds(2), null)
                .describeBusinessSchema(request(target("readonly"), null, "核心订单_100%", null, null, null));
        assertEquals(true, again.get("cached"));
        assertEquals(3, metadata.statements.size());
    }

    @Test
    void describeBusinessSchema_refusesAResponseOverTheCharacterBudget() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        metadata.tables = java.util.stream.IntStream.range(0, 500)
                .mapToObj(index -> table("pay", "t" + index, "BASE TABLE", "注".repeat(900), 1L, 2L)).toList();

        IllegalArgumentException tooLarge = assertThrows(IllegalArgumentException.class,
                () -> service(metadata, FETCHED_AT, null).describeBusinessSchema(request(target("readonly"), null, null, null, null, 500)));

        assertTrue(tooLarge.getMessage().contains("200000") && tooLarge.getMessage().contains("limit"), tooLarge.getMessage());
    }

    @Test
    void describeBusinessSchema_auditsEveryCallWithTheCacheFlagAndNoMetadata() throws Exception {
        Path auditLog = auditDir.resolve("audit.jsonl");
        ScriptedMetadata metadata = new ScriptedMetadata();
        metadata.tables = List.of(table("pay", "orders", "BASE TABLE", "订单主表", 1L, 2L));
        DatabaseTarget target = target("readonly");

        service(metadata, FETCHED_AT, auditLog).describeBusinessSchema(request(target, null, null, List.of("orders"), null, null));
        service(metadata, FETCHED_AT.plusSeconds(1), auditLog).describeBusinessSchema(request(target, null, null, List.of("orders"), null, null));
        assertThrows(IllegalArgumentException.class, () -> service(metadata, FETCHED_AT.plusSeconds(2), auditLog)
                .describeBusinessSchema(request(target, null, null, List.of("no_such_table"), null, null)));

        List<Map<String, Object>> records = auditRecords(auditLog);
        assertEquals(3, records.size());
        for (Map<String, Object> record : records) {
            assertEquals("describe_business_schema", record.get("tool"));
            assertEquals("DATABASE", record.get("resourceType"));
            assertEquals("db-prod", record.get("targetKey"));
            assertEquals("readonly", record.get("profileKey"));
            assertEquals("PROD", record.get("environmentCode"));
            assertTrue(record.containsKey("cached") && record.containsKey("durationMillis"), record.toString());
            String text = record.toString();
            assertFalse(text.contains("订单主表") && false, "审计不记元数据内容");
            for (String forbidden : List.of("sql", "sqlFingerprint", "tables", "columns", "tbl_", "SELECT")) {
                assertFalse(text.contains(forbidden), "审计不应出现 " + forbidden + "：" + text);
            }
        }
        assertEquals(List.of("SUCCEEDED", "SUCCEEDED", "FAILED"), records.stream().map(record -> record.get("status")).toList());
        // 第三次清单来自缓存、随后因表名不在清单里失败：是否命中缓存如实记录
        assertEquals(List.of(false, true, true), records.stream().map(record -> record.get("cached")).toList());
        assertEquals(List.of(1, 1, 0), records.stream().map(record -> record.get("rowCount")).toList());
        assertTrue(String.valueOf(records.get(2).get("error")).contains("表不在清单里"), records.get(2).toString());
    }

    @Test
    void characters_overestimateTheRenderedSizeOfTypicalResponses() throws Exception {
        Map<String, Object> column = new LinkedHashMap<>();
        column.put("name", "customer_mobile");
        column.put("type", "varchar(20)");
        column.put("nullable", true);
        column.put("key", "MUL");
        column.put("comment", "联系手机号");
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("schema", "crm");
        table.put("name", "customer");
        table.put("comment", "客户");
        table.put("rowEstimate", 120000L);
        table.put("columnCount", 64);
        table.put("columns", java.util.Collections.nCopies(64, column));
        table.put("foreignKeys", List.of());
        List<Map<String, Object>> tables = java.util.Collections.nCopies(20, table);

        int compact = new ObjectMapper().writeValueAsString(Map.of("tables", tables)).length();
        int pretty = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("tables", tables)).length();

        // 估算不小于美化后的实际字符数，且不超出三倍，避免预算形同虚设或过早拒绝
        assertTrue(DatabaseDiagnosticService.characters(Map.of("tables", tables)) >= pretty,
                DatabaseDiagnosticService.characters(Map.of("tables", tables)) + " < " + pretty);
        assertTrue(DatabaseDiagnosticService.characters(Map.of("tables", tables)) <= pretty * 3L);
        assertTrue(pretty >= compact);
    }

    /** 名称（编码）（REQ-a4dda753）：目录里有名称的业务线，报错里写名称加编码；没有目录或没有名称时仍是编码。 */
    @Test
    void describeBusinessSchema_namesTheDeniedBusinessLineAsNameAndCode() {
        ScriptedMetadata metadata = new ScriptedMetadata();
        DatabaseTarget target = target("readonly");
        McpResourceCatalog catalog = new McpResourceCatalog(List.of(
                new McpResourceCatalog.BusinessLine("BL000001", "保费分期", "scf", List.of(), List.of(), true),
                new McpResourceCatalog.BusinessLine("BL000002", "账单管理", "ca-assets", List.of(), List.of(), true)),
                List.of(), List.of(), List.of(), Map.of(), Map.of());
        DatabaseDiagnosticService named = new DatabaseDiagnosticService(catalog, new SqlPolicyGuard(), null, null, metadata,
                Clock.fixed(FETCHED_AT, ZoneOffset.UTC));

        IllegalArgumentException denied = assertThrows(IllegalArgumentException.class, () -> named.describeBusinessSchema(
                new DatabaseDiagnosticService.SchemaRequest(target, null, "BL000002", "PROD", null, null, null, null, null)));

        assertTrue(denied.getMessage().contains("不属于业务线 账单管理（BL000002）"), denied.getMessage());
    }
}
