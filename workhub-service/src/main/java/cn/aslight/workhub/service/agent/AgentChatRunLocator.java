package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 对话内 MCP 工具定位“哪个员工的哪一轮”（REQ-c051a911）。
 * 优先按本轮工具令牌：每轮启动 CLI 时，MCP 地址带 {@code turn=<令牌>}，令牌随轮次结束失效，只下发给本轮 CLI 进程。
 * 令牌缺失时（没有请求上下文或旧客户端）回落到“全平台唯一进行中的轮次”，多个员工同时在对话时无法从共享 MCP 令牌区分归属，明确拒绝。
 */
final class AgentChatRunLocator {
    static final String TURN_PARAMETER = "turn";

    private AgentChatRunLocator() {
    }

    static AgentRunEntity requireRun(AgentMapper mapper, String tool) {
        String token = currentTurnToken();
        if (token != null && !token.isBlank()) {
            var run = mapper.findActiveRunByToolToken(token);
            if (run != null) return run;
            throw new IllegalArgumentException("本轮对话已结束或令牌已失效，" + tool + " 工具只能在对话轮次进行中使用");
        }
        var agents = mapper.listActiveRunAgentIds();
        if (agents.isEmpty()) throw new IllegalArgumentException("当前没有进行中的对话轮次，" + tool + " 工具只能在对话中使用");
        if (agents.size() > 1) throw new IllegalArgumentException("当前有多个数字员工同时在对话中，无法确定归属，请稍后重试");
        var runs = mapper.listActiveRunsByAgent(agents.getFirst());
        if (runs.size() != 1) throw new IllegalArgumentException("当前数字员工的对话轮次状态异常，请稍后重试");
        return runs.getFirst();
    }

    static String requireAgentId(AgentMapper mapper, String tool) {
        return requireRun(mapper, tool).agentId();
    }

    /**
     * 只认本轮令牌的定位（REQ-2f35ccc2）：组织关系、组织任务与读下属报告这类按员工身份生效的工具用它。
     * 不回落到“全平台唯一进行中的轮次”，回落会把身份归到错的员工上。
     */
    static AgentRunEntity requireRunByToken(AgentMapper mapper, String tool) {
        String token = currentTurnToken();
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException(tool + " 工具只能在数字员工的对话轮次中调用");
        }
        var run = mapper.findActiveRunByToolToken(token);
        if (run == null) throw new IllegalArgumentException(tool + " 工具只能在数字员工的对话轮次中调用，本轮对话已结束或令牌已失效");
        return run;
    }

    /** 对记忆和本轮产出拒绝重复的 turn 参数，不允许从中任选一项。 */
    static String singleTurnToken() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes servlet)) return null;
        String[] tokens = servlet.getRequest().getParameterValues(TURN_PARAMETER);
        return tokens != null && tokens.length == 1 ? tokens[0] : null;
    }

    /** 当前 MCP 请求携带的轮次令牌（地址参数 turn）；不在请求线程中时返回 null。 */
    static String currentTurnToken() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) {
            return servlet.getRequest().getParameter(TURN_PARAMETER);
        }
        return null;
    }
}
