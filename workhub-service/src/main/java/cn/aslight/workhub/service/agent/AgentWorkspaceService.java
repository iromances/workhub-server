package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.service.ai.AiPromptTemplateRenderer;
import cn.aslight.workhub.service.ai.AiUseCaseConfigService;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.system.DictService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 数字员工工位目录（REQ-5e0a9e11）：每位员工一个固定子目录，承载 CLI 工作区、存储与日志；
 * {@code AGENTS.md} 由 agent.chat.context 场景渲染（渲染结果即工位指引，也是回放提示词的上下文段）。
 * 根目录由 {@code workhub.agent.workspace-root} 配置，默认 WorkHub 运行用户的 ~/.workhub/agent-workspaces。
 */
@Service
public class AgentWorkspaceService {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolGradingSettings grading;

    private static final Logger log = LoggerFactory.getLogger(AgentWorkspaceService.class);
    private final AiUseCaseConfigService aiUseCaseConfigService;
    private final AiPromptTemplateRenderer promptRenderer;
    private final AgentPlatformGuide platformGuide;
    private final AgentAccessService access;
    private final ObjectMapper json;
    private final Path root;

    public AgentWorkspaceService(AiUseCaseConfigService aiUseCaseConfigService, AiPromptTemplateRenderer promptRenderer,
                                 AgentPlatformGuide platformGuide, AgentAccessService access,
                                 ObjectMapper json,
                                 @Value("${workhub.agent.workspace-root:~/.workhub/agent-workspaces}") String configuredRoot) {
        this.aiUseCaseConfigService = aiUseCaseConfigService;
        this.promptRenderer = promptRenderer;
        this.platformGuide = platformGuide;
        this.access = access;
        this.json = json;
        this.root = expand(Path.of(configuredRoot));
    }

