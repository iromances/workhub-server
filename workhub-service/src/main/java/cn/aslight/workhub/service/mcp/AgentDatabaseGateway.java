package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.DatabaseTarget;
import cn.aslight.workhub.mcp.db.AgentDatabaseQuery;
import cn.aslight.workhub.mcp.db.AgentQueryException;
import cn.aslight.workhub.mcp.db.AgentViewPolicy;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService.SchemaRequest;
import cn.aslight.workhub.mcp.security.AgentQueryMasker;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentMcpAuthentication;
import cn.aslight.workhub.service.agent.AgentRunStore;
import cn.aslight.workhub.service.agent.AgentToolContext;
import cn.aslight.workhub.service.agent.AgentTurnKey;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static cn.aslight.workhub.mcp.db.AgentQueryException.Reason.*;

/** 只在本次请求内选择授权的数据库连接。不能把首个调用者或其连接捕获在全局工具注册表里。 */
@Service
public class AgentDatabaseGateway {
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final AgentMcpAuthentication authentication;
    private final AgentRunStore runs;
    private final AgentAccessService access;
    private final AgentDatabaseSettings settings;
    private final Environment environment;
    private final McpGovernanceConfigService governance;
    private final McpAuditLogger audit;
    private final AgentDatabaseQuery query;

    @Autowired
    public AgentDatabaseGateway(AgentMcpAuthentication authentication, AgentRunStore runs, AgentAccessService access,
                                AgentDatabaseSettings settings, Environment environment, McpGovernanceConfigService governance) {
        this(authentication, runs, access, settings, environment, governance, McpAuditLogger.defaultLogger(JSON));
    }

    AgentDatabaseGateway(AgentMcpAuthentication authentication, AgentRunStore runs, AgentAccessService access,
                         AgentDatabaseSettings settings, Environment environment, McpGovernanceConfigService governance,
                         McpAuditLogger audit) {
        this.authentication = authentication;
        this.runs = runs;
        this.access = access;
        this.settings = settings;
        this.environment = environment;
        this.governance = governance;
        this.audit = audit;
        this.query = new AgentDatabaseQuery(JSON, audit);
    }

    public McpResourceCatalog visible(McpCallerContext caller, String turn, McpResourceCatalog catalog) {
        var context = context(caller, turn);
        // 同一目录可能有多个目标属于同一范围。本次发现只查一次，不在调用间复用授权。
        Map<AgentScope, Boolean> permissions = new HashMap<>();
        List<DatabaseTarget> visible = new ArrayList<>();
        for (DatabaseTarget target : catalog.databaseTargets()) {
            try {
                var binding = resolve(context, target, permissions);
                visible.add(binding.discovery());
            } catch (AgentQueryException ignored) {
                // 未授权或未配置完整的目标不出现在任何数据库发现入口。
            } catch (RuntimeException ex) {
                throw new AgentQueryException(AGENT_ACCESS_DENIED);
            }
        }
        return new McpResourceCatalog(catalog.businessLines(), catalog.environments(), visible,
                catalog.serverTargets(), catalog.knowledge(), catalog.gitlab(), catalog.kubernetesTargets());
    }

    /** 只核对目录、授权与绑定，不执行 SQL，不创建连接。 */
    int availableCount(AgentToolContext context, McpResourceCatalog catalog, String targetKey) {
        int count = 0;
        var permissions = new HashMap<AgentScope,Boolean>();
        for (var target : catalog.databaseTargets()) {
            if (targetKey != null && !target.key().equals(targetKey)) continue;
            try {
                resolve(context, target, permissions);
                count++;
            } catch (AgentQueryException unavailable) {
                if (targetKey != null) return 0;
            }
        }
        return count;
    }

