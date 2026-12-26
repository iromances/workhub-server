package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.*;
import cn.aslight.workhub.service.runtime.PrivateFiles;
import cn.aslight.workhub.service.runtime.HostTools;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static cn.aslight.workhub.service.agent.AgentMemoryException.isolation;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;

/** 真实 CLI 必须走受限安装环境和本轮出口。任何预检错误均不启动裸宿主进程。 */
final class AgentCliIsolation implements AgentCliLauncher {
    private final ObjectMapper json;
    AgentCliIsolation(ObjectMapper json) { this.json = json; }

    @Override
    public Prepared prepare(AgentCliProtocol protocol, AiProviderConfigEntity provider, AgentToolContext context,
                            AgentMemoryRuntime.Turn turn, String resumeSessionId, String message, String mcpUrl,
                            String token, ChatConversation.Listener listener) throws IOException, InterruptedException {
        boolean zcode = AiCliType.is(provider, "ZCODE");
        if (zcode ? !(protocol instanceof ZCodeAgentCliProtocol) : !(protocol instanceof CodexAgentCliProtocol)) {
            throw isolation();
        }
        Path root = turn.root();
        var relay = new AgentCliRelay(json, turn::authorizeRequest, mcpUrl, token);
        boolean ready = false;
        String step = "PROVIDER";
        try {
            var model = context.configuration().model();
            var reasoning = context.spec().reasoningLevel();
            Path staging = PrivateFiles.tempDirectory("workhub-provider-");
            CliTaskLaunch launch;
            var scoped = new HashMap<String, String>();
            try {
                // 客户端原有配置解析在隔离目录以外完成。只把单一供应商的临时入口写入实际投影。
                launch = protocol.prepareChat(provider, model, reasoning, root, staging, resumeSessionId,
                        message, relay.mcpUrl(), mcpUrl == null ? null : relay.key(), listener);
                if (zcode) {
                    var conversation = (ZCodeChatConversation) launch.conversation();
                    conversation.memoryEnabled(turn.enabled());
                    prepareZCode(root, staging, relay, model, reasoning == null ? provider.getDefaultReasoningLevel() : reasoning,
                            turn.aiCredential());
                } else {
                    relay.bind(new AgentCliRelay.Upstream(provider.getApiBaseUrl(), turn.cliApiKey(), model, "/responses"));
                    prepareCodex(launch.builder(), relay, scoped);
                }
            } finally {
                removeTree(staging);
            }
            directory(root, root.resolve("turn/logs"));
            List<String> args = new ArrayList<>(launch.builder().command());
            int split = args.indexOf(zcode ? "app-server" : "exec");
            if (split < 1 || split > 2) throw isolation();
            for (int i = 0; i < split; i++) args.set(i, Path.of(args.get(i)).toRealPath().toString());
            List<String> program = args.subList(0, split);
            step = "SANDBOX";
            if (HostTools.windows()) {
                if (!zcode || split != 2) throw isolation();
                var sandbox = new WindowsZCodeSandbox(root, relay.port());
                var builder = sandbox.prepare(launch.builder().command(args));
                step = "PROTOCOL";
                sandbox.checkHelp(builder);
                turn.check();
                ready = true;
                return new Prepared(launch, relay::close, () -> sandbox.start(builder));
            }
            var sandbox = new AgentCliSandbox(root, program, relay.port(), zcode ? turn.socketDirectory() : root.resolve("tmp"));
            sandbox.verify();
            step = "PROTOCOL";
            sandbox.checkHelp(program, zcode);
            turn.check();
            sandbox.restrict(launch.builder().command(args), scoped);
            ready = true;
            return new Prepared(launch, relay::close);
        } catch (RuntimeException | IOException ex) {
            // 预检的拒绝文案是固定的，不给客户端区分原因；日志里记下具体异常与消息，供排查本机环境
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("CLI 隔离预检未通过，轮次={}，检查项={}，原因={}（{}）",
                    context.runId(), step,
                    ex.getMessage() == null || ex.getMessage().isBlank() ? ex.getClass().getSimpleName() : ex.getMessage(),
                    ex.getClass().getSimpleName());
            throw isolation();
        } finally {
            if (!ready) relay.close();
        }
    }

    /** 不带解析结果的入口（测试与未装配解析器时）：上游密钥沿用服务器 ZCode 个人配置里的 apiKey。 */
    void prepareZCode(Path root, Path staging, AgentCliRelay relay, String model, String reasoning) {
        prepareZCode(root, staging, relay, model, reasoning, null);
    }

