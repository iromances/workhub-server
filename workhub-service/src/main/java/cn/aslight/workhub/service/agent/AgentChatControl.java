package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentChatFeedback.Input;
import cn.aslight.workhub.service.mcp.AgentChatPreflight;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** 普通对话的控制面。以轮次行锁为边界，外部 I/O 不得持有这把锁。 */
@Service
public class AgentChatControl {
    static final String BLOCK = "chat:blocked";
    static final String PARTIAL = "chat:partial";
    private final AgentMapper db;
    private final AgentRunStore runs;
    private final AgentAccessService access;
    private final AgentExecutionCoordinator coordinator;
    private final AgentRunEventBroadcaster events;
    private final AgentChatPreflight checks;
    private final ObjectMapper json;

    public AgentChatControl(AgentMapper db, AgentRunStore runs, AgentAccessService access,
                            @Lazy AgentExecutionCoordinator coordinator, AgentRunEventBroadcaster events,
                            @Lazy AgentChatPreflight checks, ObjectMapper json) {
        this.db = db;
        this.runs = runs;
        this.access = access;
        this.coordinator = coordinator;
        this.events = events;
        this.checks = checks;
        this.json = json;
    }

    private static void committed(Runnable work) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) { work.run(); return; }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { work.run(); }
        });
    }

    private void signal(String id) {
        committed(() -> events.publish(id, new AgentRunEventBroadcaster.ChatEvent("feedback", Map.of())));
    }

    void submitted(AgentConversationEntity chat, AgentRunEntity run) {
        if (chat.isSystem()) return;
        var context = runs.context(run);
        String reason = checks.check(context, context.spec().objective());
        if (reason != null) {
            blocked(run, "ACCESS_CHECK", reason);
            if (db.rejectQueued(run.id(), reason) != 1) throw new IllegalStateException("轮次状态已改变");
        } else committed(coordinator::wake);
    }

    AgentMessageEntity steer(AgentConversationEntity chat, AgentMessageSendRequest request, String actor) {
        if (chat.isSystem() || request.targetRunId() == null || request.targetRunId().isBlank())
            throw new IllegalArgumentException("请选择普通会话中的当前任务");
        var run = db.lockRun(request.targetRunId());
        if (run == null || !chat.id().equals(run.conversationId()) || !chat.agentId().equals(run.agentId())
                || !actor.equals(run.requestedBy())) throw new AccessDeniedException("无权补充该任务");
        var message = db.findMessage(chat.id(), run.messageId());
        if (message == null || !run.id().equals(message.runId())) throw new IllegalArgumentException("任务已变更");
        var context = runs.context(run);
        access.requireRunAuthorization(context);
        access.requireProcessScope(db.findAgent(chat.agentId()), run);
        String text = request.content().strip();
        if (text.isEmpty() || text.length() > 12000) throw new IllegalArgumentException("补充内容长度应为 1–12000");
        var prior = db.chatInput(chat.id(), request.requestKey());
        if (prior != null) {
            if (!run.id().equals(prior.runId()) || !text.equals(prior.content()) || !actor.equals(prior.sender()))
                throw new IllegalArgumentException("补充消息标识已使用");
            return message;
        }
        if (!Set.of("QUEUED", "RUNNING").contains(run.status()) || run.cancelRequested()
                || db.findEventByKey(run.id(), BLOCK) != null)
            throw new IllegalArgumentException("该任务已结束或正在停止，请确认后重新发送");
        String reason = checks.check(context, text);
        if (reason != null) throw new IllegalArgumentException("未采用这条补充。" + reason);
        var inputs = db.chatInputs(run.id());
        if (inputs.size() >= 100 || inputs.stream().mapToInt(i -> i.content().length()).sum() + text.length() > 60000)
            throw new IllegalArgumentException("本轮补充过多，请精简或开启新会话");
        var input = new Input(UUID.randomUUID().toString(), run.id(), inputs.size()+1, actor, text,
                "RECEIVED", LocalDateTime.now(ZoneOffset.UTC));
        db.insertChatInput(chat.id(), request.requestKey(), input);
        db.touchConversation(chat.id(), input.createdAt());
        signal(run.id());
        return message;
    }

    /** 排队后可能撤权或换了数据源。任何补充已开始投递的失租轮次都不能自动重放。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean ready(String id, String owner) {
        var run = db.lockRun(id);
        runs.requireActive(id, owner);
        var context = runs.context(run);
        String reason = checks.check(context, context.spec().objective());
        for (var input : db.chatInputs(id)) {
            if (reason != null) break;
            if (!"RECEIVED".equals(input.status())) {
                reason = "上次补充的送达情况需核对，未自动重新执行。请确认此前结果后再发送。";
            } else {
                reason = checks.check(context, input.content());
            }
        }
        if (reason == null) return true;
        blocked(run, "START_CHECK", reason);
        runs.finish(id, owner, "FAILED", null, reason);
        return false;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Input> take(String id, String owner) {
        var run = db.lockRun(id);
        if (run == null || !Objects.equals(owner,run.ownerToken()) || !"RUNNING".equals(run.status())
                || db.findEventByKey(id, BLOCK) != null) throw new AgentRunStore.StopRequested("本轮已停止");
        runs.requireActive(id, owner);
        var pending = db.chatInputs(id).stream().filter(i -> "RECEIVED".equals(i.status())).toList();
        for (var input : pending) {
            if (!run.requestedBy().equals(input.sender()) || db.transitionInput(id,input.id(),"RECEIVED","SENDING") != 1)
                throw new AccessDeniedException("补充消息已失效");
        }
        return pending;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void accepted(String run, String owner, String input) {
        if (ownsActiveRun(run, owner) && db.transitionInput(run, input, "SENDING", "ACCEPTED") == 1) signal(run);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void receipt(String run, String owner, String input, boolean delivered) {
        if (!ownsActiveRun(run, owner)) return;
        // 直接注入首个请求或先收到 drained 时没有单独的执行器回执。
        String status = delivered ? "DELIVERED" : "UNCONFIRMED";
        if (db.transitionInput(run, input, "ACCEPTED", status) == 1
                || db.transitionInput(run, input, "SENDING", status) == 1) signal(run);
    }

    private boolean ownsActiveRun(String run, String owner) {
        var current = db.lockRun(run);
        if (current == null || !Objects.equals(current.ownerToken(), owner) || !"RUNNING".equals(current.status())) return false;
        runs.requireActive(run, owner);
        return true;
    }

    static String additions(List<Input> inputs) {
        var b = new StringBuilder();
        for (var i : inputs) b.append("\n\n用户补充（").append(i.ordinal()).append("）\n").append(i.content());
        return b.toString();
    }

    /** 无原生插话协议的执行器在下一次工具调用前先读取补充，旧计划中的动作不执行。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String beforeTool(String token, String expectedRun, String tool) {
        var r = db.findActiveRunByToolToken(token);
        if (r == null || !r.id().equals(expectedRun)) throw new AccessDeniedException("轮次已失效");
        if (!ordinary(r)) return null;
        var run = db.lockRun(r.id());
        if (run == null || !token.equals(run.toolToken()) || !"RUNNING".equals(run.status())
                || run.cancelRequested() || db.findEventByKey(r.id(), BLOCK) != null)
            throw new AccessDeniedException("本轮已停止");
        var partial = db.findEventByKey(r.id(), PARTIAL);
        if (partial != null) {
            var payload = json.readTree(partial.payloadJson());
            if ("OPTIONAL_DENIED".equals(payload.path("reason").asText())) {
                var remaining = AgentChatPreflight.remainingReads(runs.context(run).spec().objective(),
                        payload.path("denied").asText());
                if (!remaining.contains(tool) && !"report_chat_progress".equals(tool))
                    return "可选步骤已被拒绝，请勿重试或替代执行。仅可继续已明确的独立只读操作。";
            }
        }
        if (db.sendingChatInputs(r.id()) > 0) return "用户补充正在送达，当前操作尚未执行。请先按补充内容调整计划。";
        if (db.pendingChatInputs(r.id()) == 0) return null;
        var items = take(r.id(),run.ownerToken());
        if (items.isEmpty()) return null;
        for (var input : items) db.transitionInput(run.id(),input.id(),"SENDING","UNCONFIRMED");
        signal(r.id());
        return "本次操作未执行。用户刚补充了要求，请先回应并调整后续计划，不要重复已经完成的操作。" + additions(items);
    }

    boolean ordinary(AgentRunEntity run) {
        var chat = db.findConversation(run.conversationId());
        return chat != null && !chat.isSystem() && chat.agentId().equals(run.agentId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void denyTool(String token, String expectedRun, String tool, String code, String reason) {
        var active = db.findActiveRunByToolToken(token);
        if (active == null || !active.id().equals(expectedRun) || !ordinary(active)) return;
        var run = db.lockRun(active.id());
        if (!token.equals(run.toolToken()) || !"RUNNING".equals(run.status())) return;
        if (db.findEventByKey(run.id(), BLOCK) != null || run.cancelRequested()) return;
        if (!AgentChatPreflight.remainingReads(runs.context(run).spec().objective(), tool).isEmpty()
                && db.chatInputs(run.id()).isEmpty()) {
            runs.recordToolEvent(run.id(), PARTIAL, "CHAT_PARTIAL", Map.of("reason", "OPTIONAL_DENIED",
                    "notice", "可选读取未通过校验，已跳过。仅继续独立的只读步骤。", "denied", tool, "retryable", false));
            signal(run.id());
            return;
        }
        blocked(run, code, reason);
        if (db.requestCancel(run.id(),run.version(),LocalDateTime.now(ZoneOffset.UTC)) != 1)
            throw new IllegalStateException("任务状态已改变");
        committed(() -> coordinator.interruptBlocked(run.id(), run.ownerToken()));
    }

    private void blocked(AgentRunEntity run, String code, String reason) {
        runs.recordToolEvent(run.id(),BLOCK,"CHAT_BLOCKED",Map.of("reason",code,"notice",reason,"retryable",false));
        signal(run.id());
    }

    AgentChatFeedback feedback(String id, String status) {
        var event = db.findEventByKey(id,BLOCK);
        if (event == null) event = db.findEventByKey(id,PARTIAL);
        return feedback(id,status,event,db.chatInputs(id));
    }

    Map<String, AgentChatFeedback> feedbackForPage(List<AgentMapper.MessageRow> rows) {
        var ids = rows.stream().filter(row -> "ASSISTANT".equals(row.role()) && row.runId() != null)
                .map(AgentMapper.MessageRow::runId).distinct().toList();
        Map<String,AgentChatFeedback> result = new HashMap<>();
        if (ids.isEmpty()) return result;
        var inputs = db.inputsForRuns(ids).stream().collect(java.util.stream.Collectors.groupingBy(Input::runId));
        var outcomes = new HashMap<String,AgentEventEntity>();
        for (var event : db.chatOutcomes(ids)) {
            outcomes.merge(event.runId(),event,(a,b) -> BLOCK.equals(a.eventKey()) ? a : b);
        }
        for (var row : rows) {
            if (!"ASSISTANT".equals(row.role()) || row.runId() == null) continue;
            String id = row.runId();
            var item = feedback(id,row.runStatus(),outcomes.get(id),inputs.getOrDefault(id,List.of()));
            if (item != null) result.put(id,item);
        }
        return result;
    }

    private AgentChatFeedback feedback(String id, String status, AgentEventEntity event, List<Input> records) {
        boolean live = "QUEUED".equals(status) || "RUNNING".equals(status);
        var items = records.stream().map(i -> live || "DELIVERED".equals(i.status()) ? i :
                new Input(i.id(),id,i.ordinal(),i.sender(),i.content(),"UNCONFIRMED",i.createdAt())).toList();
        if (event == null) return items.isEmpty() ? null : new AgentChatFeedback(items,null,null,null);
        var payload = json.readTree(event.payloadJson());
        return new AgentChatFeedback(items, BLOCK.equals(event.eventKey()) ? "BLOCKED" : "PARTIAL",
                payload.path("reason").asText(),payload.path("notice").asText());
    }
}
