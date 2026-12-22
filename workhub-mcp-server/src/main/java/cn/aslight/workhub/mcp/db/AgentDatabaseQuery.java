package cn.aslight.workhub.mcp.db;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget.DatabaseProfile;
import cn.aslight.workhub.mcp.security.AgentQueryMasker;
import cn.aslight.workhub.mcp.security.AgentSensitiveFields;
import cn.aslight.workhub.mcp.security.SecretResolver;
import cn.aslight.workhub.mcp.security.SqlPolicyGuard;
import cn.aslight.workhub.mcp.ssh.SshTunnel;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static cn.aslight.workhub.mcp.db.AgentQueryException.Reason.*;

/** 员工专用安全出口。普通 MCP、运维批量和外部审批路径不进入这里。 */
public final class AgentDatabaseQuery {
    private final ObjectMapper json;
    private final McpAuditLogger audit;
    private final SqlPolicyGuard guard = new SqlPolicyGuard();

    public AgentDatabaseQuery(ObjectMapper json, McpAuditLogger audit) {
        this.json = json;
        this.audit = audit;
    }

    public String execute(DatabaseTarget target, DatabaseProfile profile, AgentViewPolicy policy,
                          String input, List<String> extraPatterns, String turnKey, Runnable checkDelivery) {
        long start = System.nanoTime();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("tool", "run_readonly_query");
        event.put("resourceType", "DATABASE");
        event.put("callerType", "DIGITAL_EMPLOYEE");
        event.put("targetKey", target.key());
        event.put("profileKey", profile.key());
        event.put("turnKey", turnKey);
        event.put("environmentCode", target.environmentCode());
        event.put("businessLineCodes", target.businessLineCodes());
        event.put("stage", stage(policy));
        event.put("policyVersion", version(policy));
        event.put("status", "FAILED");
        try {
            AgentQueryMasker masker = new AgentQueryMasker(extraPatterns);
            AgentViewQuery query = plan(input, policy, profile);
            // 不记录任意 SQL、绑定值、驱动异常或查询结果。受限语法的 SQL 已完全参数化。
            if (policy != null) event.put("sqlFingerprint", fingerprint(query.sql()));
            String response;
            // 员工连接用毕即关，禁止普通连接或旧权限的会话在受限查询间复用。
            try (SshTunnel tunnel = SshTunnel.open(target);
                 Connection connection = connect(target, tunnel, policy)) {
                connection.setReadOnly(true);
                if (policy != null) requireView(connection, policy.schema(), query.viewName(), profile.queryTimeoutSeconds());
                try (PreparedStatement statement = connection.prepareStatement(query.sql())) {
                    statement.setQueryTimeout(profile.queryTimeoutSeconds());
                    statement.setMaxRows(DatabaseDiagnosticService.fetchRows(profile));
                    for (int i = 0; i < query.parameters().size(); i++) statement.setObject(i + 1, query.parameters().get(i));
                    try (ResultSet resultSet = statement.executeQuery()) {
                        event.put("executed", true);
                        response = render(resultSet, target.key(), profile, policy, masker, event);
                    }
                }
            }
            checkDelivery.run();
            event.put("status", "SUCCEEDED");
            return response;
        } catch (AgentQueryException ex) {
            event.put("error", ex.reason().name());
            throw ex;
        } catch (SQLException | IOException ex) {
            var reason = policy == null ? QUERY_FAILED : MASKED_SOURCE_REQUIRED;
            event.put("error", reason.name());
            throw new AgentQueryException(reason);
        } catch (RuntimeException ex) {
            event.put("error", MASKING_FAILED.name());
            throw new AgentQueryException(MASKING_FAILED);
        } finally {
            event.put("durationMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            audit.record(event);
        }
    }

    private Connection connect(DatabaseTarget target, SshTunnel tunnel, AgentViewPolicy policy) throws SQLException {
        String url = DatabaseDiagnosticService.jdbcUrl(tunnel.host(), tunnel.port(), target.schema());
        // 专用账号只认服务端已解析的密码，不能再次将密码内容解释成另一份凭据的引用。
        String password = policy == null ? new SecretResolver().resolve(target.password()) : target.password();
        return DriverManager.getConnection(url, target.username(), password);
    }

    private AgentViewQuery plan(String input, AgentViewPolicy policy, DatabaseProfile profile) {
        try {
            int max = DatabaseDiagnosticService.fetchRows(profile);
            if (max <= 0 || profile.queryTimeoutSeconds() <= 0) throw new AgentQueryException(QUERY_NOT_ALLOWED);
            if (policy == null) return new AgentViewQuery(guard.validateReadonly(input, max), List.of(), null);
            var plan = AgentViewQuery.compile(input, policy, max);
            guard.validateReadonly(plan.sql(), max);
            return plan;
        } catch (IllegalArgumentException ex) {
            throw new AgentQueryException(QUERY_NOT_ALLOWED);
        }
    }

    /** 只读元数据校验。同名基表不能作为受限视图使用。 */
    private void requireView(Connection connection, String schema, String view, int timeout) throws SQLException {
        try (var check = connection.prepareStatement(
                "SELECT TABLE_TYPE FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            check.setQueryTimeout(timeout);
            check.setString(1, schema);
            check.setString(2, view);
            try (ResultSet rows = check.executeQuery()) {
                if (!rows.next() || !"VIEW".equals(rows.getString(1)) || rows.next()) {
                    throw new AgentQueryException(MASKED_SOURCE_REQUIRED);
                }
            }
        }
    }

    String render(ResultSet rs, String targetKey, DatabaseProfile profile, AgentViewPolicy policy,
                  AgentQueryMasker masker, Map<String, Object> event) throws SQLException {
        var meta = rs.getMetaData();
        int size = meta.getColumnCount();
        var labels = new ArrayList<String>(size);
        var sources = new ArrayList<String>(size);
        boolean[] origins = new boolean[size];
        var columns = new ArrayList<String>(size);
        for (int i = 1; i <= size; i++) {
            String label = meta.getColumnLabel(i);
            labels.add(label);
            sources.add(meta.getColumnName(i));
            String table = meta.getTableName(i);
            origins[i - 1] = policy != null || table != null && !table.isBlank();
            // 表达式标签可能包含 SQL 字面量。重复标签不允许在 Map 中静默覆盖。
            String name = masker.safeLabel(label) ? label : "column_" + i;
            if (columns.contains(name)) throw new AgentQueryException(QUERY_NOT_ALLOWED);
            columns.add(name);
        }
        var protectedKeys = AgentSensitiveFields.companionKeys(sources);
        protectedKeys.addAll(AgentSensitiveFields.companionKeys(labels));
        boolean[] undisclosed = new boolean[size];
        for (int i = 0; i < size; i++) {
            undisclosed[i] = AgentSensitiveFields.unknownCompanion(sources.get(i), protectedKeys)
                    || AgentSensitiveFields.unknownCompanion(labels.get(i), protectedKeys);
        }
        int budget = profile.maxResultBytes() <= 0 ? 65536 : profile.maxResultBytes();
        List<Map<String, Object>> rows = new ArrayList<>();
        int hidden = 0;
        int lastCells = 0;
        boolean byBytes = false;
        try {
            // 先预留完整外壳。两个截断标志至多一个为 true，比两个 false 少一个字节。
            long bytes = response(targetKey, profile, policy, columns, rows, false, true, 0).length - 1L;
            while (rows.size() < profile.maxRows() && rs.next()) {
                var row = new LinkedHashMap<String, Object>();
                int cells = 0;
                for (int i = 0; i < size; i++) {
                    Object value = rs.getObject(i + 1);
                    Object safe = undisclosed[i] && value != null ? AgentQueryMasker.HIDDEN
                            : masker.mask(labels.get(i), sources.get(i), value, origins[i]);
                    if (AgentQueryMasker.HIDDEN.equals(safe) || AgentQueryMasker.SECRET_VALUE.equals(safe)) cells++;
                    row.put(columns.get(i), safe);
                }
                bytes += json.writeValueAsBytes(row).length + (rows.isEmpty() ? 0 : 1);
                if (bytes + Integer.toString(hidden + cells).length() > budget) {
                    byBytes = true;
                    break;
                }
                rows.add(row);
                lastCells = cells;
                hidden += cells;
            }
            boolean byRows = !byBytes && rows.size() == profile.maxRows() && rs.next();
            // 最终发送的正是计量过的 UTF-8 JSON，超限只减整行，绝不截断安全处理前的字符串。
            byte[] body = response(targetKey, profile, policy, columns, rows, byRows, byBytes, hidden);
            if (body.length > budget && !rows.isEmpty()) {
                rows.removeLast();
                hidden -= lastCells;
                body = response(targetKey, profile, policy, columns, rows, false, true, hidden);
            }
            if (body.length > budget) throw new AgentQueryException(MASKING_FAILED);
            event.put("rowCount", rows.size());
            event.put("hiddenCells", hidden);
            return new String(body, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new AgentQueryException(MASKING_FAILED);
        }
    }

    private byte[] response(String targetKey, DatabaseProfile profile, AgentViewPolicy policy, List<String> columns,
                            List<Map<String, Object>> rows, boolean byRows, boolean byBytes, int hidden) throws IOException {
        var result = Map.of("columns", columns, "rows", rows, "truncatedByRows", byRows,
                "truncatedByBytes", byBytes, "dataMasked", true);
        var masking = Map.of("stage", stage(policy), "policyVersion", version(policy), "hiddenCells", hidden);
        return json.writeValueAsBytes(Map.of("targetKey", targetKey, "profileKey", profile.key(),
                "sql", AgentQueryMasker.HIDDEN, "dataMasked", true, "masking", masking, "result", result));
    }

    private static String stage(AgentViewPolicy policy) {
        return policy == null ? "APPLICATION" : "DATABASE_VIEW";
    }

    private static String version(AgentViewPolicy policy) {
        return policy == null ? "v1" : policy.version();
    }

    private static String fingerprint(String sql) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
