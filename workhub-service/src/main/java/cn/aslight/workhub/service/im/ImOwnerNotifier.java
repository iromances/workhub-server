package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.service.notification.NotificationService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REQ-f28567e3：MCP 工具 notify_agent_owner。会话里有人 @ 数字分身，问到要归属人本人拿主意的事（承诺、排期、拍板、审批），
 * 分身不替主人回答，用这个工具把问题转达给主人：给员工归属人发一条站内信，写明谁在哪个群问了什么、为什么需要他处理，
 * 并给出这一轮会话在 WorkHub 里的路径。同一个任务只发一条（去重键 agent-integration-owner-任务号，由站内信表的唯一键保证）。
 * 只对平台任务的轮次开放：不在平台任务轮次里调用一律拒绝。
 */
@Service
public class ImOwnerNotifier {
    /** 去重键前缀，同一个任务重复调用只产生一条站内信。 */
    static final String DEDUPE_PREFIX = "agent-integration-owner-";
    /** 站内信正文里问题与原因两段文字的上限，超出截断，不把整段群聊原样塞给归属人。 */
    private static final int TEXT_LIMIT = 500;

    private final AgentMapper agents;
    private final AgentImTaskMapper tasks;
    private final NotificationService notifications;

    public ImOwnerNotifier(AgentMapper agents, AgentImTaskMapper tasks, NotificationService notifications) {
        this.agents = agents;
        this.tasks = tasks;
        this.notifications = notifications;
    }

    /**
     * MCP 工具 notify_agent_owner 的执行。token 是本轮的工具令牌，由 MCP 运行时从请求里取出；
     * question 是对方问的事，reason 是为什么需要归属人本人处理，groupName 可选（群名以任务记录为准，记录里没有才用它）。
     */
    public Map<String, Object> notifyForChatTurn(String token, String question, String groupName, String reason) {
        if (token == null || token.isBlank()) throw denied();
        AgentRunEntity run = agents.findActiveRunByToolToken(token);
        if (run == null || run.cancelRequested()) throw denied();
        var conversation = run.conversationId() == null ? null : agents.findConversation(run.conversationId());
        if (conversation == null || !AgentConversationEntity.AGENT_TASK.equals(conversation.source())
                || !run.agentId().equals(conversation.agentId())) throw denied();
        var task = tasks.findByImTaskId(conversation.sourceRef());
        var agent = agents.findAgent(run.agentId());
        // 与入队准入同一口径：任务号、会话、发起人三项一致，任务仍在等待发起或轮次尚未收口。
        if (task == null || agent == null || !conversation.id().equals(task.getConversationId())
                || !run.requestedBy().equals(task.getRequesterUsername()) || !taskInProgress(task)) throw denied();
        String asked = requireText(question, "question");
        String why = requireText(reason, "reason");
        String asker = blank(task.getSenderDisplayName()) ? task.getRequesterUsername() : task.getSenderDisplayName().trim();
        String group = !blank(task.getImGroupName()) ? task.getImGroupName().trim()
                : blank(groupName) ? "会话" : groupName.trim();
        String path = "/agents/" + agent.id() + "/conversations/" + conversation.id();
        String title = "你的数字分身转来一个需要你处理的问题：" + agent.name();
        String content = asker + " 在会话「" + group + "」@ 了你的数字分身「" + agent.name() + "」。\n"
                + "问题：" + clip(asked) + "\n"
                + "需要你处理的原因：" + clip(why) + "\n"
                + "对话记录：" + path;
        notifications.createSystemNotification(agent.ownerName(), ImBindingService.NOTIFICATION_TYPE, title, content,
                null, null, DEDUPE_PREFIX + task.getImTaskId());
        var result = new LinkedHashMap<String, Object>();
        result.put("notified", true);
        result.put("conversationPath", path);
        result.put("note", "已把问题转达给数字分身的归属人。请在回复里说明这件事需要他本人确认；同一个任务只会通知一次。");
        return result;
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("notify_agent_owner 只能在平台任务的轮次中调用");
    }

    /** 任务仍在等待发起（已接单）或轮次尚未收口（已发起）。 */
    private static boolean taskInProgress(AgentImTaskEntity task) {
        return AgentImTaskEntity.STATUS_ACCEPTED.equals(task.getStatus())
                || AgentImTaskEntity.STATUS_QUEUED.equals(task.getStatus());
    }

    private static String requireText(String value, String field) {
        if (blank(value)) throw new IllegalArgumentException("notify_agent_owner 需要说明" + ("question".equals(field) ? "问题" : "需要归属人处理的原因"));
        return value.trim();
    }

    private static String clip(String value) {
        return value.length() <= TEXT_LIMIT ? value : value.substring(0, TEXT_LIMIT) + "…";
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
