package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.service.ai.AiPromptTemplateRenderer;
import cn.aslight.workhub.service.ai.AiUseCaseConfigService;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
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
import java.util.stream.Collectors;

/**
 * 数字员工工位目录（REQ-5e0a9e11）：每位员工一个固定子目录，承载 CLI 工作区、存储与日志；
 * {@code AGENTS.md} 由 agent.chat.context 场景渲染（渲染结果即工位指引，也是回放提示词的上下文段）。
 * 根目录由 {@code workhub.agent.workspace-root} 配置，默认 WorkHub 运行用户的 ~/.workhub/agent-workspaces。
 */
@Service
public class AgentWorkspaceService {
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
        Path target = ensureWorkspace(agent.id()).resolve("AGENTS.md");
        String rendered = renderAgentsMd(agent);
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

    /** 渲染工位指引文本：变量白名单 agentName、agentInstructions（员工描述）、scopeSummary、platformGuide。 */
    public String renderAgentsMd(AgentDefinitionEntity agent) {
        var configuration = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        var template = aiUseCaseConfigService.requireEnabledByCode(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT);
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("agentName", configuration.name());
        variables.put("agentInstructions", configuration.description() == null ? "" : configuration.description());
        variables.put("scopeSummary", scopeSummary(configuration));
        variables.put("platformGuide", platformGuide.guide(platformGuideContext(agent, configuration)));
        return promptRenderer.render(template.getPromptTemplate(), variables,
                AiUseCaseDefinitions.require(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT));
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
    private AgentToolContext platformGuideContext(AgentDefinitionEntity agent, AgentConfiguration configuration) {
        var scopes = configuration.scopes() == null || configuration.scopes().isEmpty()
                ? access.allEnabledScopes() : configuration.scopes();
        return new AgentToolContext(null, agent.id(), agent.ownerName(), configuration, new AgentRunSpec("", scopes));
    }

    private String scopeSummary(AgentConfiguration configuration) {
        if (configuration.scopes() == null || configuration.scopes().isEmpty()) return "未限定（全部启用业务线及其环境）";
        return configuration.scopes().stream()
                .map(scope -> scope.businessLineCode() + "/" + scope.environmentCode())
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
