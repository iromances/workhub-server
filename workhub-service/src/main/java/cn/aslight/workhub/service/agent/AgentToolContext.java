package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentRunSpec;

/**
 * 只传递轮次身份和不可变配置，不向工具或模型传递通用平台凭据。
 * ownerToken 是执行器的租约凭据；对话内工具运行在 MCP 请求线程，只按本轮工具令牌定位轮次，不持有租约凭据。
 */
public record AgentToolContext(String runId, String agentId, String requestedBy, String ownerToken,
                               AgentConfiguration configuration, AgentRunSpec spec) {
    public AgentToolContext(String runId, String agentId, String requestedBy,
                            AgentConfiguration configuration, AgentRunSpec spec) {
        this(runId, agentId, requestedBy, null, configuration, spec);
    }
}
