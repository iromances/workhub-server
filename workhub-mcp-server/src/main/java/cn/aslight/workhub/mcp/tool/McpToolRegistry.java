package cn.aslight.workhub.mcp.tool;

import cn.aslight.workhub.mcp.runtime.WorkhubPaths;

import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService;
import cn.aslight.workhub.mcp.security.CommandPolicyGuard;
import cn.aslight.workhub.mcp.security.SecretResolver;
import cn.aslight.workhub.mcp.security.SqlPolicyGuard;
import cn.aslight.workhub.mcp.server.ServerDiagnosticService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * First-version MCP tool registry.
 */
public class McpToolRegistry {

    private final ObjectMapper objectMapper;
    private final Map<String, McpTool> tools = new LinkedHashMap<>();

    private McpToolRegistry(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public static McpToolRegistry firstVersion(McpResourceCatalog catalog, ObjectMapper objectMapper) {
        McpToolRegistry registry = new McpToolRegistry(objectMapper);
        McpAuditLogger auditLogger = McpAuditLogger.defaultLogger(objectMapper);
        DatabaseDiagnosticService databaseService = new DatabaseDiagnosticService(
                catalog,
                new SqlPolicyGuard(),
                new SecretResolver(),
                auditLogger
        );
        ServerDiagnosticService serverService = new ServerDiagnosticService(
                catalog,
                new CommandPolicyGuard(),
                auditLogger
        );
        registry.register("list_mcp_targets", "List business lines, environments, database targets, server targets and, when registered, Kubernetes targets.",
                registry.emptySchema(), ToolAnnotations.readOnly(false), ignored -> registry.targetSummary(catalog));
        registry.register("get_business_line_context", "Get GitLab, system, knowledge, database and server context for a business line.",
                registry.objectSchema("businessLine"), ToolAnnotations.readOnly(false),
                args -> registry.businessLineContext(catalog, registry.requireText(args, "businessLine")));
        registry.register("read_workhub_guide", "读取 WorkHub 内置指引。传 AGENTS.md 或其指向的仓库相对研发规范路径。",
                registry.objectSchema("path"), ToolAnnotations.readOnly(false),
                args -> cn.aslight.workhub.mcp.runtime.WorkhubGuides.read(registry.requireText(args, "path")));
        registry.register("get_knowledge_context", "Get project knowledge-base location and path conventions for a business line.",
                registry.objectSchema("businessLine"), ToolAnnotations.readOnly(false),
                args -> registry.knowledgeContext(catalog, registry.requireText(args, "businessLine")));
        registry.register("run_readonly_query", "Run a guarded read-only SQL query. Row count, result bytes and timeout are limited "
                        + "by the profile; truncatedByRows or truncatedByBytes true in the result means it is incomplete, so narrow "
                        + "the query or page through it instead of treating it as the whole result.",
                registry.objectSchema("targetKey", "profileKey", "sql"), ToolAnnotations.readOnly(true),
                args -> databaseService.runReadonlyQuery(
                        registry.requireText(args, "targetKey"),
                        registry.requireText(args, "profileKey"),
                        registry.requireText(args, "sql")
                ));
        registry.register("get_service_status", "Read status for a whitelisted service on a configured server target.",
                registry.objectSchema("targetKey", "profileKey", "service"), ToolAnnotations.readOnly(true),
                args -> serverService.getServiceStatus(
                        registry.requireText(args, "targetKey"),
                        registry.requireText(args, "profileKey"),
                        registry.requireText(args, "service")
                ));
        registry.register("read_service_logs", "Read recent logs from a whitelisted service or a log file below an allowed directory.",
                registry.typedSchema().requiredText("targetKey").requiredText("profileKey")
                        .optionalText("service").optionalText("logPath").optionalInteger("lines", 1, null).build(),
                ToolAnnotations.readOnly(true),
                args -> serverService.readServiceLogs(
                        registry.requireText(args, "targetKey"),
                        registry.requireText(args, "profileKey"),
                        registry.optionalText(args, "service"),
                        registry.optionalText(args, "logPath"),
                        registry.optionalText(args, "lines")
                ));
        registry.register("search_service_logs", "Search one allowed plain-text or ZIP log file with a fixed string and a bounded match count.",
                registry.typedSchema().requiredText("targetKey").requiredText("profileKey")
                        .requiredText("logPath").requiredText("keyword").optionalInteger("maxMatches", 1, null).build(),
                ToolAnnotations.readOnly(true),
                args -> serverService.searchServiceLogs(
                        registry.requireText(args, "targetKey"),
                        registry.requireText(args, "profileKey"),
                        registry.requireText(args, "logPath"),
                        registry.requireText(args, "keyword"),
                        registry.optionalText(args, "maxMatches")
                ));
        registry.register("list_server_directory", "List files and directories below an explicit allowedLogPaths root. Bounded depth and entries; never follows symbolic links or executes files. Requires existing Python 3 on the target. Other directories require explicit user authorization; never expand the allowlist automatically.",
                registry.typedSchema().requiredText("targetKey").requiredText("profileKey").requiredText("path")
                        .optionalInteger("maxDepth", 1, 3).optionalInteger("maxEntries", 1, 1000).build(),
                ToolAnnotations.readOnly(true),
                args -> serverService.listServerDirectory(
                        registry.requireText(args, "targetKey"), registry.requireText(args, "profileKey"),
                        registry.requireText(args, "path"), registry.optionalText(args, "maxDepth"),
                        registry.optionalText(args, "maxEntries")));
        registry.register("read_server_file", "Read bounded UTF-8 text or a startup script below an explicit allowedLogPaths root. Masks secrets; rejects symbolic links, special files and binary data; never executes the file. Requires existing Python 3 on the target. Other directories require explicit user authorization; never expand the allowlist automatically.",
                registry.typedSchema().requiredText("targetKey").requiredText("profileKey").requiredText("path")
                        .optionalInteger("lines", 1, 2000).optionalInteger("maxBytes", 1, 262144).build(),
                ToolAnnotations.readOnly(true),
                args -> serverService.readServerFile(
                        registry.requireText(args, "targetKey"), registry.requireText(args, "profileKey"),
                        registry.requireText(args, "path"), registry.optionalText(args, "lines"),
                        registry.optionalText(args, "maxBytes")));
        return registry;
    }

    public ArrayNode listTools() {
        ArrayNode nodes = objectMapper.createArrayNode();
        tools.values().forEach(tool -> {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("inputSchema", tool.inputSchema());
            ObjectNode annotations = objectMapper.createObjectNode();
            annotations.put("readOnlyHint", tool.annotations().readOnlyHint());
            annotations.put("destructiveHint", tool.annotations().destructiveHint());
            annotations.put("idempotentHint", tool.annotations().idempotentHint());
            annotations.put("openWorldHint", tool.annotations().openWorldHint());
            node.set("annotations", annotations);
            nodes.add(node);
        });
        return nodes;
    }

    public boolean contains(String name) {
        return tools.containsKey(name);
    }

    public Object call(String name, JsonNode arguments) {
        McpTool tool = tools.get(name);
        if (tool == null) {
            throw new IllegalArgumentException("未知 MCP 工具：" + name);
        }
        return tool.handler().apply(arguments == null ? objectMapper.createObjectNode() : arguments);
    }

    public void register(String name, String description, JsonNode inputSchema, ToolAnnotations annotations,
                         Function<JsonNode, Object> handler) {
        // 入参定义会原样交给模型：关键字类型写错时上游拒收整条请求，注册时就拦下
        McpToolSchemas.requireValid(name, inputSchema);
        tools.put(name, new McpTool(name, description, inputSchema, annotations, handler));
    }

    /** 含数值、布尔或枚举参数的工具用它按真实类型声明入参。 */
    public McpInputSchema typedSchema() {
        return McpInputSchema.of(objectMapper);
    }

    private ObjectNode emptySchema() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        schema.set("properties", objectMapper.createObjectNode());
        return schema;
    }

