package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 数字员工会话与消息（REQ-5e0a9e11）：增删查、发送、重发，以及并发和幂等校验。
 * 员工消息的状态由关联运行合成（REPLYING/COMPLETED/FAILED/STOPPED/INTERRUPTED），消息表不单独保存状态；
 * 对话轮次挂在职责执行任务上，复用排队、租约、心跳、取消与预算（入队经 {@link AgentWorkbenchService#enqueueChatTurn}）。
 */
@Service
public class AgentConversationService {
    /** 会话列表摘要长度：最近一条消息截断展示，不落全文。 */
    private static final int PREVIEW_CHARS = 120;
    private final AgentMapper mapper;
    private final AgentAccessService access;
    private final AgentWorkbenchService workbench;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public AgentConversationService(AgentMapper mapper, AgentAccessService access, AgentWorkbenchService workbench, ObjectMapper json) {
        this(mapper, access, workbench, json, Clock.systemUTC());
    }

    AgentConversationService(AgentMapper mapper, AgentAccessService access, AgentWorkbenchService workbench,
                             ObjectMapper json, Clock clock) {
        this.mapper = mapper;
        this.access = access;
        this.workbench = workbench;
        this.json = json;
        this.clock = clock;
    }

    /** 会话列表：keyword 过滤标题、按最近活动倒序；只返回 created_by 为当前用户的会话，员工归属人与 agent:manage 可看全部（Design §3）。 */
    public AgentPage<AgentConversationSummaryResponse> list(String agentId, String keyword, int page, int pageSize, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgent(actor, agent);
        String owner = actor.has("agent:manage") || agent.ownerName().equals(actor.name()) ? null : actor.name();
        String normalizedKeyword = keyword == null || keyword.isBlank() ? null : keyword.trim();
        int size = pageSize(pageSize);
        return new AgentPage<>(mapper.countConversations(agentId, owner, normalizedKeyword),
                mapper.listConversationSummaries(agentId, owner, normalizedKeyword, offset(page, size), size)
                        .stream().map(this::summary).toList());
    }

    @Transactional
    public AgentConversationDetailResponse create(String agentId, AgentConversationCreateRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgent(actor, agent);
        if (!agent.enabled()) throw new IllegalArgumentException("Agent 已停用，不能新建会话");
        String title = request == null || request.title() == null || request.title().isBlank() ? "新对话" : request.title().trim();
        if (title.length() > 200) throw new IllegalArgumentException("会话标题过长");
        var conversation = new AgentConversationEntity(id(), agentId, title, null, null, 0,
                actor.name(), 0, now(), now());
        mapper.insertConversation(conversation);
        audit("CONVERSATION", conversation.id(), "CREATE", actor.name(), Map.of("title", title));
        return detail(agentId, conversation.id(), null, 20, user);
    }

    /** 会话详情与消息：消息按 ordinal 倒序分页（beforeOrdinal 向前翻页，hasMore 表示还有更早的消息），员工消息状态按运行合成。 */
    public AgentConversationDetailResponse detail(String agentId, String conversationId, Integer beforeOrdinal, int pageSize, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgent(actor, agent);
        var conversation = requireConversation(agentId, conversationId);
        requireConversationAccess(actor, agent, conversation);
        int size = pageSize(pageSize);
        // 多取一条用于判断 hasMore，不额外 COUNT 全量
        var rows = mapper.listMessageRows(conversationId, beforeOrdinal, size + 1);
        boolean hasMore = rows.size() > size;
        var deliverables = deliverablesByRun(rows.stream().map(AgentMapper.MessageRow::runId).toList());
        var messages = rows.subList(0, Math.min(rows.size(), size)).stream()
                .map(row -> message(row, deliverables.getOrDefault(row.runId(), List.of()))).toList();
        return new AgentConversationDetailResponse(conversation.id(), conversation.agentId(), conversation.title(),
                conversation.nativeSessionId(), conversation.cliType(), conversation.createdBy(),
                conversation.createdAt(), conversation.updatedAt(), new AgentConversationMessagesResponse(messages, hasMore),
                conversation.version());
    }

    /** 删除会话及其消息与对话轮次（任务轮次不受影响）；有进行中的轮次时拒绝。 */
    @Transactional
    public void delete(String agentId, String conversationId, long expectedVersion, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgent(actor, agent);
        var conversation = mapper.lockConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        // 删除权限：创建人或 agent:manage（Design §3 接口表）；员工归属人单独不够，避免误删他人会话。
        if (!conversation.createdBy().equals(actor.name()) && !actor.has("agent:manage")) {
            throw new AccessDeniedException("只有会话创建人或管理员可以删除会话");
        }
        if (mapper.countActiveChatRunsByConversation(conversationId) > 0) {
            throw new IllegalArgumentException("会话存在进行中的对话轮次，请先停止并等待结束后再删除");
        }
        requireVersion(conversation.version(), expectedVersion);
        audit("CONVERSATION", conversationId, "DELETE", actor.name(), Map.of("title", conversation.title(),
                "deletedMessages", mapper.countMessages(conversationId),
                "deletedChatRuns", mapper.countChatRunsByConversation(conversationId)));
        mapper.deleteDeliverablesByConversation(conversationId);
        mapper.deleteEventsByConversation(conversationId);
        mapper.deleteRunsByConversation(conversationId);
        mapper.deleteMessagesByConversation(conversationId);
        checkChanged(mapper.deleteConversationById(conversationId, conversation.version()));
    }

    /**
     * 发送消息：写入用户消息与一条空的员工消息并排队对话轮次；requestKey 幂等，重复提交返回同一结果。
     * 并发限制（Design §3）：同一会话有进行中的轮次、或同一员工任一会话有进行中的轮次时拒绝。
     */
    @Transactional
    public AgentConversationTurnResponse send(String agentId, String conversationId, AgentMessageSendRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgent(actor, agent);
        var conversation = mapper.lockConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        requireTurnAccess(actor, agent, conversation);
        var existing = mapper.findUserMessageByRequestKey(conversationId, request.requestKey());
        if (existing != null) {
            if (!existing.content().equals(request.content())) {
                throw new IllegalArgumentException("此消息标识已用于另一条消息，请更换后重试");
            }
            return turnResponse(conversationId, existing);
        }
        String content = request.content() == null ? "" : request.content().strip();
        if (content.isEmpty()) throw new IllegalArgumentException("消息内容不能为空");
        if (content.length() > 12000) throw new IllegalArgumentException("消息内容超过 12000 字符上限");
        if (!agent.enabled()) throw new IllegalArgumentException("Agent 已停用，不能发送消息");
        requireNoActiveTurn(agentId, conversationId);
        // 职责执行任务在员工行锁内认领或补建，对话轮次挂在其上（REQ-7fecce00 + REQ-5e0a9e11）。
        workbench.dutyTask(agentId, user);
        int ordinal = mapper.nextMessageOrdinal(conversationId);
        var userMessage = new AgentMessageEntity(id(), conversationId, agentId, ordinal, "USER",
                content, null, request.requestKey(), actor.name(), now());
        mapper.insertMessage(userMessage);
        var assistant = new AgentMessageEntity(id(), conversationId, agentId, ordinal + 1, "ASSISTANT",
                "", null, null, actor.name(), now());
        mapper.insertMessage(assistant);
        // trigger 由用户消息派生，(task_id,trigger_key) 唯一键兜底幂等；重试经 retry: 前缀错开。
        var run = workbench.enqueueChatTurn(agentId, conversationId, assistant.id(), "chat:" + userMessage.id(), content, actor.name());
        checkChanged(mapper.updateMessageRun(assistant.id(), run.id()));
        mapper.touchConversation(conversationId, now());
        // 审计不落正文全文，只落长度与 requestKey（Design §4）。
        audit("CONVERSATION", conversationId, "SEND", actor.name(), Map.of("messageId", userMessage.id(),
                "requestKey", request.requestKey(), "contentLength", content.length(), "runId", run.id()));
        return turnResponse(conversationId, userMessage);
    }

    /** 重发：仅对最后一条已失败或已停止的员工回复生效，原消息换新运行（不换消息）。 */
    @Transactional
    public AgentConversationTurnResponse retry(String agentId, String conversationId, String messageId,
                                               AgentMessageRetryRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgent(actor, agent);
        var conversation = mapper.lockConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        requireTurnAccess(actor, agent, conversation);
        var message = mapper.findMessage(conversationId, messageId);
        if (message == null) throw new IllegalArgumentException("消息不存在");
        if (!"ASSISTANT".equals(message.role())) throw new IllegalArgumentException("只能重发数字员工的回复消息");
        var last = mapper.lastMessage(conversationId);
        if (last == null || !last.id().equals(messageId)) throw new IllegalArgumentException("只能重发会话中最后一条消息");
        // 幂等先于状态校验：首次重发后消息已指向新运行（排队中），重复 requestKey 须直接返回同一结果。
        String triggerKey = "retry:" + messageId + ":" + request.requestKey();
        if (workbench.findRunByTrigger(agentId, triggerKey) != null) {
            var priorUser = mapper.findMessageByOrdinal(conversationId, message.ordinal() - 1);
            return turnResponse(conversationId, priorUser == null || !"USER".equals(priorUser.role()) ? null : priorUser);
        }
        var run = message.runId() == null ? null : mapper.findRun(message.runId());
        if (run == null || !Set.of("FAILED", "CANCELLED").contains(run.status())) {
            throw new IllegalArgumentException("当前消息状态不能重发，仅失败或已停止的回复可重发");
        }
        if (!agent.enabled()) throw new IllegalArgumentException("Agent 已停用，不能发送消息");
        requireNoActiveTurn(agentId, conversationId);
        workbench.dutyTask(agentId, user);
        var previousUserMessage = mapper.findMessageByOrdinal(conversationId, message.ordinal() - 1);
        String objective = previousUserMessage == null || !"USER".equals(previousUserMessage.role())
                ? "" : previousUserMessage.content();
        var next = workbench.enqueueChatTurn(agentId, conversationId, messageId, triggerKey, objective, actor.name());
        checkChanged(mapper.updateMessageRun(messageId, next.id()));
        mapper.touchConversation(conversationId, now());
        audit("CONVERSATION", conversationId, "RETRY", actor.name(), Map.of("messageId", messageId,
                "requestKey", request.requestKey(), "previousRunId", run.id(), "runId", next.id()));
        return turnResponse(conversationId, previousUserMessage);
    }

    /** 会话可见性：仅创建人可见；员工归属人与 agent:manage 可看全部（管理需要）。 */
    private void requireConversationAccess(AgentAccessService.Actor actor, AgentDefinitionEntity agent, AgentConversationEntity conversation) {
        if (!conversation.createdBy().equals(actor.name()) && !agent.ownerName().equals(actor.name()) && !actor.has("agent:manage")) {
            throw new AccessDeniedException("无权查看该会话");
        }
    }

    /** 发送/重发的操作口径（REQ-5e0a9e11）：发起人为归属人或 agent:manage（配合 enqueueChatTurn 的 agent:task:operate）。 */
    private void requireTurnAccess(AgentAccessService.Actor actor, AgentDefinitionEntity agent, AgentConversationEntity conversation) {
        if (!conversation.createdBy().equals(actor.name()) && !agent.ownerName().equals(actor.name()) && !actor.has("agent:manage")) {
            throw new AccessDeniedException("无权在该会话中发送消息");
        }
    }

    /** 并发限制：同一会话有进行中的轮次、或同一员工任一会话有进行中的轮次时拒绝并说明原因。 */
    private void requireNoActiveTurn(String agentId, String conversationId) {
        if (mapper.countActiveChatRunsByConversation(conversationId) > 0) {
            throw new IllegalStateException("当前会话正在回复中，请等待本轮完成后再发送");
        }
        if (mapper.countActiveChatRuns(agentId) > 0) {
            throw new IllegalStateException("该数字员工正在回复其他会话的消息，请稍后再发");
        }
    }

    private AgentConversationEntity requireConversation(String agentId, String conversationId) {
        var conversation = mapper.findConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        return conversation;
    }

    /** 发送/重发的统一响应：按已落的用户消息回读员工消息与其运行（run 为现有 AgentRunResponse 形状）。 */
    private AgentConversationTurnResponse turnResponse(String conversationId, AgentMessageEntity userMessage) {
        var assistant = mapper.lastMessage(conversationId);
        var run = assistant == null || assistant.runId() == null ? null : mapper.findRun(assistant.runId());
        var deliverables = deliverablesByRun(List.of(assistant == null ? null : assistant.runId()));
        return new AgentConversationTurnResponse(userMessage == null ? null : message(row(userMessage, null), List.of()),
                assistant == null ? null : message(row(assistant, run), deliverables.getOrDefault(assistant.runId(), List.of())),
                run == null ? null : workbench.runResponse(run));
    }

    private AgentConversationSummaryResponse summary(AgentMapper.ConversationSummaryRow row) {
        // 回复中的轮次员工消息尚为空文，摘要回落到最近一条用户消息
        String preview = row.lastMessageContent() == null ? "" : row.lastMessageContent().strip();
        if (preview.isEmpty() && row.lastUserContent() != null) preview = row.lastUserContent().strip();
        if (preview.length() > PREVIEW_CHARS) preview = preview.substring(0, PREVIEW_CHARS) + "…";
        return new AgentConversationSummaryResponse(row.id(), row.agentId(), row.title(), row.activeTurns() > 0,
                row.activeRunId(), preview, row.createdBy(), row.createdAt(), row.updatedAt(), row.version());
    }

    /** 员工消息状态按运行合成：QUEUED/RUNNING/CANCELLING→回复中，COMPLETED→完成，FAILED→失败（可重发），CANCELLED→已停止（可重发），其余→已中断。 */
    private AgentMessageResponse message(AgentMapper.MessageRow row, List<AgentDeliverableResponse> deliverables) {
        String status = null;
        boolean retryAllowed = false;
        if ("ASSISTANT".equals(row.role())) {
            status = switch (row.runStatus() == null ? "" : row.runStatus()) {
                case "QUEUED", "RUNNING", "CANCELLING" -> "REPLYING";
                case "COMPLETED" -> "COMPLETED";
                case "FAILED" -> "FAILED";
                case "CANCELLED" -> "STOPPED";
                default -> "INTERRUPTED";
            };
            retryAllowed = Set.of("FAILED", "CANCELLED").contains(row.runStatus());
        }
        return new AgentMessageResponse(row.id(), row.conversationId(), row.agentId(), row.ordinal(), row.role(),
                row.content(), row.runId(), status, retryAllowed, row.runInteraction(), row.runTaskId(),
                row.runErrorMessage(), deliverables, row.createdAt());
    }

    /** REQ-5e0a9e11 T-15：消息附件视图按 run 一次取回（不含 content 大字段），同一 run 的消息共享附件列表。 */
    private Map<String, List<AgentDeliverableResponse>> deliverablesByRun(List<String> runIds) {
        var ids = runIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        return mapper.listDeliverableViewsByRuns(ids).stream()
                .map(entity -> new AgentDeliverableResponse(entity.id(), entity.agentId(), entity.runId(), entity.messageId(), entity.filename(),
                        entity.contentType(), entity.sizeBytes(), entity.sha256(), entity.description(), entity.createdAt()))
                .collect(java.util.stream.Collectors.groupingBy(AgentDeliverableResponse::runId));
    }

    private static AgentMapper.MessageRow row(AgentMessageEntity entity, AgentRunEntity run) {
        return new AgentMapper.MessageRow(entity.id(), entity.conversationId(), entity.agentId(), entity.ordinal(),
                entity.role(), entity.content(), entity.runId(), entity.requestKey(), entity.createdBy(), entity.createdAt(),
                run == null ? null : run.status(), run == null ? null : run.interaction(),
                run == null ? null : run.taskId(), run == null ? null : run.errorMessage());
    }

    private void audit(String type, String objectId, String action, String actor, Object payload) {
        mapper.insertAudit(id(), type, objectId, action, actor, json.writeValueAsString(payload), now());
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private static String id() { return UUID.randomUUID().toString(); }
    private static int pageSize(int size) { return Math.clamp(size, 1, 100); }
    private static int offset(int page, int size) { return Math.multiplyExact(Math.max(page, 1) - 1, size); }
    private static void checkChanged(int rows) { if (rows != 1) throw new IllegalStateException("状态已变化，请刷新后重试"); }
    private static void requireVersion(long actual, long expected) {
        if (actual != expected) throw new IllegalStateException("版本已变化，请刷新后重试");
    }
}
