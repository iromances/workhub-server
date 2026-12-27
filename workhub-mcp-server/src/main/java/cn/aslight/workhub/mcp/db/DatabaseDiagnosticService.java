package cn.aslight.workhub.mcp.db;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget.DatabaseProfile;
import cn.aslight.workhub.mcp.security.SecretResolver;
import cn.aslight.workhub.mcp.security.SensitiveDataMasker;
import cn.aslight.workhub.mcp.security.SqlPolicyGuard;
import cn.aslight.workhub.mcp.ssh.SshTunnel;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public class DatabaseDiagnosticService {

    private final McpResourceCatalog catalog;
    private final SqlPolicyGuard sqlPolicyGuard;
    private final SecretResolver secretResolver;
    private final McpAuditLogger auditLogger;
    private final SensitiveDataMasker sensitiveDataMasker;
    private final MetadataSessionFactory metadataSessionFactory;
    private final Clock clock;

    public DatabaseDiagnosticService(McpResourceCatalog catalog,
                                     SqlPolicyGuard sqlPolicyGuard,
                                     SecretResolver secretResolver,
                                     McpAuditLogger auditLogger) {
        this(catalog, sqlPolicyGuard, secretResolver, auditLogger, null, Clock.systemUTC());
    }

    DatabaseDiagnosticService(McpResourceCatalog catalog,
                              SqlPolicyGuard sqlPolicyGuard,
                              SecretResolver secretResolver,
                              McpAuditLogger auditLogger,
                              MetadataSessionFactory metadataSessionFactory,
                              Clock clock) {
        this.catalog = catalog;
        this.sqlPolicyGuard = sqlPolicyGuard;
        this.secretResolver = secretResolver;
        this.auditLogger = auditLogger;
        this.sensitiveDataMasker = new SensitiveDataMasker();
        // 没有替换时走 SSH 隧道加只读连接，与 run_readonly_query 相同。
        this.metadataSessionFactory = metadataSessionFactory == null ? this::jdbcMetadataSession : metadataSessionFactory;
        this.clock = clock;
    }

    public Map<String, Object> describeDatabase(String targetKey, String profileKey) {
        DatabaseTarget target = catalog.requireDatabaseTarget(targetKey);
        DatabaseProfile profile = catalog.requireDatabaseProfile(targetKey, profileKey);
        Instant startedAt = Instant.now();
        try (SshTunnel tunnel = SshTunnel.open(target);
             JdbcConnectionLeaseCache.Lease lease = connection(target, tunnel)) {
            DatabaseMetaData metaData = lease.connection().getMetaData();
            List<Map<String, Object>> tables = new ArrayList<>();
            try (ResultSet tableRs = metaData.getTables(target.schema(), null, "%", new String[]{"TABLE", "VIEW"})) {
                int tableCount = 0;
                while (tableRs.next() && tableCount < Math.min(profile.maxRows(), 200)) {
                    String tableName = tableRs.getString("TABLE_NAME");
                    tables.add(Map.of(
                            "tableName", tableName,
                            "tableType", tableRs.getString("TABLE_TYPE"),
                            "columns", columns(metaData, target.schema(), tableName)
                    ));
                    tableCount++;
                }
            }
            audit("describe_database", target, profile, "SUCCEEDED", null, tables.size(), startedAt, null);
            return Map.of("targetKey", targetKey, "schema", target.schema(), "tables", tables);
        } catch (Exception ex) {
            audit("describe_database", target, profile, "FAILED", null, 0, startedAt, ex);
            throw new IllegalArgumentException("读取数据库结构失败：" + ex.getMessage(), ex);
        }
    }

    public Map<String, Object> explainQuery(String targetKey, String profileKey, String rawSql) {
        String sql = sqlPolicyGuard.validateReadonly(rawSql, fetchRows(catalog.requireDatabaseProfile(targetKey, profileKey)));
        if (!sql.toLowerCase(java.util.Locale.ROOT).startsWith("explain ")) {
            sql = "EXPLAIN " + sql;
        }
        return runQuery("explain_query", targetKey, profileKey, sql);
    }

    public Map<String, Object> runReadonlyQuery(String targetKey, String profileKey, String rawSql) {
        String sql = sqlPolicyGuard.validateReadonly(rawSql, fetchRows(catalog.requireDatabaseProfile(targetKey, profileKey)));
        return runQuery("run_readonly_query", targetKey, profileKey, sql);
    }

    /** 内部批量查询复用连接，保留行数/超时约束，不按外部诊断输出的字节预算截断。 */
    public List<Map<String, Object>> runReadonlyQueries(String targetKey, String profileKey, List<String> rawSqls) {
        DatabaseProfile profile = catalog.requireDatabaseProfile(targetKey, profileKey);
        List<String> sqls = rawSqls.stream()
                .map(rawSql -> sqlPolicyGuard.validateReadonly(rawSql, fetchRows(profile)))
                .toList();
        return runStatements("run_readonly_query", targetKey, profileKey, sqls, false);
    }

    /**
     * 实际向数据库取的行数，比 profile 的上限多取一行。多出的这一行不返回，只用来判断结果有没有被行数上限截断
     * （返回里的 {@code truncatedByRows}）：没有 LIMIT 的查询只补到上限，驱动的 setMaxRows 也会直接丢掉多出来的行，
     * 不多取一行就看不出后面还有没有数据。上限不是正数时原样返回，仍由只读校验拒绝。
     */
    static int fetchRows(DatabaseProfile profile) {
        return profile.maxRows() <= 0 ? profile.maxRows() : profile.maxRows() + 1;
    }

    private Map<String, Object> runQuery(String toolName, String targetKey, String profileKey, String sql) {
        Map<String, Object> result = runStatements(toolName, targetKey, profileKey, List.of(sql), true).getFirst();
        return Map.of(
                "targetKey", targetKey,
                "profileKey", profileKey,
                "sql", truncate(sensitiveDataMasker.maskSql(sql), 1000),
                "dataMasked", true,
                "result", result
        );
    }

    private List<Map<String, Object>> runStatements(String toolName, String targetKey, String profileKey, List<String> sqls,
                                                   boolean limitResultBytes) {
        DatabaseTarget target = catalog.requireDatabaseTarget(targetKey);
        DatabaseProfile profile = catalog.requireDatabaseProfile(targetKey, profileKey);
        Instant startedAt = Instant.now();
        try (SshTunnel tunnel = SshTunnel.open(target);
             JdbcConnectionLeaseCache.Lease lease = connection(target, tunnel)) {
            List<Map<String, Object>> results = new ArrayList<>();
            for (String sql : sqls) {
                Instant statementStartedAt = Instant.now();
                try (Statement statement = lease.connection().createStatement()) {
                    statement.setMaxRows(fetchRows(profile));
                    statement.setQueryTimeout(profile.queryTimeoutSeconds());
                    try (ResultSet resultSet = statement.executeQuery(sql)) {
                        Map<String, Object> result = limitResultBytes
                                ? resultSetToRows(resultSet, profile.maxRows(), profile.maxResultBytes())
                                : resultSetToRows(resultSet, profile.maxRows());
                        int rowCount = ((List<?>) result.get("rows")).size();
                        audit(toolName, target, profile, "SUCCEEDED", sql, rowCount, statementStartedAt, null);
                        results.add(result);
                    }
                } catch (Exception ex) {
                    lease.discard();
                    audit(toolName, target, profile, "FAILED", sql, 0, statementStartedAt, ex);
                    throw new IllegalArgumentException("数据库查询失败：" + safeErrorMessage(ex), ex);
                }
            }
            return results;
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            audit(toolName, target, profile, "FAILED", sqls.getFirst(), 0, startedAt, ex);
            throw new IllegalArgumentException("数据库查询失败：" + safeErrorMessage(ex), ex);
        }
    }

    private JdbcConnectionLeaseCache.Lease connection(DatabaseTarget target, SshTunnel tunnel) throws SQLException {
        String password = secretResolver.resolve(target.password());
        return JdbcConnectionLeaseCache.shared()
                .acquire(jdbcUrl(tunnel.host(), tunnel.port(), target.schema()), target.username(), password);
    }

    static String jdbcUrl(String host, int port, String schema) {
        String databasePath = schema == null || schema.isBlank() ? "/" : "/" + schema;
        return "jdbc:mysql://" + host + ":" + port + databasePath
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=10000&socketTimeout=60000";
    }

    private List<Map<String, Object>> columns(DatabaseMetaData metaData, String schema, String tableName) throws Exception {
        List<Map<String, Object>> columns = new ArrayList<>();
        try (ResultSet columnRs = metaData.getColumns(schema, null, tableName, "%")) {
            while (columnRs.next()) {
                columns.add(Map.of(
                        "columnName", columnRs.getString("COLUMN_NAME"),
                        "typeName", columnRs.getString("TYPE_NAME"),
                        "nullable", columnRs.getInt("NULLABLE") == DatabaseMetaData.columnNullable,
                        "remarks", columnRs.getString("REMARKS") == null ? "" : columnRs.getString("REMARKS")
                ));
            }
        }
        return columns;
    }

    Map<String, Object> resultSetToRows(ResultSet resultSet, int maxRows, int maxBytes) throws Exception {
        return readRows(resultSet, maxRows, maxBytes <= 0 ? 65536 : maxBytes);
    }

    Map<String, Object> resultSetToRows(ResultSet resultSet, int maxRows) throws Exception {
        return readRows(resultSet, maxRows, null);
    }

    /** byteBudget 为 null 表示内部读取不限制结果字节数。 */
    private Map<String, Object> readRows(ResultSet resultSet, int maxRows, Integer byteBudget) throws Exception {
        ResultSetMetaData metaData = resultSet.getMetaData();
        List<String> columns = new ArrayList<>();
        List<String> sourceColumns = new ArrayList<>();
        for (int i = 1; i <= metaData.getColumnCount(); i++) {
            columns.add(metaData.getColumnLabel(i));
            sourceColumns.add(metaData.getColumnName(i));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        long currentBytes = 0;
        boolean truncated = false;
        // 先看条数再取下一行：取满上限后循环外的探测是越过上限的第一次 next()
        while (rows.size() < maxRows) {
            if (!resultSet.next()) break;
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= columns.size(); i++) {
                Object value = resultSet.getObject(i);
                row.put(columns.get(i - 1), sensitiveDataMasker.mask(columns.get(i - 1), sourceColumns.get(i - 1), value));
            }
            if (byteBudget != null) {
                currentBytes += row.toString().getBytes(StandardCharsets.UTF_8).length;
                if (currentBytes > byteBudget) {
                    truncated = true;
                    break;
                }
            }
            rows.add(row);
        }
        // 取满上限时再看一行，还有说明结果被行数上限截断。按字节截断时循环提前退出，取不满上限，不会误判。
        boolean truncatedByRows = !truncated && rows.size() == maxRows && resultSet.next();
        return Map.of(
                "columns", columns,
                "rows", rows,
                "truncatedByBytes", truncated,
                "truncatedByRows", truncatedByRows,
                "dataMasked", true
        );
    }

    // ---- 数据字典（REQ-a365eca5）----

    /** 表清单一次取全后在内存里分页；超过这个数说明范围太大，要求调用方收窄。 */
    static final int SCHEMA_MAX_TABLES = 5_000;
    static final int SCHEMA_MAX_PAGE = 500;
    static final int SCHEMA_MAX_TABLE_ARGUMENTS = 20;
    static final int SCHEMA_RESPONSE_CHARACTERS = 200_000;
    static final Duration SCHEMA_CACHE_TTL = Duration.ofHours(24);
    /** MySQL 不加引号的标识符只允许这些字符。元数据的条件全部按参数绑定，标识符不会拼进语句。 */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_$]{1,64}");
    /** 不限定库名时跳过系统库，它们不是业务表。 */
    private static final String NON_SYSTEM_SCHEMAS =
            "AND t.TABLE_SCHEMA NOT IN ('information_schema', 'mysql', 'performance_schema', 'sys') ";
    private static final String SCHEMA_COLUMNS_SQL = "SELECT COLUMN_NAME AS col_name, ORDINAL_POSITION AS col_pos, "
            + "COLUMN_TYPE AS col_type, IS_NULLABLE AS col_nullable, COLUMN_KEY AS col_key, COLUMN_COMMENT AS col_comment "
            + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
    // 员工通道只读类型名，枚举选项及表列注释中的真实样例不应进入元数据缓存。
    private static final String AGENT_COLUMNS_SQL = "SELECT COLUMN_NAME AS col_name, ORDINAL_POSITION AS col_pos, "
            + "DATA_TYPE AS col_type, IS_NULLABLE AS col_nullable, COLUMN_KEY AS col_key "
            + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
    private static final String SCHEMA_FOREIGN_KEYS_SQL = "SELECT CONSTRAINT_NAME AS fk_name, COLUMN_NAME AS fk_column, "
            + "REFERENCED_TABLE_SCHEMA AS ref_schema, REFERENCED_TABLE_NAME AS ref_table, REFERENCED_COLUMN_NAME AS ref_column "
            + "FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
            + "AND REFERENCED_TABLE_NAME IS NOT NULL ORDER BY CONSTRAINT_NAME, ORDINAL_POSITION";
    /** 两层缓存跨实例共享：目录变化后运行时会重建本服务，缓存不能跟着丢。 */
    private static final SchemaCache SCHEMA_CACHE = new SchemaCache();

    /** 缓存跨实例共享，测试之间要清空。 */
    static void clearSchemaCache() {
        SCHEMA_CACHE.clear();
    }

    public record SchemaRequest(DatabaseTarget target,
                                String profileKey,
                                String businessLineCode,
                                String environmentCode,
                                String schema,
                                String keyword,
                                List<String> tables,
                                Integer offset,
                                Integer limit) {
    }

    record TableMeta(String schema, String name, String type, String comment, Long rowEstimate, long columnCount) {
    }

    record TableDetail(Instant fetchedAt, List<Map<String, Object>> columns, List<Map<String, Object>> foreignKeys) {
    }

    /** 一次调用内的元数据会话：生产环境是 SSH 隧道加只读连接，测试里换成脚本化的结果。 */
    @FunctionalInterface
    interface MetadataSessionFactory {
        MetadataSession open(DatabaseTarget target, DatabaseProfile profile) throws Exception;
    }

    interface MetadataSession extends AutoCloseable {
        List<Map<String, Object>> query(String sql, List<Object> parameters, int maxRows) throws Exception;

        @Override
        void close();
    }

    /**
     * 数据字典：先取表清单，指定了表才取列和外键。只执行服务端固定的元数据语句，不接受调用方的 SQL；
     * 结果分两层缓存在进程内，24 小时过期。cached 为 true 表示这次调用没有执行任何语句。
     */
    public Map<String, Object> describeBusinessSchema(SchemaRequest request) {
        return describeBusinessSchema(request, false);
    }

    public Map<String, Object> describeAgentSchema(SchemaRequest request) {
        return describeBusinessSchema(request, true);
    }

    private Map<String, Object> describeBusinessSchema(SchemaRequest request, boolean employee) {
        DatabaseTarget target = request.target();
        Instant startedAt = Instant.now();
        String profileKey = request.profileKey() == null ? "" : request.profileKey();
        boolean cached = false;
        int returned = 0;
        try {
            DatabaseProfile profile = profile(target, request.profileKey());
            profileKey = profile.key();
            requireOwnership(target, request.businessLineCode(), request.environmentCode());
            String schema = optionalIdentifier(request.schema(), "schema");
            String keyword = keyword(request.keyword());
            List<String> wanted = wantedTables(request.tables());
            if (wanted != null && (keyword != null || request.offset() != null || request.limit() != null)) {
                throw new IllegalArgumentException("指定 tables 时按表返回，不再同时使用 keyword、offset、limit");
            }
            int offset = request.offset() == null ? 0 : request.offset();
            int limit = request.limit() == null ? 200 : request.limit();
            if (offset < 0 || limit < 1 || limit > SCHEMA_MAX_PAGE) {
                throw new IllegalArgumentException("offset 须大于等于 0，limit 允许范围为 1-" + SCHEMA_MAX_PAGE);
            }

            // 缓存键带上连接位置：目标被改指到别的库后，旧缓存自然失效。
            String scope = String.join("\n", employee ? "agent-v1" : "default", target.key(), profile.key(),
                    target.username(), target.host() + ":" + target.port() + "/" + target.schema());
            String listKey = scope + "\n" + (schema == null ? "" : schema);
            Instant now = clock.instant();
            MetadataSession session = null;
            Map<String, Object> response;
            try {
                SchemaCache.Cached entry = fresh(SCHEMA_CACHE.tableList(listKey), now);
                if (entry == null && keyword != null) {
                    entry = fresh(SCHEMA_CACHE.tableList(listKey + "\n" + keyword), now);
                }
                if (entry == null) {
                    session = metadataSessionFactory.open(target, profile);
                    List<TableMeta> all = fetchTables(session, schema, null, employee);
                    if (all.size() > SCHEMA_MAX_TABLES && keyword == null) {
                        throw new IllegalArgumentException("表清单超过 " + SCHEMA_MAX_TABLES
                                + " 张，请用 schema 限定库名，或传 keyword 关键词收窄后重试");
                    }
                    // 清单超限时，带关键词的调用改为在库里过滤，这份清单按关键词单独缓存。
                    boolean narrowed = all.size() > SCHEMA_MAX_TABLES;
                    List<TableMeta> tables = narrowed ? fetchTables(session, schema, keyword, employee) : all;
                    entry = new SchemaCache.Cached(now, tables);
                    SCHEMA_CACHE.putTableList(narrowed ? listKey + "\n" + keyword : listKey, entry);
                } else {
                    cached = true;
                }
                @SuppressWarnings("unchecked") List<TableMeta> tables = (List<TableMeta>) entry.value();
                List<TableMeta> matched = keyword == null ? tables : tables.stream()
                        .filter(table -> containsIgnoreCase(table.name(), keyword) || containsIgnoreCase(table.comment(), keyword))
                        .toList();

                List<Map<String, Object>> items = new ArrayList<>();
                boolean truncated = false;
                if (wanted == null) {
                    int from = Math.min(offset, matched.size());
                    int to = Math.min(offset + limit, matched.size());
                    for (TableMeta table : matched.subList(from, to)) {
                        items.add(summary(table));
                    }
                    truncated = to < matched.size();
                } else {
                    // 每个表名都必须先出现在清单里；不带库名的表名在多个库里都有时让调用方选。
                    for (String name : wanted) {
                        TableMeta table = resolveTable(name, tables, schema);
                        String detailKey = scope + "\n" + table.schema() + "." + table.name();
                        SchemaCache.Cached detail = fresh(SCHEMA_CACHE.tableDetail(detailKey), now);
                        TableDetail details;
                        if (detail == null) {
                            if (session == null) {
                                session = metadataSessionFactory.open(target, profile);
                            }
                            details = fetchDetail(session, table, employee);
                            SCHEMA_CACHE.putTableDetail(detailKey, new SchemaCache.Cached(now, details));
                        } else {
                            details = (TableDetail) detail.value();
                        }
                        cached = cached && detail != null;
                        Map<String, Object> item = summary(table);
                        item.put("columns", details.columns());
                        item.put("foreignKeys", details.foreignKeys());
                        items.add(item);
                    }
                }
                returned = items.size();
                int total = wanted == null ? matched.size() : items.size();
                if (characters(items) > SCHEMA_RESPONSE_CHARACTERS) {
                    throw new IllegalArgumentException(wanted == null
                            ? "结果超过 " + SCHEMA_RESPONSE_CHARACTERS + " 字符，请减小 limit 或用 keyword 收窄"
                            : "结果超过 " + SCHEMA_RESPONSE_CHARACTERS + " 字符，请减少本次指定的表，分批查询");
                }
                response = new LinkedHashMap<>();
                response.put("targetKey", target.key());
                response.put("profileKey", profile.key());
                response.put("schema", schema);
                response.put("fetchedAt", entry.fetchedAt().toString());
                response.put("cached", cached);
                response.put("truncated", truncated);
                response.put("total", total);
                response.put("tables", items);
            } finally {
                if (session != null) {
                    session.close();
                }
            }
            auditSchema(target, profileKey, "SUCCEEDED", returned, cached, startedAt, null);
            return response;
        } catch (IllegalArgumentException ex) {
            RuntimeException failure = employee ? new AgentQueryException(AgentQueryException.Reason.QUERY_NOT_ALLOWED) : ex;
            auditSchema(target, profileKey, "FAILED", returned, cached, startedAt, failure);
            throw failure;
        } catch (Exception ex) {
            if (employee) {
                var failure = new AgentQueryException(AgentQueryException.Reason.QUERY_FAILED);
                auditSchema(target, profileKey, "FAILED", returned, cached, startedAt, failure);
                throw failure;
            }
            auditSchema(target, profileKey, "FAILED", returned, cached, startedAt, ex);
            throw new IllegalArgumentException("读取数据库结构失败：" + safeErrorMessage(ex), ex);
        }
    }

    private DatabaseProfile profile(DatabaseTarget target, String profileKey) {
        List<DatabaseProfile> profiles = target.profiles() == null ? List.of() : target.profiles();
        if (profileKey != null && !profileKey.isBlank()) {
            return profiles.stream().filter(item -> profileKey.equals(item.key())).findFirst().orElseThrow(() ->
                    new IllegalArgumentException("数据库权限 profile 不存在：" + target.key() + "." + profileKey));
        }
        // 默认优先 readonly；目标只配了另一个 profile 时用它，有多个可选时让调用方指定。
        DatabaseProfile selected = profiles.stream().filter(item -> "readonly".equals(item.key())).findFirst().orElseGet(() ->
                profiles.size() == 1 ? profiles.getFirst() : null);
        if (selected == null) {
            throw new IllegalArgumentException("数据库目标 " + target.key() + " 未配置 readonly profile，请用 profileKey 指定："
                    + profiles.stream().map(DatabaseProfile::key).toList());
        }
        return selected;
    }

    /** 目标必须属于所传的业务线与环境；公共资源不对业务线设限。 */
    private void requireOwnership(DatabaseTarget target, String businessLineCode, String environmentCode) {
        boolean publicResource = target.publicResource();
        boolean belongsToLine = businessLineCode != null && target.businessLineCodes() != null
                && target.businessLineCodes().stream().anyMatch(code -> code.equalsIgnoreCase(businessLineCode));
        if (!publicResource && !belongsToLine) {
            throw new IllegalArgumentException("数据库目标 " + target.key() + " 不属于业务线 "
                    + (catalog == null ? businessLineCode : catalog.businessLineLabel(businessLineCode)));
        }
        if (environmentCode == null || !environmentCode.equalsIgnoreCase(target.environmentCode())) {
            throw new IllegalArgumentException("数据库目标 " + target.key() + " 不属于环境 " + environmentCode);
        }
    }

    private static String optionalIdentifier(String value, String field) {
        return value == null || value.isBlank() ? null : identifier(value, field);
    }

    private static String identifier(String value, String field) {
        String trimmed = value == null ? "" : value.trim();
        if (!IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(field + " 只允许字母、数字、下划线和 $，最长 64 个字符");
        }
        return trimmed;
    }

    /** 关键词只用于内存里的匹配（清单超限时按参数绑定到 LIKE），不限定字符，只限长度。 */
    private static String keyword(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > 64) {
            throw new IllegalArgumentException("keyword 最长 64 个字符");
        }
        return trimmed;
    }

    /** 表名可以带库名前缀；每个部分都按标识符校验。 */
    private static List<String> wantedTables(List<String> tables) {
        if (tables == null) {
            return null;
        }
        List<String> wanted = tables.stream().filter(item -> item != null && !item.isBlank()).map(String::trim).toList();
        if (wanted.isEmpty()) {
            return null;
        }
        if (wanted.size() > SCHEMA_MAX_TABLE_ARGUMENTS) {
            throw new IllegalArgumentException("tables 一次最多指定 " + SCHEMA_MAX_TABLE_ARGUMENTS + " 张表");
        }
        for (String name : wanted) {
            int dot = name.indexOf('.');
            identifier(dot < 0 ? name : name.substring(0, dot), "tables 的库名");
            identifier(dot < 0 ? name : name.substring(dot + 1), "tables 的表名");
        }
        return wanted;
    }

    /** LIKE 的通配符在关键词里按字面匹配：用 ! 作转义符。 */
    private static String likePattern(String keyword) {
        return "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private List<TableMeta> fetchTables(MetadataSession session, String schema, String keyword, boolean employee) throws Exception {
        boolean filtered = schema != null;
        boolean narrowed = keyword != null;
        List<Object> parameters = new ArrayList<>();
        if (filtered) {
            parameters.add(schema);
            parameters.add(schema);
        }
        String sql = "SELECT t.TABLE_SCHEMA AS tbl_schema, t.TABLE_NAME AS tbl_name, t.TABLE_TYPE AS tbl_type, "
                + (employee ? "" : "t.TABLE_COMMENT AS tbl_comment, ")
                + "t.TABLE_ROWS AS tbl_rows, c.COLUMN_COUNT AS col_count "
                + "FROM information_schema.TABLES t LEFT JOIN (SELECT TABLE_SCHEMA, TABLE_NAME, COUNT(*) AS COLUMN_COUNT "
                + "FROM information_schema.COLUMNS " + (filtered ? "WHERE TABLE_SCHEMA = ? " : "")
                + "GROUP BY TABLE_SCHEMA, TABLE_NAME) c ON c.TABLE_SCHEMA = t.TABLE_SCHEMA AND c.TABLE_NAME = t.TABLE_NAME "
                + "WHERE t.TABLE_TYPE IN ('BASE TABLE', 'VIEW') " + (filtered ? "AND t.TABLE_SCHEMA = ? " : NON_SYSTEM_SCHEMAS);
        if (narrowed) {
            sql += employee ? "AND t.TABLE_NAME LIKE ? ESCAPE '!' "
                    : "AND (t.TABLE_NAME LIKE ? ESCAPE '!' OR t.TABLE_COMMENT LIKE ? ESCAPE '!') ";
            parameters.add(likePattern(keyword));
            if (!employee) parameters.add(likePattern(keyword));
        }
        sql += "ORDER BY t.TABLE_SCHEMA, t.TABLE_NAME LIMIT " + (SCHEMA_MAX_TABLES + 1);
        List<TableMeta> tables = new ArrayList<>();
        for (Map<String, Object> row : session.query(sql, parameters, SCHEMA_MAX_TABLES + 1)) {
            tables.add(new TableMeta(text(row, "tbl_schema"), text(row, "tbl_name"), text(row, "tbl_type"),
                    employee ? "" : text(row, "tbl_comment"),
                    row.get("tbl_rows") == null ? null : ((Number) row.get("tbl_rows")).longValue(),
                    row.get("col_count") == null ? 0 : ((Number) row.get("col_count")).longValue()));
        }
        return tables;
    }

    private TableDetail fetchDetail(MetadataSession session, TableMeta table, boolean employee) throws Exception {
        List<Map<String, Object>> columns = new ArrayList<>();
        String sql = employee ? AGENT_COLUMNS_SQL : SCHEMA_COLUMNS_SQL;
        for (Map<String, Object> row : session.query(sql, List.of(table.schema(), table.name()), 4096)) {
            Map<String, Object> column = new LinkedHashMap<>();
            column.put("name", row.get("col_name"));
            column.put("type", row.get("col_type"));
            column.put("nullable", "YES".equals(row.get("col_nullable")));
            column.put("key", row.get("col_key") == null ? "" : row.get("col_key"));
            column.put("comment", employee || row.get("col_comment") == null ? "" : row.get("col_comment"));
            columns.add(column);
        }
        List<Map<String, Object>> foreignKeys = new ArrayList<>();
        for (Map<String, Object> row : session.query(SCHEMA_FOREIGN_KEYS_SQL, List.of(table.schema(), table.name()), 1000)) {
            Map<String, Object> foreignKey = new LinkedHashMap<>();
            foreignKey.put("name", row.get("fk_name"));
            foreignKey.put("column", row.get("fk_column"));
            foreignKey.put("referencesSchema", row.get("ref_schema"));
            foreignKey.put("referencesTable", row.get("ref_table"));
            foreignKey.put("referencesColumn", row.get("ref_column"));
            foreignKeys.add(foreignKey);
        }
        return new TableDetail(clock.instant(), columns, foreignKeys);
    }

    private static TableMeta resolveTable(String wanted, List<TableMeta> tables, String schemaFilter) {
        int dot = wanted.indexOf('.');
        String schema = dot < 0 ? null : wanted.substring(0, dot);
        String name = dot < 0 ? wanted : wanted.substring(dot + 1);
        List<TableMeta> matches = tables.stream()
                .filter(table -> table.name().equalsIgnoreCase(name) && (schema == null || table.schema().equalsIgnoreCase(schema)))
                .toList();
        if (matches.isEmpty()) {
            throw new IllegalArgumentException("表不在清单里：" + wanted + (schemaFilter == null ? "" : "（清单已限定在库 " + schemaFilter + "）"));
        }
        if (matches.size() > 1) {
            throw new IllegalArgumentException("表名 " + wanted + " 在多个库里都有，请带上库名：" + matches.stream()
                    .map(table -> table.schema() + "." + table.name()).toList());
        }
        return matches.getFirst();
    }

    private static Map<String, Object> summary(TableMeta table) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("schema", table.schema());
        item.put("name", table.name());
        item.put("type", table.type());
        item.put("comment", table.comment() == null ? "" : table.comment());
        item.put("rowEstimate", table.rowEstimate());
        item.put("columnCount", table.columnCount());
        return item;
    }

    private static SchemaCache.Cached fresh(SchemaCache.Cached entry, Instant now) {
        return entry != null && Duration.between(entry.fetchedAt(), now).compareTo(SCHEMA_CACHE_TTL) < 0 ? entry : null;
    }

    private static boolean containsIgnoreCase(String value, String keyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT));
    }

    private static String text(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /** 渲染前的字符估算：字符串按长度计，每个字段和数组元素另计固定开销（覆盖美化输出时的缩进与引号）。 */
    static long characters(Object value) {
        if (value instanceof Map<?, ?> map) {
            long total = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                total += 36 + characters(entry.getKey()) + characters(entry.getValue());
            }
            return total;
        }
        if (value instanceof List<?> list) {
            long total = 0;
            for (Object item : list) {
                total += 16 + characters(item);
            }
            return total;
        }
        if (value instanceof String text) {
            return text.length();
        }
        return value == null ? 4 : 8;
    }

    private MetadataSession jdbcMetadataSession(DatabaseTarget target, DatabaseProfile profile) throws Exception {
        SshTunnel tunnel = SshTunnel.open(target);
        JdbcConnectionLeaseCache.Lease lease;
        try {
            lease = connection(target, tunnel);
        } catch (SQLException ex) {
            tunnel.close();
            throw ex;
        }
        return new MetadataSession() {
            @Override
            public List<Map<String, Object>> query(String sql, List<Object> parameters, int maxRows) throws Exception {
                try (PreparedStatement statement = lease.connection().prepareStatement(sqlPolicyGuard.validateReadonly(sql, maxRows))) {
                    // 元数据语句由服务端固定并在语句里分页，行数上限按语句自己的需要设置，不占用 profile 的返回行数。
                    statement.setMaxRows(maxRows);
                    statement.setQueryTimeout(profile.queryTimeoutSeconds());
                    for (int index = 0; index < parameters.size(); index++) {
                        statement.setObject(index + 1, parameters.get(index));
                    }
                    try (ResultSet resultSet = statement.executeQuery()) {
                        @SuppressWarnings("unchecked") List<Map<String, Object>> rows =
                                (List<Map<String, Object>>) readRows(resultSet, maxRows, null).get("rows");
                        return rows;
                    }
                } catch (Exception ex) {
                    lease.discard();
                    throw ex;
                }
            }

            @Override
            public void close() {
                try {
                    lease.close();
                } finally {
                    tunnel.close();
                }
            }
        };
    }

    /** 审计只记目标、profile、状态、耗时与是否命中缓存，不记元数据内容。 */
    private void auditSchema(DatabaseTarget target, String profileKey, String status, int tables, boolean cached,
                             Instant startedAt, Exception error) {
        if (auditLogger == null) {
            return;
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("tool", "describe_business_schema");
        fields.put("resourceType", "DATABASE");
        fields.put("businessLineCode", target.businessLineCode());
        fields.put("businessLineCodes", target.businessLineCodes());
        fields.put("environmentCode", target.environmentCode());
        fields.put("targetKey", target.key());
        fields.put("profileKey", profileKey);
        fields.put("status", status);
        fields.put("rowCount", tables);
        fields.put("cached", cached);
        fields.put("durationMillis", Duration.between(startedAt, Instant.now()).toMillis());
        fields.put("error", error == null ? "" : truncate(safeErrorMessage(error), 500));
        auditLogger.record(fields);
    }

    /** 进程内的两层缓存，各最多 20 项，按最近使用淘汰。读取也会更新顺序，所以整体加锁。 */
    static final class SchemaCache {
        static final int MAX_ENTRIES = 20;

        record Cached(Instant fetchedAt, Object value) {
        }

        private final Map<String, Cached> tableLists = new Lru();
        private final Map<String, Cached> tableDetails = new Lru();

        synchronized Cached tableList(String key) {
            return tableLists.get(key);
        }

        synchronized void putTableList(String key, Cached entry) {
            tableLists.put(key, entry);
        }

        synchronized Cached tableDetail(String key) {
            return tableDetails.get(key);
        }

        synchronized void putTableDetail(String key, Cached entry) {
            tableDetails.put(key, entry);
        }

        synchronized void clear() {
            tableLists.clear();
            tableDetails.clear();
        }

        private static final class Lru extends LinkedHashMap<String, Cached> {
            Lru() {
                super(16, 0.75f, true);
            }

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
                return size() > MAX_ENTRIES;
            }
        }
    }
    private void audit(String toolName,
                       DatabaseTarget target,
                       DatabaseProfile profile,
                       String status,
                       String sql,
                       int rows,
                       Instant startedAt,
                       Exception error) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("tool", toolName);
        fields.put("resourceType", "DATABASE");
        fields.put("businessLineCode", target.businessLineCode());
        fields.put("businessLineCodes", target.businessLineCodes());
        fields.put("environmentCode", target.environmentCode());
        fields.put("targetKey", target.key());
        fields.put("profileKey", profile.key());
        fields.put("sqlFingerprint", sql == null ? "" : fingerprint(sql));
        fields.put("sql", sql == null ? "" : truncate(sensitiveDataMasker.maskSql(sql), 1000));
        fields.put("status", status);
        fields.put("rowCount", rows);
        fields.put("durationMillis", Duration.between(startedAt, Instant.now()).toMillis());
        fields.put("error", error == null ? "" : truncate(safeErrorMessage(error), 500));
        auditLogger.record(fields);
    }

    private String safeErrorMessage(Exception error) {
        if (error == null || error.getMessage() == null) {
            return "数据库执行异常";
        }
        return sensitiveDataMasker.maskSql(sensitiveDataMasker.maskText(error.getMessage()));
    }

    private String fingerprint(String sql) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(sql.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return "";
        }
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }
}