    private ObjectNode objectSchema(String... requiredFields) {
        return objectSchema(List.of(requiredFields));
    }

    private ObjectNode objectSchema(List<String> requiredFields, String... optionalFields) {
        ObjectNode schema = emptySchema();
        ObjectNode properties = objectMapper.createObjectNode();
        ArrayNode required = objectMapper.createArrayNode();
        for (String field : requiredFields) {
            ObjectNode property = objectMapper.createObjectNode();
            property.put("type", "string");
            properties.set(field, property);
            required.add(field);
        }
        for (String field : optionalFields) {
            ObjectNode property = objectMapper.createObjectNode();
            property.put("type", "string");
            properties.set(field, property);
        }
        schema.set("properties", properties);
        schema.set("required", required);
        return schema;
    }

    private Map<String, Object> targetSummary(McpResourceCatalog catalog) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("businessLines", catalog.businessLines());
        summary.put("environments", catalog.environments());
        summary.put("databaseTargets", catalog.databaseTargets().stream()
                .map(target -> databaseTargetSummary(catalog, target))
                .toList());
        summary.put("serverTargets", catalog.serverTargets().stream()
                .map(target -> serverTargetSummary(catalog, target))
                .toList());
        summary.put("knowledge", catalog.knowledge());
        summary.put("gitlab", catalog.gitlab());
        return kubernetesSection(summary, catalog);
    }

    /** 有登记 K8s 目标时才带这一段，没有登记的部署输出与原来一致。K8s 工具本身由运行时注册：要按 clusterId 解密令牌。 */
    public static Map<String, Object> kubernetesSection(Map<String, Object> target, McpResourceCatalog catalog) {
        return kubernetesSection(target, catalog.kubernetesTargets());
    }

    public static Map<String, Object> kubernetesSection(Map<String, Object> target,
                                                        List<McpResourceCatalog.KubernetesTarget> targets) {
        if (!targets.isEmpty()) {
            target.put("kubernetesTargets", targets.stream().map(McpToolRegistry::kubernetesTargetSummary).toList());
        }
        return target;
    }

    public static Map<String, Object> kubernetesTargetSummary(McpResourceCatalog.KubernetesTarget target) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("key", target.key());
        summary.put("clusterId", target.clusterId());
        summary.put("clusterName", target.clusterName());
        summary.put("businessLineCodes", target.businessLineCodes());
        summary.put("environmentCode", target.environmentCode());
        summary.put("name", target.name());
        summary.put("namespace", target.namespace());
        summary.put("workloads", target.workloads());
        summary.put("profiles", target.profiles().stream().map(McpResourceCatalog.KubernetesProfile::key).toList());
        return summary;
    }

    private Map<String, Object> businessLineContext(McpResourceCatalog catalog, String businessLine) {
        McpResourceCatalog.BusinessLine matched = findBusinessLine(catalog, businessLine);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("businessLine", businessLineSummary(matched));
        context.put("gitlab", gitlabContext(catalog, matched));
        context.put("knowledge", knowledgeContext(catalog, matched.code()));
        context.put("databaseTargets", catalog.databaseTargets().stream()
                .filter(target -> target.publicResource() || matchesBusinessLine(target.businessLineCodes(), matched))
                .map(target -> databaseTargetSummary(catalog, target))
                .toList());
        context.put("serverTargets", catalog.serverTargets().stream()
                .filter(target -> target.publicResource() || matchesBusinessLine(target.businessLineCodes(), matched))
                .map(target -> serverTargetSummary(catalog, target))
                .toList());
        kubernetesSection(context, catalog.kubernetesTargets().stream()
                .filter(target -> matchesBusinessLine(target.businessLineCodes(), matched))
                .toList());
        return context;
    }

    private Map<String, Object> knowledgeContext(McpResourceCatalog catalog, String businessLine) {
        Map<String, Object> context = new LinkedHashMap<>(catalog.knowledge());
        var line = catalog.businessLines().stream()
                .filter(item -> businessLine.equals(item.code()) || businessLine.equals(item.name())).findFirst();
        var root = WorkhubPaths.businessLineArchive(context, line.map(McpResourceCatalog.BusinessLine::code).orElse(businessLine),
                line.map(McpResourceCatalog.BusinessLine::name).orElse(businessLine));
        if (root != null) context.put("businessLineWikiRoot", root.toString());
        return context;
    }

    private Map<String, Object> gitlabContext(McpResourceCatalog catalog, McpResourceCatalog.BusinessLine businessLine) {
        Map<String, Object> context = new LinkedHashMap<>(catalog.gitlab());
        context.put("gitlabGroupName", businessLine.gitlabGroupName());
        if (businessLine.gitlabGroupName() != null && !businessLine.gitlabGroupName().isBlank()) {
            context.put("codeWorkspaceRoot", WorkhubPaths.namespace(WorkhubPaths.repositories(catalog.knowledge()), businessLine.gitlabGroupName().trim()).toString());
        }
        return context;
    }

    private McpResourceCatalog.BusinessLine findBusinessLine(McpResourceCatalog catalog, String businessLine) {
        String normalized = normalizeText(businessLine);
        return catalog.businessLines().stream()
                .filter(item -> normalized.equals(normalizeText(item.code()))
                        || normalized.equals(normalizeText(item.name()))
                        || normalized.equals(normalizeText(item.gitlabGroupName())))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("业务线不存在：" + businessLine));
    }

    private boolean matchesBusinessLine(List<String> values, McpResourceCatalog.BusinessLine businessLine) {
        List<String> aliases = List.of(
                nullToEmpty(businessLine.code()),
                nullToEmpty(businessLine.name()),
                nullToEmpty(businessLine.gitlabGroupName())
        ).stream()
                .map(this::normalizeText)
                .filter(value -> !value.isBlank())
                .toList();
        if (aliases.isEmpty()) {
            return false;
        }
        return values.stream()
                .map(this::normalizeText)
                .filter(value -> !value.isBlank())
                .anyMatch(aliases::contains);
    }

    private Map<String, Object> businessLineSummary(McpResourceCatalog.BusinessLine businessLine) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("code", businessLine.code());
        summary.put("name", businessLine.name());
        summary.put("gitlabGroupName", businessLine.gitlabGroupName());
        summary.put("involvedSystems", businessLine.involvedSystems());
        summary.put("globalSystems", businessLine.globalSystems());
        summary.put("enabled", businessLine.enabled());
        return summary;
    }

    private Map<String, Object> databaseTargetSummary(McpResourceCatalog catalog, McpResourceCatalog.DatabaseTarget target) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("key", target.key());
        summary.put("publicResource", target.publicResource());
        summary.put("featureTags", target.featureTags());
        summary.put("businessLineCode", target.businessLineCode());
        summary.put("businessLineCodes", target.businessLineCodes());
        summary.put("businessLineLabel", catalog.businessLineLabel(target.businessLineCode()));
        summary.put("businessLineLabels", catalog.businessLineLabels(target.businessLineCodes()));
        summary.put("environmentCode", target.environmentCode());
        summary.put("name", target.name());
        summary.put("systemName", target.systemName());
        summary.put("systemNames", target.systemNames());
        summary.put("schema", target.schema());
        summary.put("profiles", target.profiles().stream().map(McpResourceCatalog.DatabaseTarget.DatabaseProfile::key).toList());
        return summary;
    }

    private Map<String, Object> serverTargetSummary(McpResourceCatalog catalog, McpResourceCatalog.ServerTarget target) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("key", target.key());
        summary.put("publicResource", target.publicResource());
        summary.put("featureTags", target.featureTags());
        summary.put("businessLineCode", target.businessLineCode());
        summary.put("businessLineCodes", target.businessLineCodes());
        summary.put("businessLineLabel", catalog.businessLineLabel(target.businessLineCode()));
        summary.put("businessLineLabels", catalog.businessLineLabels(target.businessLineCodes()));
        summary.put("environmentCode", target.environmentCode());
        summary.put("name", target.name());
        summary.put("systemName", target.systemName());
        summary.put("systemNames", target.systemNames());
        summary.put("allowedServices", target.allowedServices());
        summary.put("allowedLogPaths", target.allowedLogPaths());
        summary.put("profiles", target.profiles().stream().map(McpResourceCatalog.ServerTarget.ServerProfile::key).toList());
        return summary;
    }

    private String requireText(JsonNode node, String field) {
        String value = optionalText(node, field);
        if (value == null) {
            throw new IllegalArgumentException("MCP 工具参数缺少字段：" + field);
        }
        return value;
    }

    private String optionalText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.path(field).asText();
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String normalizeText(String value) {
        return value == null ? "" : value.trim().toLowerCase();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private record McpTool(String name,
                           String description,
                           JsonNode inputSchema,
                           ToolAnnotations annotations,
                           Function<JsonNode, Object> handler) {
    }
}
