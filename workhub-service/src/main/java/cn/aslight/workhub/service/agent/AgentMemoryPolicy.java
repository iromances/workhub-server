package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Objects;

import static cn.aslight.workhub.model.agent.AgentConversationEntity.*;

/** 入队保存显式约束，不能从“员工当前刚好只有一个环境”反推本轮是业务任务。 */
final class AgentMemoryPolicy {
    private AgentMemoryPolicy() {}

    static boolean controlled(AgentConversationEntity chat) {
        return COLLAB.equals(chat.source()) || SCHEDULE.equals(chat.source())
                && chat.sourceRef() != null && !chat.sourceRef().isBlank();
    }

    static void bind(AgentMapper mapper, AgentConversationEntity chat, AgentScope scope) {
        mapper.insertMemoryBinding(new Binding(chat.id(), chat.agentId(),
                scope == null ? null : scope.businessLineCode(), scope == null ? null : scope.environmentCode(),
                null, null, 0, null, 0));
    }

    static AgentScope boundScope(AgentMapper mapper, AgentConversationEntity chat, AgentScope supplied) {
        if (chat == null || controlled(chat)) return supplied;
        Binding binding = mapper.memoryBinding(chat.id());
        if (binding == null) {
            // 存量会话没有授权摘要。首轮从当前消息开始，不回放此前内容。
            bind(mapper, chat, supplied);
            return supplied;
        }
        if (!chat.agentId().equals(binding.agentId()) || supplied != null && !supplied.equals(binding.scope())) {
            throw new AccessDeniedException("本轮与已有会话的业务范围不一致");
        }
        return binding.scope();
    }

    static Mode mode(AgentConversationEntity chat, AgentDefinitionEntity agent, String actor, AgentScope scope) {
        if (controlled(chat)) return Mode.CONTROLLED;
        if (USER.equals(chat.source())) {
            if (!actor.equals(agent.ownerName()) || !actor.equals(chat.createdBy())) return Mode.NONE;
            return scope == null ? Mode.PRIVATE : Mode.SCOPED;
        }
        // REQ-f28567e3：平台任务轮次，主人自己 @ 时带私人记忆，别人 @ 时不读不写。
        if (AGENT_TASK.equals(chat.source())) return actor.equals(agent.ownerName()) ? Mode.PRIVATE : Mode.NONE;
        if (ORG_TASK.equals(chat.source()) || SIGNAL.equals(chat.source()) || TICKET_RECHECK.equals(chat.source())) {
            if (scope == null) return Mode.NONE; // 已由入队入口确认的人工追问
            if (chat.sourceRef() == null || chat.sourceRef().isBlank()) {
                throw new AccessDeniedException("业务任务缺少有效来源或范围");
            }
            return Mode.SCOPED;
        }
        // REQ-79894896：外部系统的任务与外部对端的回报不读写业务记忆。
        return Mode.NONE;
    }

    static void enqueue(AgentMapper mapper, AgentAccessService access, AgentConversationEntity chat,
                        AgentDefinitionEntity agent, AgentRunEntity run, AgentScope scope) {
        if (chat == null || controlled(chat)) return;
        if (!chat.agentId().equals(run.agentId())) throw new AccessDeniedException("会话归属不一致");
        Mode mode = mode(chat, agent, run.requestedBy(), scope);
        mapper.insertMemoryContext(new Context(run.id(), chat.id(), agent.id(), access.accountId(run.requestedBy()),
                chat.source(), chat.sourceRef(), mode, scope == null ? null : scope.businessLineCode(),
                scope == null ? null : scope.environmentCode(), null, null, 0, 0, "QUEUED", null, null));
    }

    /** 模式只允许收窄：存储核验不过而降级的轮次按 NONE 执行，其余来源、发起人和范围仍须与入队时一致。 */
    static void validate(AgentAccessService access, AgentToolContext tools, AgentConversationEntity chat,
                         AgentDefinitionEntity agent, Context ctx, Binding binding) {
        if (ctx == null || agent == null || chat == null || binding == null
                || !agent.id().equals(ctx.agentId()) || !agent.id().equals(chat.agentId())
                || !agent.id().equals(tools.agentId()) || !agent.id().equals(binding.agentId())
                || !tools.runId().equals(ctx.runId()) || !chat.id().equals(ctx.conversationId())
                || !chat.id().equals(binding.conversationId())
                || ctx.memoryMode() != Mode.NONE && !Objects.equals(binding.scope(), ctx.scope())
                || !Objects.equals(chat.sourceRef(), ctx.sourceRef()) || !chat.source().equals(ctx.source())
                || ctx.actorId() != access.accountId(tools.requestedBy())
                || mode(chat, agent, tools.requestedBy(), ctx.scope()) != ctx.memoryMode()
                && ctx.memoryMode() != Mode.NONE) {
            throw new AccessDeniedException("记忆授权上下文不再有效");
        }
        access.requireRunAuthorization(tools);
        if (ctx.memoryMode() == Mode.SCOPED) {
            if (!tools.spec().scopes().equals(List.of(ctx.scope()))) throw new AccessDeniedException("本轮业务范围不唯一");
            access.requireScope(tools, ctx.scope());
            access.requireMemorySource(tools, chat, ctx.scope());
        }
    }
}