    /**
     * REQ-d3447596：密钥跟人走。credential 带密钥（公共 AI 密钥或归属人的个人 AI 密钥）时用它作本轮中继的上游密钥；
     * 没有解析结果或来源是服务器配置时，沿用个人配置里的 apiKey。地址、路由、模型不变。
     */
    void prepareZCode(Path root, Path staging, AgentCliRelay relay, String model, String reasoning,
                      cn.aslight.workhub.service.ai.ResolvedAiKey credential) {
        var personal = json.readTree(read(staging, staging.resolve("provider.json"), 2_000_000));
        var selected = AiCliType.selection(model, reasoning, personal);
        String providerId = selected.get("providerId").toString();
        String modelId = selected.get("modelId").toString();
        var rules = personal.path("config").path("providerConfigRules").path("providerRules");
        int matches = 0;
        for (var rule : rules) {
            if (!providerId.equals(rule.path("providerId").asText())) continue;
            if (++matches > 1) throw isolation();
            var config = rule.path("config");
            var access = config.path("access");
            var api = config.path("api");
            String type = api.path("type").asText();
            String route = switch (type) {
                case "openai-chat-completions" -> "/chat/completions";
                case "openai-responses" -> "/responses";
                case "anthropic-messages" -> "/messages";
                default -> throw isolation();
            };
            // 不暴露宿主的登录态或账号文件，尚无可转发 API 地址的账号接入须拒绝。
            if (!"api-key".equals(access.path("type").asText())) throw isolation();
            String upstreamKey = credential != null && credential.overrides() ? credential.key() : access.path("apiKey").asText();
            relay.bind(new AgentCliRelay.Upstream(api.path("baseUrl").asText(), upstreamKey, modelId, route));
            // ZCode 按序列化结果检查是否需要升级配置。无序 Map 会触发改写只读文件，
            // 使客户端回退到空供应商列表。按该版本原生格式逐层固定字段顺序。
            var provider = json.createObjectNode().put("schemaVersion", 1);
            var settings = provider.putObject("config");
            var scoped = settings.putObject("providerConfigRules").putArray("providerRules").addObject();
            scoped.put("providerId", providerId).put("providerName", providerId);
            var props = scoped.putObject("config").put("group", "standard-personal");
            props.putObject("access").put("type", "api-key").put("apiKey", relay.key());
            props.putObject("api").put("type", type).put("baseUrl", relay.base());
            props.putArray("personalModelIds").add(modelId);
            var rulesForModels = settings.putObject("modelConfigRules");
            rulesForModels.putArray("providerModelRules");
            rulesForModels.putArray("manualProviderModelRules");
            var selection = settings.putObject("defaultModelSelection");
            selection.put("providerId", providerId).put("modelId", modelId);
            selection.set("options", json.valueToTree(selected.get("options")));
            write(root, root.resolve("turn/provider.json"), json.writeValueAsBytes(provider));
            var builtin = read(staging, staging.resolve("builtin.json"), 2_000_000);
            validateBuiltin(json.readTree(builtin));
            write(root, root.resolve("turn/builtin.json"), builtin);
        }
        // 到这里供应商标识在运行机器上没有可用的供应商规则。客户端仍只看到固定的隔离文案（见 prepare），日志里写明是哪个模型、哪个供应商。
        if (matches != 1) throw new IllegalArgumentException(AiCliType.unregisteredReason(model, personal));
    }

    /** 只允许无认证材料的内置定义。个人供应商配置始终由上面的白名单重建。 */
    private static void validateBuiltin(tools.jackson.databind.JsonNode value) {
        if (value.isObject()) {
            for (String field : value.propertyNames()) {
                if (Set.of("apikey", "password", "accesstoken", "refreshtoken", "authorization", "bearer",
                        "secret", "token", "privatekey", "credentials", "headers")
                        .contains(field.toLowerCase(Locale.ROOT).replace("_", "").replace("-", ""))) throw isolation();
                validateBuiltin(value.get(field));
            }
        } else if (value.isArray()) value.forEach(AgentCliIsolation::validateBuiltin);
    }

    private void prepareCodex(ProcessBuilder builder, AgentCliRelay relay, Map<String, String> scoped) {
        var args = new ArrayList<>(builder.command());
        // CLI 自身采用工作区写权限，外部进程级策略同时限制读取和网络。
        int sandbox = args.indexOf("--sandbox");
        if (sandbox < 0) throw isolation();
        if (!"workspace-write".equals(args.get(sandbox + 1))) throw isolation();
        args.addAll(2, List.of("-c", "model_provider=\"workhub_turn\"",
                "-c", "model_providers.workhub_turn.name=\"WorkHub\"",
                "-c", "model_providers.workhub_turn.base_url=\"" + relay.base() + "\"",
                "-c", "model_providers.workhub_turn.env_key=\"WORKHUB_TURN_MODEL\"",
                "-c", "model_providers.workhub_turn.wire_api=\"responses\""));
        builder.command(args);
        scoped.put("WORKHUB_TURN_MODEL", relay.key());
        if (relay.mcpUrl() != null) scoped.put("WORKHUB_AGENT_RUN_TOKEN", relay.key());
    }
}