    /** REQ-2f35ccc2：组织关系段按需装配；未配置时指引与原来逐字一致（测试与裁剪组装不受影响）。 */
    private AgentOrganizationService organization;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    public void setOrganization(AgentOrganizationService organization) { this.organization = organization; }

    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) { this.businessLineNames = businessLineNames; }

    /** 岗位字典（REQ-33693caf）：把岗位编码翻成名称；未装配（测试与裁剪组装）或字典里查不到时用编码。 */
    private DictService dicts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDicts(DictService dicts) { this.dicts = dicts; }

    /** 员工工位根目录（{root}/{agentId}）；不存在时重建，含 work/、storage/、logs/ 三个子目录。 */
    public Path ensureWorkspace(String agentId) {
        Path workspace = root.resolve(agentId);
        for (String directory : List.of("", "work", "storage", "logs")) {
            try {
                Files.createDirectories(workspace.resolve(directory));
            } catch (IOException ex) {
                throw new IllegalStateException("无法创建数字员工工位目录: " + workspace.resolve(directory), ex);
            }
        }
        return workspace;
    }

    /** 工位根目录（测试与后续任务推导存储/日志子目录用），不触发创建。 */
    public Path workspaceRoot(String agentId) {
        return root.resolve(agentId);
    }

    /**
     * 渲染并按需写入工位 {@code AGENTS.md}：内容与现有文件一致时不重写（保持 CLI 侧文件时间戳稳定）。
     * 渲染只用 agent.chat.context 的白名单变量，缺变量或残留占位时由渲染器抛错（不落半成品文件）。
     */
    public Path writeAgentsMd(AgentDefinitionEntity agent) {
        return writeAgentsMd(agent.id(), renderAgentsMd(agent));
    }

    /** 一轮只渲染一次，工位文件和首轮或回放提示词共用同一份文本，不跨轮缓存授权或配置。 */
    String prepareAgentsMd(AgentDefinitionEntity agent, AgentToolContext context, AgentPlatformGuide.Channel channel) {
        var current = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        var allowed = Set.copyOf(scopes(current));
        var effective = context.spec().scopes().stream()
                .filter(context.configuration()::allowsScope)
                .filter(allowed::contains)
                .distinct().toList();
        boolean allEnabled = unrestricted(current) && unrestricted(context.configuration()) && effective.size() == allowed.size();
        String rendered = renderAgentsMd(current, effective, allEnabled, channel, agent.id(), context.runId());
        writeAgentsMd(agent.id(), rendered);
        return rendered;
    }

    private Path writeAgentsMd(String agentId, String rendered) {
        Path target = ensureWorkspace(agentId).resolve("AGENTS.md");
        try {
            if (Files.isRegularFile(target) && rendered.equals(Files.readString(target, StandardCharsets.UTF_8))) {
                return target;
            }
            Files.writeString(target, rendered, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("无法写入工位 AGENTS.md: " + target, ex);
        }
        return target;
    }

    /** 渲染工位指引文本：变量白名单 agentName、agentInstructions（员工描述）、scopeSummary、platformGuide、positionSection（岗位说明段）。 */
    public String renderAgentsMd(AgentDefinitionEntity agent) {
        var configuration = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        return renderAgentsMd(configuration, scopes(configuration), unrestricted(configuration), AgentPlatformGuide.Channel.CLI_WITH_MCP,
                agent.id(), null);
    }

    private String renderAgentsMd(AgentConfiguration configuration, List<AgentScope> scopes, boolean allEnabled,
                                  AgentPlatformGuide.Channel channel, String agentId, String runId) {
        var template = aiUseCaseConfigService.requireEnabledByCode(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT);
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("agentName", configuration.name());
        variables.put("agentInstructions", configuration.description() == null ? "" : configuration.description());
        variables.put("scopeSummary", scopeSummary(scopes, allEnabled));
        variables.put("platformGuide", platformGuide.guide(scopes, channel));
        variables.put("positionSection", positionSection(configuration));
        String rendered = promptRenderer.render(template.getPromptTemplate(), variables,
                AiUseCaseDefinitions.require(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT));
        // REQ-2f35ccc2：组织关系段在模板渲染之后追加，不放进管理员可改的模板；没有关系时为空，输出与原来逐字一致。
        String relations = organization == null ? "" : organization.guideSection(agentId, runId, channel);
        if (!relations.isBlank()) rendered = rendered + "\n\n" + relations.stripTrailing();
        if (grading != null && grading.useV3(scopes) && channel == AgentPlatformGuide.Channel.CLI_WITH_MCP) {
            rendered += "\n\n本轮巡检报告使用 .workhub/report-v3.schema.json，显式填写 schemaVersion=3。"
                    + "每项发现填写 risk 的业务线、环境及本项证据键，区分实际影响和潜在后果。"
                    + "员工建议可选 P0 至 P3 或 UNASSESSED。未知事实留空，强制升级线索由平台核实。"
                    + "非巡检报告和裸报告沿用 v2。";
        }
        // 管理员模板可列出全部工具。最后明确本轮的实际能力，不改动持久化模板。
        return switch (channel) {
            case CLI_WITH_MCP -> rendered;
            case CLI -> rendered + "\n\n本轮未接入 WorkHub MCP，仅可在授权范围内使用现有 CLI 能力。跳过平台工具发现及调用，不得声称已执行监测或提交平台产出。";
            case API -> rendered + "\n\n本轮 API 无工具，无法访问文件、Shell、Git 或 MCP。跳过工具发现和提交，仅依据已提供的材料回答，说明无法核实的内容。";
        };
    }

    /**
     * 岗位说明段（REQ-33693caf）：设置了岗位时给出岗位名与口径提示；未设置时为空串，模板里只多一个空占位，渲染结果与没有岗位时逐字相同。
     * 岗位名取字典 agentPosition，查不到时回退编码。
     */
    private String positionSection(AgentConfiguration configuration) {
        if (configuration.position() == null || configuration.position().isBlank()) return "";
        String name = dicts == null ? null : dicts.query(AgentOptionsService.positionQuery(configuration.position())).stream()
                .findFirst().map(entry -> entry.name() == null || entry.name().isBlank() ? entry.code() : entry.name())
                .orElse(null);
        return "岗位：" + (name == null ? configuration.position() : name)
                + "。按该岗位的常规职责口径判断该做什么、怎么交付；与员工描述不一致时以员工描述为准。\n\n";
    }

    /**
     * 把正式报告的结构契约写到工位 {@code .workhub/report-schema.json}（REQ-c051a911）：模型照它写报告 JSON，
     * 再经 submit_report 提交。内容与现有文件一致时不重写。
     */
    public Path writeReportSchema(String agentId) {
        Path directory = ensureWorkspace(agentId).resolve(".workhub");
        Path target = directory.resolve("report-schema.json");
        try {
            Files.createDirectories(directory);
            if (grading != null && grading.mode() == cn.aslight.workhub.service.ops.grading.PatrolGradingSettings.Mode.LIVE) {
                Path v3 = directory.resolve("report-v3.schema.json");
                if (!Files.isRegularFile(v3) || !AgentReportContract.SCHEMA_V3.equals(Files.readString(v3))) {
                    Files.writeString(v3, AgentReportContract.SCHEMA_V3, StandardCharsets.UTF_8);
                }
            }
            if (Files.isRegularFile(target) && AgentReportContract.SCHEMA.equals(Files.readString(target, StandardCharsets.UTF_8))) {
                return target;
            }
            Files.writeString(target, AgentReportContract.SCHEMA, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("无法写入工位报告结构文件: " + target, ex);
        }
        return target;
    }

    /** 随员工删除清理工位目录（尽力删除）：失败不抛出，返回结果说明供审计记录。 */
    public String deleteWorkspace(String agentId) {
        Path workspace = root.resolve(agentId);
        if (!Files.exists(workspace)) return "目录不存在，无需清理";
        try {
            deleteRecursively(workspace);
            return "已删除";
        } catch (IOException ex) {
            log.warn("数字员工工位目录清理失败（不阻断删除）: {}", workspace, ex);
            return "删除失败: " + ex.getMessage();
        }
    }

    private void deleteRecursively(Path directory) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                if (Files.isDirectory(entry)) deleteRecursively(entry);
                else Files.deleteIfExists(entry);
            }
        }
        Files.deleteIfExists(directory);
    }

    /** 平台数据指南的上下文：范围取员工授权范围，未限定时为全部启用业务线及其环境。 */
    private List<AgentScope> scopes(AgentConfiguration configuration) {
        return unrestricted(configuration) ? access.allEnabledScopes() : configuration.scopes();
    }

    private static boolean unrestricted(AgentConfiguration configuration) {
        return configuration.scopes() == null || configuration.scopes().isEmpty();
    }

    private String scopeSummary(List<AgentScope> scopes, boolean allEnabled) {
        if (scopes.isEmpty()) return "本轮没有可用的业务线与环境";
        if (allEnabled) return "未限定（全部启用业务线及其环境）";
        return scopes.stream()
                .map(scope -> businessLineNames.label(scope.businessLineCode()) + "/" + scope.environmentCode())
                .collect(Collectors.joining("、"));
    }

    /** {@code ~} 展开为运行用户主目录；Windows 服务账号同样按 user.home 解析。 */
    private static Path expand(Path path) {
        String value = path.toString();
        if (value.equals("~") || value.startsWith("~/") || value.startsWith("~\\")) {
            String home = System.getProperty("user.home", ".");
            return Path.of(home, value.substring(2));
        }
        return path;
    }
}
