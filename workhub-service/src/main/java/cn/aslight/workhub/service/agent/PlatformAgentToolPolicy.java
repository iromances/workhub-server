package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.service.collaboration.A2aTools;
import cn.aslight.workhub.service.collaboration.CollaborationTools;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * REQ-d3447596：平台数字员工对全员开放使用后，其他使用者发起的轮次默认只能用只读与查询类工具。
 * 只看两件事：这一轮所在的员工是不是平台数字员工，发起人是不是它的归属人或管理员。归属人、管理员发起的轮次，
 * 以及私有员工上的任何轮次都不受影响，照旧用全部工具。
 * 按轮次令牌找到轮次，工具清单和调用校验共用 {@link #restrictedTools} 的同一个结果；每次都重新算，
 * 轮次进行中发起人被收回 agent:manage，从下一次调用起生效。
 * 写类、对外动作和数字员工内部专用的设置类工具都不放开；记忆、组织关系和 A2A 委派记录的读写按管理级对待，不在只读范围里。
 */
@Service
public class PlatformAgentToolPolicy {
    /** 只读，但读的是归属人的组织关系、下属报告、组织任务与跨会话的 A2A 委派，不对其他使用者开放。 */
    private static final Set<String> OWNER_ONLY_READ_TOOLS = Set.of(
            "get_agent_organization", "list_subordinate_reports", "list_org_tasks", A2aTools.LIST, A2aTools.GET);

    private final AgentMapper agents;
    private final AgentAccessService access;
    private final McpCapabilityCatalog catalog;

    public PlatformAgentToolPolicy(AgentMapper agents, AgentAccessService access, McpCapabilityCatalog catalog) {
        this.agents = agents;
        this.access = access;
        this.catalog = catalog;
    }

    /**
     * 空 Optional 表示不按本规则收窄；非空即本轮能列出、也能调用的全部工具。
     * 发起人 = 轮次记录的发起人，归属人 = 员工的归属人。令牌对不上进行中的轮次同样返回空，由其余准入处理。
     */
    public Optional<Set<String>> restrictedTools(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        var run = agents.findActiveRunByToolToken(token);
        if (run == null || run.agentId() == null) return Optional.empty();
        return restrictedFor(run.agentId(), run.requestedBy());
    }

    public Optional<Set<String>> restrictedFor(String agentId, String requestedBy) {
        var agent = agents.findAgent(agentId);
        if (agent == null || !agent.platform()) return Optional.empty();
        try {
            if (access.canManage(access.actor(requestedBy), agent)) return Optional.empty();
        } catch (RuntimeException unresolved) {
            // 发起人解析不出启用的账号（停用、已删除、找不到、锁定）：这一轮没有任何工具，不抛到接口层。
            return Optional.of(Set.of());
        }
        return Optional.of(allowedTools());
    }

    /** 只读与查询类工具：能力目录里登记为非写操作的工具，去掉受控协作工具和仅归属人或管理员可用的工具。目录里没登记的工具不在其中。 */
    public Set<String> allowedTools() {
        var result = new LinkedHashSet<String>();
        for (var tool : catalog.allTools()) {
            if (tool.writeOperation() || CollaborationTools.PERMISSION.containsKey(tool.toolName())
                    || OWNER_ONLY_READ_TOOLS.contains(tool.toolName())) {
                continue;
            }
            result.add(tool.toolName());
        }
        return Set.copyOf(result);
    }

    /** 其他使用者调用未开放工具时的固定文案：说明原因和该怎么办，不回显参数。 */
    public String denialText(String tool) {
        return "无权操作：平台数字员工对其他使用者只开放只读与查询类工具，没有执行「" + tool + "」。"
                + "调整定时、记忆读写、提交报告与交付、派工与汇报、运行监测、对外发送与建单等设置类与写操作，"
                + "请让数字员工的归属人或管理员来做，或到 WorkHub 里操作。";
    }
}
