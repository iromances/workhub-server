package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import cn.aslight.workhub.service.mcp.McpRolePolicyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * REQ-f28567e3：IM 轮次能用哪些工具。群成员在 IM 里 @ 数字分身的这一轮，发起人不是员工归属人，
 * 权限跟 @ 的人走：有效工具集合 = 只读白名单 ∩ @ 的人所属角色获授的工具 ∩ 归属人所属角色获授的工具，
 * 外加 {@link #NOTIFY_OWNER_TOOL}。写操作、外部动作和数字员工内部专用的工具都不放开（writeEnabled 本期也不放开，留作后续需求）。
 * 按轮次令牌找到轮次和会话，来源是 IM_TASK 时给出这一轮的范围，工具清单和调用校验共用 {@link #restrictedTools} 的同一个结果；
 * 每次调用都重新算一遍，轮次进行中收回的角色授权从下一次调用起生效。
 * 发起人或归属人解析不出启用的 WorkHub 账号时，这一轮没有任何工具。
 */
@Service
public class ImTurnToolPolicy {
    private static final Logger log = LoggerFactory.getLogger(ImTurnToolPolicy.class);

    /** 需要归属人本人处理时用来转达的工具；只对 IM 轮次开放，实现在 {@link ImOwnerNotifier}。 */
    public static final String NOTIFY_OWNER_TOOL = "notify_agent_owner";

    private final AgentMapper agents;
    private final McpCapabilityCatalog catalog;
    private final McpRolePolicyService rolePolicies;
    private final PermissionContextService permissions;

    public ImTurnToolPolicy(AgentMapper agents,
                            McpCapabilityCatalog catalog,
                            McpRolePolicyService rolePolicies,
                            PermissionContextService permissions) {
        this.agents = agents;
        this.catalog = catalog;
        this.rolePolicies = rolePolicies;
        this.permissions = permissions;
    }

    /**
     * 空 Optional 表示不是 IM 轮次，按原规则处理；非空即本轮的有效工具范围。令牌对不上进行中的轮次同样返回空。
     * 发起人 = 轮次记录的发起人，归属人 = 员工的归属人。
     */
    public Optional<ImTurnTools> restrictedTools(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        var run = agents.findActiveRunByToolToken(token);
        var conversation = run == null || run.conversationId() == null ? null : agents.findConversation(run.conversationId());
        if (conversation == null || !AgentConversationEntity.IM_TASK.equals(conversation.source())) return Optional.empty();
        return Optional.of(scopeOf(run));
    }

    /** IM 轮次的白名单。目录里没登记的工具不在其中（按写操作对待）。 */
    public Set<String> allowedTools() {
        var result = new LinkedHashSet<String>();
        for (var tool : catalog.allTools()) {
            if (tool.capabilityGroup() != McpCapabilityGroup.WRITE_AND_EXTERNAL
                    && tool.capabilityGroup() != McpCapabilityGroup.INTERNAL_AGENT_ONLY) {
                result.add(tool.toolName());
            }
        }
        result.add(NOTIFY_OWNER_TOOL);
        return Set.copyOf(result);
    }

    /**
     * 有效工具集合：白名单 ∩ 两个角色获授，审批回查在 IM 轮次不可用（没有审批单可查）。
     * 转达归属人始终留在集合里：它登记为内部专用的写工具，永远不会出现在角色获授里；两边的角色都没有获授任何只读工具时，
     * 数字员工至少还能把需要归属人拿主意的问题转达给他。有一边的 grant 未授权时只读工具一个不留。
     */
    Set<String> effectiveTools(McpRolePolicyService.EffectiveRoleGrant requesterGrant,
                               McpRolePolicyService.EffectiveRoleGrant ownerGrant) {
        var tools = new LinkedHashSet<>(allowedTools());
        if (requesterGrant == null || !requesterGrant.authorized()) {
            tools.clear();
        } else {
            tools.retainAll(requesterGrant.allowedTools());
        }
        if (ownerGrant == null || !ownerGrant.authorized()) {
            tools.clear();
        } else {
            tools.retainAll(ownerGrant.allowedTools());
        }
        tools.add(NOTIFY_OWNER_TOOL);
        tools.remove(McpCapabilityCatalog.APPROVAL_RESULT_TOOL);
        return Set.copyOf(tools);
    }

    private ImTurnTools scopeOf(AgentRunEntity run) {
        String requester = run.requestedBy();
        var agent = run.agentId() == null ? null : agents.findAgent(run.agentId());
        String owner = agent == null ? null : agent.ownerName();
        try {
            // 先确认发起人和归属人都是启用的账号，再去取角色获授：有一边解析不出来，就不必再查授权。
            // 账号口径与数字员工的准入相同（未删除、启用中、未锁定）。
            Long requesterId = permissions.requireActiveUser(requester).getId();
            Long ownerId = permissions.requireActiveUser(owner).getId();
            var requesterGrant = rolePolicies.evaluateForUser(requesterId, requester, McpCallerContext.ClientTier.INTERNAL_CLIENT);
            var ownerGrant = rolePolicies.evaluateForUser(ownerId, owner, McpCallerContext.ClientTier.INTERNAL_CLIENT);
            return new ImTurnTools(effectiveTools(requesterGrant, ownerGrant), requesterGrant, ownerGrant,
                    requester, owner, true);
        } catch (RuntimeException unresolved) {
            // 发起人或归属人不是启用的账号（停用、已删除、找不到、锁定），或者角色授权评估出错：这一轮没有任何工具，不抛到接口层。
            log.warn("IM 轮次的发起人或归属人解析不出启用的账号，或角色授权评估失败，本轮不开放工具: run={}, reason={}",
                    run.id(), unresolved.getMessage());
            return ImTurnTools.unavailable(requester, owner);
        }
    }

    /**
     * IM 轮次里调用不在有效集合里的工具时的拒绝文案，给数字员工直接转述给群里的人：说明原因和该怎么办，不回显参数。
     */
    public String denialText(ImTurnTools scope, String tool) {
        if (!scope.accountsResolved()) {
            return "IM 群聊里这一轮不能使用任何工具：发起人或数字分身归属人的 WorkHub 账号已停用、已锁定或不存在，没有执行「"
                    + tool + "」。请确认账号状态后再试，需要查询的内容请到 WorkHub 里操作。";
        }
        if (McpCapabilityCatalog.APPROVAL_RESULT_TOOL.equals(tool)) {
            return "IM 群聊里不能用「" + tool + "」：IM 群聊里不做人工二次授权，没有审批单可查，没有执行。"
                    + "需要授权的操作请到 WorkHub 里发起。";
        }
        if (allowedTools().contains(tool)) {
            return "IM 群聊里不能使用只读工具「" + tool + "」：@ 的人或数字分身归属人所属的角色没有获授这个工具，没有执行。"
                    + "请到 WorkHub 里直接查询，或联系管理员在角色的开放能力策略里授权。";
        }
        return "IM 轮次仅允许使用只读工具，没有执行「" + tool + "」。写操作、对外发送和数字员工内部专用的操作请到 WorkHub 里进行。";
    }

    /**
     * 一轮 IM 轮次的有效工具范围。{@code tools} 是这一轮能列出来、也能调用的全部工具；
     * {@code requesterGrant} 是 @ 的人（发起人）的角色获授，{@code ownerGrant} 是归属人的角色获授，调用时按发起人的 grant 判定数据范围。
     * {@code accountsResolved} 为假表示发起人或归属人解析不出启用的账号，此时 {@code tools} 为空、两个 grant 都未授权。
     */
    public record ImTurnTools(
            Set<String> tools,
            McpRolePolicyService.EffectiveRoleGrant requesterGrant,
            McpRolePolicyService.EffectiveRoleGrant ownerGrant,
            String requesterName,
            String ownerName,
            boolean accountsResolved) {

        public boolean contains(String tool) {
            return tools.contains(tool);
        }

        static ImTurnTools unavailable(String requesterName, String ownerName) {
            return new ImTurnTools(Set.of(), McpRolePolicyService.EffectiveRoleGrant.empty(),
                    McpRolePolicyService.EffectiveRoleGrant.empty(), requesterName, ownerName, false);
        }
    }
}