    public String execute(McpCallerContext caller, String turn, Supplier<McpResourceCatalog> catalog,
                          String targetKey, String profileKey, String sql) {
        Binding binding;
        List<String> patterns;
        try {
            if (!"readonly".equals(profileKey)) throw new AgentQueryException(AGENT_ACCESS_DENIED);
            binding = current(caller, turn, catalog, targetKey);
            patterns = governance.employeeMaskPatterns();
        } catch (RuntimeException ex) {
            var failure = ex instanceof AgentQueryException safe ? safe : new AgentQueryException(MASKING_FAILED);
            audit.record(Map.of("tool", "run_readonly_query", "resourceType", "DATABASE", "status", "DENIED",
                    "error", failure.reason().name(), "callerType", "DIGITAL_EMPLOYEE"));
            throw failure;
        }
        return query.execute(binding.target(), binding.target().profiles().getFirst(), binding.policy(), sql, patterns,
                AgentTurnKey.of(turn), () -> {
                    checkBinding(caller, turn, catalog, binding);
                    if (!patterns.equals(governance.employeeMaskPatterns())) throw new AgentQueryException(MASKING_FAILED);
                });
    }

    public Map<String, Object> describe(McpCallerContext caller, String turn, Supplier<McpResourceCatalog> catalog,
                                        SchemaRequest request, DatabaseDiagnosticService database) {
        String targetKey = request.target().key();
        Binding binding = current(caller, turn, catalog, targetKey);
        if (!binding.discovery().equals(request.target())
                || request.profileKey() != null && !"readonly".equals(request.profileKey())
                || !binding.target().businessLineCodes().contains(request.businessLineCode())
                || !binding.target().environmentCode().equalsIgnoreCase(request.environmentCode())) {
            throw new AgentQueryException(AGENT_ACCESS_DENIED);
        }
        Map<String, Object> result;
        if (binding.policy() != null) {
            boolean ok = false;
            try {
                result = AgentViewDictionary.describe(binding.policy(), request);
                if (JSON.valueToTree(result).toString().length() > 200_000) throw new AgentQueryException(QUERY_NOT_ALLOWED);
                checkBinding(caller, turn, catalog, binding);
                ok = true;
            } finally {
                audit.record(Map.of("tool", "describe_business_schema", "resourceType", "DATABASE",
                        "targetKey", targetKey, "profileKey", "readonly", "cached", false, "stage", "DATABASE_VIEW",
                        "policyVersion", binding.policy().version(), "status", ok ? "SUCCEEDED" : "FAILED"));
            }
        } else {
            // 元数据中也可能含自由文本或带真实样本的枚举定义，不能把注释当成安全字段。
            var patterns = governance.employeeMaskPatterns();
            var masker = new AgentQueryMasker(patterns);
            var authorized = new SchemaRequest(binding.target(), "readonly", request.businessLineCode(),
                    request.environmentCode(), request.schema(), request.keyword(), request.tables(), request.offset(), request.limit());
            result = new LinkedHashMap<>(database.describeAgentSchema(authorized));
            result.put("tables", safeDictionary(result.get("tables"), masker));
            checkBinding(caller, turn, catalog, binding);
            if (!patterns.equals(governance.employeeMaskPatterns())) throw new AgentQueryException(MASKING_FAILED);
        }
        return result;
    }

    private void checkBinding(McpCallerContext caller, String turn, Supplier<McpResourceCatalog> catalog, Binding binding) {
        if (!binding.equals(current(caller, turn, catalog, binding.target().key()))) {
            throw new AgentQueryException(AGENT_ACCESS_DENIED);
        }
    }

