package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.ZCodeCliClient;
import java.io.IOException;
import java.nio.file.Path;

/** 不同 CLI 按真实参数和协议适配，不能将任意 CLI 当作 Codex 执行。mcpUrl/token 为 null 表示本次运行不接 MCP。 */
public interface AgentCliProtocol {
    boolean supports(AiProviderConfigEntity provider);
    void preflight(AiProviderConfigEntity provider) throws IOException, InterruptedException;
    cn.aslight.workhub.service.ai.CliTaskLaunch prepare(AiProviderConfigEntity provider, String model, Path directory, Path schema, Path output,
                                 String mcpUrl, String token, String prompt) throws IOException;

    /**
     * REQ-5e0a9e11 T-04：对话轮次启动。workspace 为员工工位目录（持久），turnDirectory 为本轮临时目录（配置副本与日志）；
     * resumeSessionId 非空且与当前 CLI 匹配时优先续接原生会话；message 为用户消息或回放组合提示词；
     * 返回的会话须实现 {@link ChatConversation}（会话标识与最终回复经其读取）。
     */
    default cn.aslight.workhub.service.ai.CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, Path workspace,
                                    Path turnDirectory, String resumeSessionId, String message,
                                    String mcpUrl, String token, ChatConversation.Listener events) throws IOException {
        throw new IllegalArgumentException("所选 CLI 尚未接入对话通道");
    }
}
