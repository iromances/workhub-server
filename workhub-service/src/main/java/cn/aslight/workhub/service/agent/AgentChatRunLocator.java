package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;

import java.util.List;

/**
 * REQ-5e0a9e11 T-13/T-15：对话内 MCP 工具定位当前数字员工的统一做法——按"平台当前唯一 RUNNING 对话轮次"解析。
 * 共享 MCP 令牌无法区分并发对话轮次的归属，无轮次或多员工并发时明确拒绝（口径抽自 {@link AgentMemoryService}）。
 */
final class AgentChatRunLocator {
    private AgentChatRunLocator() {
    }

    /** 平台同时只有一个员工在执行对话轮次时取其 agentId；并发对话轮次间无法从共享 MCP 令牌区分归属，明确拒绝。 */
    static String requireSingleActiveChatAgent(AgentMapper mapper, String tool) {
        var agents = mapper.listActiveChatRunAgentIds();
        if (agents.isEmpty()) throw new IllegalArgumentException("当前没有进行中的对话轮次，" + tool + " 工具只能在对话中使用");
        if (agents.size() > 1) throw new IllegalArgumentException("当前有多个数字员工同时在对话中，无法确定归属，请稍后重试");
        return agents.getFirst();
    }

    /**
     * 当前唯一 RUNNING 对话轮次的运行（交付物按 run 计数、发起人与审计归属取自此）。
     * 发送侧并发限制保证同一员工同时至多一个进行中的轮次；状态异常时拒绝而不是猜测。
     */
    static AgentRunEntity requireSingleActiveChatRun(AgentMapper mapper, String tool) {
        String agentId = requireSingleActiveChatAgent(mapper, tool);
        List<AgentRunEntity> runs = mapper.listActiveChatRunsByAgent(agentId);
        if (runs.size() != 1) throw new IllegalArgumentException("当前数字员工的对话轮次状态异常，请稍后重试");
        return runs.getFirst();
    }
}