    private Object safeDictionary(Object value, AgentQueryMasker masker) {
        if (value instanceof List<?> list) return list.stream().map(item -> safeDictionary(item, masker)).toList();
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, field) -> copy.put(key.toString(), "comment".equals(key)
                    ? "" : safeDictionary(field, masker)));
            return copy;
        }
        if (value instanceof String text && (text.contains("'") || text.contains("\""))) return AgentQueryMasker.HIDDEN;
        // 字段来自固定的元数据查询，值是表名、列名或类型，不按业务表的姓名列解释 "name"。
        return masker.mask("metadata", "metadata", value);
    }

    private AgentToolContext context(McpCallerContext caller, String turn) {
        try {
            var active = authentication.requireActive(caller, turn);
            var context = runs.toolContext(active.id());
            if (!context.agentId().equals(active.agentId())) throw new AgentQueryException(AGENT_ACCESS_DENIED);
            return context;
        } catch (RuntimeException ex) {
            throw new AgentQueryException(AGENT_ACCESS_DENIED);
        }
    }

    private Binding current(McpCallerContext caller, String turn, Supplier<McpResourceCatalog> catalog, String key) {
        var context = context(caller, turn);
        var targets = catalog.get().databaseTargets().stream().filter(t -> t.key().equals(key)).toList();
        if (targets.size() != 1) throw new AgentQueryException(AGENT_ACCESS_DENIED);
        return resolve(context, targets.getFirst(), new HashMap<>());
    }

    private Binding resolve(AgentToolContext context, DatabaseTarget target, Map<AgentScope, Boolean> permissions) {
        var profiles = target.profiles().stream().filter(p -> "readonly".equals(p.key())).toList();
        if (profiles.size() != 1) throw new AgentQueryException(AGENT_ACCESS_DENIED);
        var source = settings.resolve(target);
        var lines = source == null ? target.businessLineCodes() : List.of(source.businessLineCode());
        var authorized = context.spec().scopes().stream()
                .filter(scope -> scope.environmentCode().equalsIgnoreCase(target.environmentCode()))
                .filter(scope -> (source == null && target.publicResource()) || lines.contains(scope.businessLineCode()))
                .filter(scope -> permissions.computeIfAbsent(scope, key -> permitted(context, key)))
                .map(AgentScope::businessLineCode).distinct().toList();
        // 对多业务线共享的普通账号，无法靠 SQL 识别行的业务归属，须具备整个目标的范围。
        if (authorized.isEmpty() || !target.publicResource() && !authorized.containsAll(lines)) {
            throw new AgentQueryException(AGENT_ACCESS_DENIED);
        }
        var policy = source == null ? null : source.policy();
        String password = source == null ? target.password() : viewPassword(source);
        List<String> tags = new ArrayList<>(target.featureTags());
        if (source != null && tags.stream().noneMatch(AgentDatabaseSettings.TAG::equalsIgnoreCase)) {
            tags.add(AgentDatabaseSettings.TAG);
        }
        var effective = new DatabaseTarget(target.key(), false, tags, authorized.getFirst(), authorized,
                target.environmentCode(), target.name(), target.systemName(), target.systemNames(), target.host(), target.port(),
                source == null ? target.schema() : policy.schema(), source == null ? target.username() : source.username(),
                password, target.sshTunnel(), profiles);
        return new Binding(effective, policy);
    }

    private String viewPassword(AgentDatabaseSettings.Source source) {
        try {
            String password = environment.getProperty(source.passwordEnv());
            if (password != null && !password.isBlank()) return password;
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            // 属性源异常可能包含原始值或占位符，不带给 MCP 调用方。
        }
        throw new AgentQueryException(MASKED_SOURCE_REQUIRED);
    }

    private boolean permitted(AgentToolContext context, AgentScope scope) {
        try {
            access.requireScope(context, scope);
            return true;
        } catch (org.springframework.security.access.AccessDeniedException | IllegalArgumentException ex) {
            return false;
        }
    }

    private record Binding(DatabaseTarget target, AgentViewPolicy policy) {
        DatabaseTarget discovery() {
            return new DatabaseTarget(target.key(), false, target.featureTags(), target.businessLineCode(),
                    target.businessLineCodes(), target.environmentCode(), target.name(), target.systemName(),
                    target.systemNames(), null, 0, target.schema(), null, null, null, target.profiles());
        }

        @Override public String toString() { return "员工查询授权"; }
    }
}
