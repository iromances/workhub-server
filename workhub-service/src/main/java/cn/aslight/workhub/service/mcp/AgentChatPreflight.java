package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentToolContext;
import cn.aslight.workhub.service.agent.PlatformAgentToolPolicy;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import java.util.regex.Pattern;

/** 仅从明确的动作请求中提取必要能力，不把示例、引文或单独出现的工具名当作授权依据。 */
@Service
public class AgentChatPreflight {
    private static final Pattern COMMAND = Pattern.compile(
            "^(?:请帮我|帮我|请|先|必须|需要|然后|再|同时|并且|并|使用|执行|调用|通过|直接|现在|要|去|[0-9]+[.、] *)*+"
            + "(查询业务数据|查库|查询数据库|查数据库|核对数据库|run_readonly_query|检索业务日志|查询日志|查日志|search_business_logs|"
            + "(?:建立|创建)(?:一个|个)?(?:持续的?|定时)?监[控测]|调整定时|update_schedule|(?:运行|启动)(?:一次)?(?:业务)?监测|一次(?:业务)?监测|run_business_monitor|发送企微通知|send_wecom_robot_markdown)");
    private static final Pattern TARGET = Pattern.compile("\\btargetKey\\s*[:=]\\s*[\"']?([\\w.-]+)");
    private final PlatformAgentToolPolicy policy;
    private final AgentDatabaseGateway databases;
    private final McpResourceService resources;
    private final AgentAccessService access;
    private final ObjectMapper json;
    private final McpRuntimeService runtime;

    public AgentChatPreflight(PlatformAgentToolPolicy policy, AgentDatabaseGateway databases,
                              McpResourceService resources, AgentAccessService access, ObjectMapper json,
                              @Lazy McpRuntimeService runtime) {
        this.policy = policy;
        this.databases = databases;
        this.resources = resources;
        this.access = access;
        this.json = json;
        this.runtime = runtime;
    }

    private record Request(String tool, boolean optional, String target) {}

    private static List<Request> parse(String text) {
        var tools = new ArrayList<Request>();
        boolean fenced = false;
        for (String line : text.lines().map(String::strip).toList()) {
            if (line.startsWith("\u0060\u0060\u0060")) { fenced = !fenced; continue; }
            if (fenced || line.startsWith(">") || line.endsWith("？") || line.endsWith("?")) continue;
            for (String clause : line.split("[，,。；;]")) {
                String phrase = clause.strip();
                String actionText = phrase.replaceFirst("^(?:可选|如有权限|有权限再)[：: ]*", "");
                var match = COMMAND.matcher(actionText);
                if (!match.find()) continue;
                String action = match.group(1);
                String tool = switch (action) {
                    case "检索业务日志", "查询日志", "查日志", "search_business_logs" -> "search_business_logs";
                    case "run_business_monitor" -> "run_business_monitor";
                    case "发送企微通知", "send_wecom_robot_markdown" -> "send_wecom_robot_markdown";
                    case "查询业务数据", "查库", "查询数据库", "查数据库", "核对数据库", "run_readonly_query" -> "run_readonly_query";
                    default -> action.startsWith("运行") || action.startsWith("启动") || action.startsWith("一次")
                            ? "run_business_monitor" : "update_schedule";
                };
                var target = TARGET.matcher(actionText);
                boolean optional = !phrase.equals(actionText) && isRead(tool);
                tools.add(new Request(tool, optional, target.find() ? target.group(1) : null));
            }
        }
        return tools;
    }

    private static boolean isRead(String name) {
        return "run_readonly_query".equals(name) || "search_business_logs".equals(name);
    }

    static Set<String> required(String text) {
        var result = new LinkedHashSet<String>();
        for (var request : parse(text)) if (!request.optional()) result.add(request.tool());
        return result;
    }

    /** 只有用户明确标为可选、且另有独立必需读取时，才允许继续那一项读取。 */
    public static Set<String> remainingReads(String text, String denied) {
        var required = required(text);
        if (!isRead(denied) || required.isEmpty() || required.contains(denied)
                || !required.stream().allMatch(AgentChatPreflight::isRead)) return Set.of();
        return parse(text).stream().anyMatch(r -> r.optional() && r.tool().equals(denied)) ? required : Set.of();
    }

    public String check(AgentToolContext context, String text) {
        var required = required(text);
        if (required.isEmpty()) return null;
        try {
            access.requireRunAuthorization(context);
            var allowed = policy.restrictedFor(context.agentId(), context.requestedBy());
            if (allowed.isPresent() && !allowed.get().containsAll(required))
                return "本次任务需要当前账号未获授权的操作。请联系数字员工归属人或管理员检查授权。";
            if (required.contains("run_readonly_query")) {
                var targets = parse(text).stream().filter(r -> !r.optional() && r.tool().equals("run_readonly_query"))
                        .map(Request::target).distinct().toList();
                var catalog = json.convertValue(resources.catalog(), McpResourceCatalog.class);
                for (String target : targets) {
                    int count = databases.availableCount(context, catalog, target);
                    if (count == 0) return "业务数据查询未通过访问校验。请核对业务线、环境和只读数据源授权。";
                    if (count > 1) return "请先明确要查询的只读数据源（targetKey），本次未发起业务操作。";
                }
            }
            if (required.contains("update_schedule")) access.requireScheduleAccess(context);
            if (required.contains("run_business_monitor"))
                access.requireExecution(context, "monitor.scenario.execute", Set.of("ops:accounting:run", "ops:accounting:manage"));
            if (required.contains("search_business_logs") && context.spec().scopes().isEmpty())
                return "本次任务没有可用的日志查询范围。请核对业务线和环境授权。";
            // 业务授权通过也未必已装配必需的工具。仅核对注册表，不探测业务目标。
            var registry = runtime.registry();
            if (!required.stream().allMatch(registry::contains))
                return "本次任务需要的工具暂不可用，未发起业务操作。请管理员检查数字员工的工具配置。";
            return null;
        } catch (AccessDeniedException denied) {
            return "本次任务所需操作未获授权。请联系数字员工归属人或管理员检查权限。";
        } catch (RuntimeException unavailable) {
            return "未能完成访问校验，未发起业务操作。请管理员核对授权和资源配置。";
        }
    }
}
