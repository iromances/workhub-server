package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.CliTaskLaunch;
import java.io.IOException;
import java.nio.file.Path;

/** 不同 CLI 按真实参数和协议适配，不能将任意 CLI 当作另一款执行。mcpUrl/token 为 null 表示本次运行不接 MCP。 */
public interface AgentCliProtocol {
    boolean supports(AiProviderConfigEntity provider);
    void preflight(AiProviderConfigEntity provider) throws IOException, InterruptedException;

    /**
     * 对话轮次启动。workspace 为员工工位目录（持久），turnDirectory 为本轮临时目录（配置副本与日志）；
     * reasoningLevel 为本轮解析的推理档位（可空，空则回落 AI 接入默认值，REQ-a94537c5）；
     * resumeSessionId 非空且与当前 CLI 匹配时优先续接原生会话；message 为用户消息或回放组合提示词；
     * mcpUrl 带本轮工具令牌（REQ-c051a911）；返回的会话须实现 {@link ChatConversation}（会话标识与最终回复经其读取）。
     */
    CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, String reasoningLevel, Path workspace,
                              Path turnDirectory, String resumeSessionId, String message,
                              String mcpUrl, String token, ChatConversation.Listener events) throws IOException;
}
