package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.AiCliType;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.CliTaskLaunch;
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

    /** ZCode 对话会话：工位持久存储（会话库与原生记忆）、续接或新建（REQ-5e0a9e11）。 */
    @Override
    public CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, Path workspace,
                                     Path turnDirectory, String resumeSessionId, String message,
                                     String mcpUrl, String token, ChatConversation.Listener events) throws IOException {
        return client.prepareChat(provider, model, provider.getDefaultReasoningLevel(), workspace, turnDirectory,
                resumeSessionId, message, mcpUrl, token, events);
    }
}
