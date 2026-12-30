package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.CliTaskLaunch;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 数字员工使用 Codex 原生 CLI 完整能力，并追加 WorkHub MCP。 */
@Component
public class CodexAgentCliProtocol implements AgentCliProtocol {
    private final ObjectMapper json;
    public CodexAgentCliProtocol(ObjectMapper json) { this.json = json; }

    @Override
    public boolean supports(AiProviderConfigEntity provider) {
        if (provider.getCliType() != null) return "CODEX".equals(provider.getCliType());
        if (provider.getCliCommand() == null || provider.getCliCommand().isBlank()) return false;
        String name = Path.of(provider.getCliCommand()).getFileName().toString();
        return name.equalsIgnoreCase("codex.exe") || name.equals("codex") || name.startsWith("codex-");
    }

    @Override
    public void preflight(AiProviderConfigEntity provider) throws IOException, InterruptedException {
        String executable = executable(provider.getCliCommand());
        String help = inspect(List.of(executable, "exec", "--help"));
        for (String required : List.of("--sandbox", "--json")) {
            if (!help.contains(required)) throw new IllegalArgumentException("当前 Codex CLI 不支持对话运行参数 " + required + "；未自动升级");
        }
    }

    /**
     * REQ-5e0a9e11：Codex 对话通道。首轮 {@code codex exec}，从 --json 事件解析线程标识存为 native_session_id；
     * 后续轮次使用 {@code codex exec [选项] resume <会话编号> -}。两种调用均通过 stdin 传入消息。
     */
    @Override
    public CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, String reasoningLevel, Path workspace,
                                     Path turnDirectory, String resumeSessionId, String message,
                                     String mcpUrl, String token, ChatConversation.Listener events) {
        Path work = workspace.resolve("work");
        var args = new ArrayList<>(List.of(executable(provider.getCliCommand()), "exec"));
        args.addAll(List.of("--skip-git-repo-check", "--sandbox", "workspace-write", "--json", "--color", "never",
                "-C", work.toString(), "--model", model));
        config(args, "approval_policy", "never");
        config(args, "web_search", "disabled");
        if (mcpUrl != null) {
            // 平台标准 MCP 入口（地址带本轮工具令牌，REQ-c051a911）；AI 依据员工描述自行选择 WorkHub 能力，授权由 MCP 侧策略与审计约束。
            config(args, "mcp_servers.workhub_task.url", mcpUrl);
            config(args, "mcp_servers.workhub_task.bearer_token_env_var", "WORKHUB_AGENT_RUN_TOKEN");
            config(args, "mcp_servers.workhub_task.default_tools_approval_mode", "approve");
            args.addAll(List.of("-c", "mcp_servers.workhub_task.required=true", "-c", "mcp_servers.workhub_task.tool_timeout_sec=300"));
        }
        String effectiveReasoning = reasoningLevel != null && !reasoningLevel.isBlank()
                ? reasoningLevel : provider.getDefaultReasoningLevel();
        if (effectiveReasoning != null && !effectiveReasoning.isBlank()) {
            config(args, "model_reasoning_effort", effectiveReasoning);
        }
        // --sandbox、--color 和 -C 属于 exec，放在 resume 之后会被子命令拒绝。
        if (resumeSessionId != null && !resumeSessionId.isBlank()) args.addAll(List.of("resume", resumeSessionId));
        args.add("-");
        var builder = new ProcessBuilder(List.copyOf(args)).directory(work.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        restrictEnvironment(builder.environment());
        if (token != null) builder.environment().put("WORKHUB_AGENT_RUN_TOKEN", token);
        return new CliTaskLaunch(builder, new CodexChatConversation(message, events));
    }

    /** Codex 对话会话：--json 事件里解析线程标识（thread_id 等字段）与最终 agent_message；无流式文本增量。 */
    static final class CodexChatConversation implements ChatConversation {
        private final String message;
        private final ChatConversation.Listener listener;
        private volatile String sessionId;
        private volatile String finalText;

        CodexChatConversation(String message, ChatConversation.Listener listener) {
            this.message = message;
            this.listener = listener;
        }

        @Override public boolean unlimitedResultMessages() { return true; }
        @Override public String sessionId() { return sessionId; }
        @Override public boolean resumeFailed() { return false; }
        @Override public String resultText() {
            if (finalText == null) throw new IllegalStateException("Codex 对话尚未返回回复");
            return finalText;
        }

        @Override public void start(java.io.OutputStream input) throws IOException {
            try (input) { input.write(message.getBytes(StandardCharsets.UTF_8)); }
        }

        @Override public String accept(tools.jackson.databind.JsonNode event) {
            String type = event.path("type").asText();
            if ("turn.started".equals(type) && listener != null) listener.started();
            // 兼容 thread_id / threadId 两种字段形态。
            String thread = event.path("thread_id").asText(event.path("threadId").asText(""));
            if (!thread.isBlank() && sessionId == null) sessionId = thread;
            if ("item.completed".equals(type) || "item.started".equals(type) || "item.updated".equals(type)) {
                var item = event.path("item");
                String itemType = item.path("type").asText();
                boolean completed = "item.completed".equals(type);
                String id = item.path("id").asText("");
                if ("agent_message".equals(itemType)) {
                    if (!completed) return null;
                    String phase = item.path("phase").asText("");
                    if ("commentary".equals(phase)) {
                        if (listener != null) listener.publicSummary(id, item.path("text").asText(""));
                    } else if ("partial_answer".equals(phase)) {
                        if (listener != null) listener.delta(item.path("text").asText(""));
                    } else if (phase.isBlank() || "final_answer".equals(phase)) {
                        finalText = item.path("text").asText();
                    }
                    return null;
                }
                if ("reasoning".equals(itemType)) {
                    if (!completed) return null;
                    String text = item.path("text").asText("");
                    if (!text.isBlank()) {
                        // Codex SDK ReasoningItem.text 是公开摘要，拒绝其他推理字段。
                        if (listener != null) listener.publicSummary(id, text);
                    }
                    return null;
                }
                if (listener == null) return null;
                if (!java.util.Set.of("command_execution", "mcp_tool_call", "file_change", "web_search",
                        "collab_tool_call").contains(itemType)) return null;
                if (completed) listener.activity("TOOL", itemType, "");
                String server = item.path("server").asText("");
                if ("mcp_tool_call".equals(itemType) && (server.isBlank() || "workhub_task".equals(server))) return null;
                String status = item.path("status").asText("");
                String state = !completed ? "RUNNING" : switch (status) {
                    case "failed", "error", "declined" -> "FAILED";
                    case "interrupted", "cancelled" -> "CANCELLED";
                    default -> {
                        if (item.hasNonNull("error") || item.path("result").path("isError").asBoolean(false)
                                || item.path("exit_code").asInt(0) != 0) yield "FAILED";
                        yield "completed".equals(status) || "web_search".equals(itemType)
                                || item.hasNonNull("exit_code") ? "SUCCEEDED" : "UNKNOWN";
                    }
                };
                listener.operation(id, item.path("parent_id").asText(""), itemType, state);
            }
            return null;
        }
    }

    static void restrictEnvironment(Map<String, String> environment) {
        // 只继承 CLI 认证/系统证书及现有沙箱约束；不把 WorkHub DB、Jenkins、Git 凭据传给模型进程。
        environment.keySet().removeIf(key -> !HostTools.windowsEnvironment(key) && !List.of("PATH", "HOME", "USER", "LANG", "LC_ALL", "TMPDIR", "CODEX_HOME",
                "SSL_CERT_FILE", "SSL_CERT_DIR", "NODE_EXTRA_CA_CERTS", "SSH_AUTH_SOCK").contains(key) && !key.startsWith("CODEX_SANDBOX"));
    }

    private void config(List<String> args, String key, String value) { args.addAll(List.of("-c", key + "=" + json.writeValueAsString(value))); }

    private static String executable(String command) {
        return HostTools.executable(command);
    }

    private static String inspect(List<String> command) throws IOException, InterruptedException {
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        restrictEnvironment(builder.environment());
        Process process = builder.start();
        // help/features 输出有界；并发排空，避免管道填满造成假超时。
        var bytes = new java.io.ByteArrayOutputStream();
        var reader = Thread.ofVirtual().start(() -> {
            try (var input = process.getInputStream()) { bytes.write(input.readNBytes(65537)); }
            catch (IOException ignored) { }
        });
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IllegalArgumentException("CLI 能力预检超时");
            reader.join(1000);
            if (process.exitValue() != 0 || reader.isAlive() || bytes.size() > 65536) throw new IllegalArgumentException("CLI 能力预检失败");
            return bytes.toString(StandardCharsets.UTF_8);
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
