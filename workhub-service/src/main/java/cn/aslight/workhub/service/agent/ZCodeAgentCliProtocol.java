package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.AiCliType;
import cn.aslight.workhub.service.ai.ZCodeCliClient;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.Path;

@Component
public class ZCodeAgentCliProtocol implements AgentCliProtocol {
    private final ZCodeCliClient client;
    public ZCodeAgentCliProtocol(ZCodeCliClient client) {
        this.client = client;
    }
    @Override public boolean supports(AiProviderConfigEntity provider) { return AiCliType.is(provider, "ZCODE"); }
    @Override public void preflight(AiProviderConfigEntity provider) throws IOException, InterruptedException { client.preflight(provider); }
    @Override
    public cn.aslight.workhub.service.ai.CliTaskLaunch prepare(AiProviderConfigEntity provider, String model, Path directory, Path schema, Path output,
                                         String mcpUrl, String token, String prompt) throws IOException {
        String finalResultSchema = java.nio.file.Files.readString(schema);
        return client.prepareAgent(provider, model, provider.getDefaultReasoningLevel(), directory, output,
                prompt + "\n最终输出必须是单个 JSON 对象，严格符合：\n" + finalResultSchema,
                mcpUrl, token, finalResultSchema);
    }

    /** REQ-5e0a9e11：ZCode 对话会话——工位持久存储（会话库与原生记忆）、续接或新建、不传 allowlist 与 schema。 */
    @Override
    public cn.aslight.workhub.service.ai.CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, Path workspace,
                                          Path turnDirectory, String resumeSessionId, String message,
                                          String mcpUrl, String token, cn.aslight.workhub.service.ai.ChatConversation.Listener events) throws IOException {
        return client.prepareChat(provider, model, provider.getDefaultReasoningLevel(), workspace, turnDirectory,
                resumeSessionId, message, mcpUrl, token, events);
    }
}
