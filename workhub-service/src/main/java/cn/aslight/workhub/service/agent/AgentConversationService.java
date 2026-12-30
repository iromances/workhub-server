package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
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
 * 员工消息的状态由关联轮次合成（REPLYING/COMPLETED/FAILED/STOPPED/INTERRUPTED），消息表不单独保存状态；
 * 轮次入队经 {@link AgentWorkbenchService#enqueueTurn}，复用排队、租约、心跳与取消。
 * 系统发起的工作（REQ-c051a911：定时、需求 AI 开发、问题修复）由 {@link #startSystemTurn} 建会话并写入第一条使用者消息；
 * 会话里 @ 数字分身的任务（REQ-f28567e3）由 {@link #startImTurn} 发起，发起人是 @ 的人，不是员工归属人。
 */
@Service
public class AgentConversationService {
    @Autowired
    AgentChatControl control;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolEvidence patrolEvidence;
    /** REQ-2f35ccc2：删除会话时一并清理它的组织任务；延迟注入，未配置时跳过。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private AgentOrgTasks orgTasks;
    /** REQ-f28567e3：平台任务的轮次在建好会话后把会话登记到任务记录上，准入据此核对；未装配时发起不了平台任务轮次。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private cn.aslight.workhub.dao.im.AgentImTaskMapper imTasks;
    /** 会话列表摘要长度：最近一条消息截断展示，不落全文。 */
    private static final int PREVIEW_CHARS = 120;
    private final AgentMapper mapper;
    private final AgentAccessService access;
    private final AgentWorkbenchService workbench;
    private final AgentReportService reports;
    private final AgentMonitorRunMapper monitorRuns;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public AgentConversationService(AgentMapper mapper, AgentAccessService access, AgentWorkbenchService workbench,
                                    AgentReportService reports, AgentMonitorRunMapper monitorRuns, ObjectMapper json) {
        this(mapper, access, workbench, reports, monitorRuns, json, Clock.systemUTC());
    }

    AgentConversationService(AgentMapper mapper, AgentAccessService access, AgentWorkbenchService workbench,
                             AgentReportService reports, AgentMonitorRunMapper monitorRuns, ObjectMapper json, Clock clock) {
        this.mapper = mapper;
        this.access = access;
        this.workbench = workbench;
        this.reports = reports;
        this.monitorRuns = monitorRuns;
        this.json = json;
        this.clock = clock;
    }

    /** 会话列表：keyword 过滤标题、按最近活动倒序；员工归属人与 agent:manage 可看全部，其他人只看自己发起的会话。 */
    public AgentPage<AgentConversationSummaryResponse> list(String agentId, String keyword, int page, int pageSize, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgentUse(actor, agent);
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
        access.requireAgentUse(actor, agent);
        if (!agent.enabled()) throw new IllegalArgumentException("数字员工已停用，不能新建会话");
        String title = request == null || request.title() == null || request.title().isBlank() ? "新对话" : request.title().trim();
        if (title.length() > 200) throw new IllegalArgumentException("会话标题过长");
        var selection = workbench.validateConversationModel(agent,
                request == null ? null : request.model(),
                request == null ? null : request.reasoningLevel());
        var conversation = new AgentConversationEntity(id(), agentId, title, null, null, 0,
                actor.name(), 0, now(), now(), AgentConversationEntity.USER, null,
                selection.model(), selection.reasoningLevel());
        AgentScope scope = request == null ? null : request.memoryScope();
        if (scope != null) {
            if (!agent.ownerName().equals(actor.name())) throw new AccessDeniedException("只有归属人可绑定记忆范围");
            access.requireMemoryScope(agent, scope);
        }
        mapper.insertConversation(conversation);
        AgentMemoryPolicy.bind(mapper, conversation, scope);
        audit("CONVERSATION", conversation.id(), "CREATE", actor.name(), Map.of("title", title));
        return detail(agentId, conversation.id(), null, 20, user);
    }

    /** 设置当前会话的模型与推理档位覆盖（REQ-a94537c5）：仅 CLI 接入有效，对之后新发送的消息生效，随时可改或恢复默认。 */
    @Transactional
    public AgentConversationModelResponse updateModel(String agentId, String conversationId,
                                                      AgentConversationModelRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgentUse(actor, agent);
        var conversation = mapper.lockConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        requireTurnAccess(actor, agent, conversation);
        var selection = workbench.validateConversationModel(agent,
                request == null ? null : request.model(),
                request == null ? null : request.reasoningLevel());
        var now = now();
        checkChanged(mapper.updateConversationModel(conversationId, selection.model(), selection.reasoningLevel(), now));
        audit("CONVERSATION", conversationId, "UPDATE_MODEL", actor.name(), Map.of(
                "model", selection.model() == null ? "" : selection.model(),
                "reasoningLevel", selection.reasoningLevel() == null ? "" : selection.reasoningLevel()));
        return new AgentConversationModelResponse(conversationId, selection.model(), selection.reasoningLevel(), now, conversation.version());
    }

    /** 会话详情与消息：消息按 ordinal 倒序分页（beforeOrdinal 向前翻页，hasMore 表示还有更早的消息），员工消息状态按轮次合成。 */
    public AgentConversationDetailResponse detail(String agentId, String conversationId, Integer beforeOrdinal, int pageSize, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgentUse(actor, agent);
        var conversation = requireConversation(agentId, conversationId);
        requireConversationAccess(actor, agent, conversation);
        int size = pageSize(pageSize);
        // 多取一条用于判断 hasMore，不额外 COUNT 全量
        var rows = mapper.listMessageRows(conversationId, beforeOrdinal, size + 1);
        boolean hasMore = rows.size() > size;
        var runIds = rows.stream().map(AgentMapper.MessageRow::runId).toList();
        var deliverables = deliverablesByRun(runIds);
        var thinkingMap = thinkingByRun(runIds);
        var processMap = processByRun(runIds);
        var visible = access.processVisibility(agent);
        var feedback = control == null ? new java.util.HashMap<String,AgentChatFeedback>() : control.feedbackForPage(rows);
        var messages = rows.subList(0, Math.min(rows.size(), size)).stream()
                .map(row -> {
                    var thinking = thinkingMap.get(row.runId());
                    var process = processMap.get(row.runId());
                    boolean allowed = (!feedback.containsKey(row.runId()) && process == null && thinking == null) || (row.agentId().equals(agentId)
                            && row.conversationId().equals(conversationId) && visible.test(row.processSpecification()));
                    return message(row, deliverables.getOrDefault(row.runId(), List.of()), allowed ? thinking : null,
                            allowed ? process : null, allowed ? feedback.get(row.runId()) : null);
                }).toList();
        return new AgentConversationDetailResponse(conversation.id(), conversation.agentId(), conversation.title(),
                conversation.nativeSessionId(), conversation.cliType(), conversation.createdBy(),
                conversation.source(), conversation.createdAt(), conversation.updatedAt(),
                new AgentConversationMessagesResponse(messages, hasMore), conversation.version(),
                conversation.model(), conversation.reasoningLevel());
    }

    /** 删除会话及其消息、轮次、事件、交付物、报告与监测关联；工单属员工，不随会话删除；有进行中的轮次时拒绝。 */
    @Transactional
    public void delete(String agentId, String conversationId, long expectedVersion, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgentUse(actor, agent);
        var conversation = mapper.lockConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        // 删除权限：创建人或 agent:manage；员工归属人单独不够，避免误删他人会话。
        if (!conversation.createdBy().equals(actor.name()) && !actor.has("agent:manage")) {
            throw new AccessDeniedException("只有会话创建人或管理员可以删除会话");
        }
        if (mapper.countActiveRunsByConversation(conversationId) > 0) {
            throw new IllegalArgumentException("会话存在进行中的对话轮次，请先停止并等待结束后再删除");
        }
        requireVersion(conversation.version(), expectedVersion);
        if (patrolEvidence != null) patrolEvidence.guard(agentId, conversationId);
        audit("CONVERSATION", conversationId, "DELETE", actor.name(), Map.of("title", conversation.title(),
                "deletedMessages", mapper.countMessages(conversationId),
                "deletedRuns", mapper.countRunsByConversation(conversationId)));
        if (control != null) mapper.deleteChatInputs(conversationId);
        monitorRuns.deleteByConversation(conversationId);
        reports.deleteConversation(conversationId);
        // 组织任务随它的会话删除，任务的会话与轮次引用因此不会悬空。
        if (orgTasks != null) orgTasks.deleteByConversation(conversationId);
        mapper.deleteConversationMemoryContexts(conversationId);
        mapper.deleteConversationMemoryBinding(conversationId);
        workbench.cleanupMemory(agentId, conversationId, actor.name());
        mapper.deleteDeliverablesByConversation(conversationId);
        mapper.deleteEventsByConversation(conversationId);
        mapper.deleteRunsByConversation(conversationId);
        mapper.deleteMessagesByConversation(conversationId);
        checkChanged(mapper.deleteConversationById(conversationId, conversation.version()));
    }

    /**
     * 发送消息：写入用户消息与一条空的员工消息并排队对话轮次；requestKey 幂等，重复提交返回同一结果。
     * STEER 只向指定轮次追加。旧客户端继续按会话内消息顺序排队，其他普通会话可并行。
     */
    @Transactional
    public AgentConversationTurnResponse send(String agentId, String conversationId, AgentMessageSendRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgentUse(actor, agent);
        var conversation = mapper.lockConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        requireTurnAccess(actor, agent, conversation);
        var existing = mapper.findUserMessageByRequestKey(conversationId, request.requestKey());
        if ("STEER".equals(request.intent())) {
            if (existing != null || control == null) throw new IllegalArgumentException("该消息不能作为补充发送");
            var assistant = control.steer(conversation, request, actor.name());
            return turnResponse(null, assistant);
        }
        if ((request.intent() != null && !"START".equals(request.intent())) || request.targetRunId() != null)
            throw new IllegalArgumentException("无效的发送方式");
        if (control != null && mapper.chatInput(conversationId, request.requestKey()) != null)
            throw new IllegalArgumentException("消息标识已用于补充");
        if (existing != null) {
            if (!existing.content().equals(request.content())) {
                throw new IllegalArgumentException("此消息标识已用于另一条消息，请更换后重试");
            }
            var pairedAssistant = mapper.findMessageByOrdinal(conversationId, existing.ordinal() + 1);
            return turnResponse(existing, pairedAssistant);
        }
        String content = request.content() == null ? "" : request.content().strip();
        if (content.isEmpty()) throw new IllegalArgumentException("消息内容不能为空");
        if (content.length() > 12000) throw new IllegalArgumentException("消息内容超过 12000 字符上限");
        if (!agent.enabled()) throw new IllegalArgumentException("数字员工已停用，不能发送消息");
        var userMessage = appendUserMessage(conversation, content, request.requestKey(), actor.name());
        var assistant = appendAssistantMessage(conversation, actor.name());
        // trigger 由用户消息派生，(agent_id, trigger_key) 唯一键兜底幂等；重试经 retry: 前缀错开。
        var run = workbench.enqueueTurn(agentId, conversationId, assistant.id(), "chat:" + userMessage.id(), content, actor.name());
        checkChanged(mapper.updateMessageRun(assistant.id(), run.id()));
        if (control != null) control.submitted(conversation, run);
        mapper.touchConversation(conversationId, now());
        // 审计不落正文全文，只落长度与 requestKey。
        audit("CONVERSATION", conversationId, "SEND", actor.name(), Map.of("messageId", userMessage.id(),
                "requestKey", request.requestKey(), "contentLength", content.length(), "runId", run.id()));
        return turnResponse(userMessage, mapper.findMessage(conversationId, assistant.id()));
    }

    /** 重发：仅对最后一条已失败或已停止的员工回复生效，原消息换新轮次（不换消息）。 */
    @Transactional
    public AgentConversationTurnResponse retry(String agentId, String conversationId, String messageId,
                                               AgentMessageRetryRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.lockAgent(agentId);
        access.requireAgentUse(actor, agent);
        var conversation = mapper.lockConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        requireTurnAccess(actor, agent, conversation);
        var message = mapper.findMessage(conversationId, messageId);
        if (message == null) throw new IllegalArgumentException("消息不存在");
        if (!"ASSISTANT".equals(message.role())) throw new IllegalArgumentException("只能重发数字员工的回复消息");
        var last = mapper.lastMessage(conversationId);
        if (last == null || !last.id().equals(messageId)) throw new IllegalArgumentException("只能重发会话中最后一条消息");
        // 幂等先于状态校验：首次重发后消息已指向新轮次（排队中），重复 requestKey 须直接返回同一结果。
        String triggerKey = "retry:" + messageId + ":" + request.requestKey();
        if (workbench.findRunByTrigger(agentId, triggerKey) != null) {
            var priorUser = mapper.findMessageByOrdinal(conversationId, message.ordinal() - 1);
            return turnResponse(priorUser == null || !"USER".equals(priorUser.role()) ? null : priorUser, message);
        }
        var run = message.runId() == null ? null : mapper.findRun(message.runId());
        if (run == null || !Set.of("FAILED", "CANCELLED").contains(run.status())) {
            throw new IllegalArgumentException("当前消息状态不能重发，仅失败或已停止的回复可重发");
        }
        if (!agent.enabled()) throw new IllegalArgumentException("数字员工已停用，不能发送消息");
        requireNoActiveTurn(conversationId);
        var previousUserMessage = mapper.findMessageByOrdinal(conversationId, message.ordinal() - 1);
        String objective = previousUserMessage == null || !"USER".equals(previousUserMessage.role())
                ? "" : previousUserMessage.content();
        var next = workbench.enqueueTurn(agentId, conversationId, messageId, triggerKey, objective, actor.name());
        checkChanged(mapper.updateMessageRun(messageId, next.id()));
        if (control != null) control.submitted(conversation, next);
        mapper.touchConversation(conversationId, now());
        audit("CONVERSATION", conversationId, "RETRY", actor.name(), Map.of("messageId", messageId,
                "requestKey", request.requestKey(), "previousRunId", run.id(), "runId", next.id()));
        return turnResponse(previousUserMessage, mapper.findMessage(conversationId, messageId));
    }

    /** 系统发起的一轮对话：会话、平台写入的使用者消息与排队中的轮次。 */
    public record SystemTurn(String conversationId, String userMessageId, AgentRunEntity run) {
    }

    /**
     * 系统发起一轮对话（REQ-c051a911）：平台建会话并写入第一条使用者消息，之后与人工对话完全一致，可以追问。
     * 定时每次新开会话；需求开发与问题修复按来源与关联对象复用会话，再次发起即在同一会话追加消息。
     * requestedBy 是轮次发起人（定时为员工归属人），须经与人工对话相同的准入。
     */
    @Transactional
    public SystemTurn startSystemTurn(String agentId, String source, String sourceRef, String title, String content, String requestedBy) {
        return startPatrolTurn(agentId,source,sourceRef,title,content,requestedBy,null);
    }

    /**
     * 平台任务发起一轮（REQ-f28567e3）：群成员在接入平台里 @ 数字分身，平台替数字员工开一轮；发起人是 @ 的人，不是员工归属人。
     * 每个任务各开一个会话（sourceRef 是平台任务号）。会话建好后、入队前写入模型和推理强度——会话级覆盖只在这一步写
     * 才赶得上入队时的快照——并把会话登记到任务记录上，入队与执行中的准入据此放行。同一个任务只能发起一次。
     * model 为空表示沿用员工自己的模型。
     */
    @Transactional
    public SystemTurn startImTurn(String agentId, String sourceRef, String title, String content, String requestedBy,
                                  AgentConfigurationModelService.Selection model) {
        if (sourceRef == null || sourceRef.isBlank()) throw new IllegalArgumentException("平台任务号不能为空");
        return startTurn(agentId, AgentConversationEntity.AGENT_TASK, sourceRef, title, content, requestedBy, null,
                (agent, conversation) -> prepareImTurn(agent, conversation, model));
    }

    /** 平台任务轮次入队前的两件事：写会话级模型（与页面换模型同一套校验，且须是员工当前接入上的模型），再把会话登记到任务记录上。 */
    private void prepareImTurn(AgentDefinitionEntity agent, AgentConversationEntity conversation,
                               AgentConfigurationModelService.Selection model) {
        if (imTasks == null) throw new IllegalStateException("平台任务存储未装配，不能发起平台任务轮次");
        var now = now();
        if (model != null) {
            // 会话级覆盖只换模型名，接入仍是员工自己的：别的接入上的模型在这里写不进去，入队后也跑不起来。
            var current = json.readValue(agent.configurationJson(), AgentConfiguration.class);
            if (model.providerConfigId() != null && !model.providerConfigId().equals(current.providerConfigId())) {
                throw new IllegalArgumentException("所选模型不在该数字员工当前的 AI 接入上，不能用于平台任务轮次");
            }
            var selection = workbench.validateConversationModel(agent, model.model(), model.reasoningLevel());
            checkChanged(mapper.updateConversationModel(conversation.id(), selection.model(), selection.reasoningLevel(), now));
        }
        var task = imTasks.findByImTaskId(conversation.sourceRef());
        if (task == null) throw new IllegalArgumentException("平台任务不存在: " + conversation.sourceRef());
        if (imTasks.bindConversation(task.getId(), conversation.id(), now) != 1) {
            throw new IllegalStateException("平台任务已发起过轮次或已不在待发起状态");
        }
    }

    @Transactional
    public SystemTurn startPatrolTurn(String agentId,String source,String sourceRef,String title,String content,
                                      String requestedBy,AgentScope scope) {
        return startTurn(agentId,source,sourceRef,title,content,requestedBy,scope,null);
    }

    /**
     * 系统发起的共用流程：建会话或按来源对象复用会话，写入使用者消息与空的员工消息，入队并留审计。
     * prepared 在会话建好（或复用）之后、写入消息和入队之前执行；平台任务轮次用它写会话级模型并登记任务，定时与巡检不传。
     */
    private SystemTurn startTurn(String agentId,String source,String sourceRef,String title,String content,
                                 String requestedBy,AgentScope scope,
                                 java.util.function.BiConsumer<AgentDefinitionEntity,AgentConversationEntity> prepared) {
        if (!AgentConversationEntity.isKnownSource(source) || AgentConversationEntity.USER.equals(source)) {
            throw new IllegalArgumentException("系统发起的会话须带系统来源: " + source);
        }
        var agent = mapper.lockAgent(agentId);
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        String normalizedTitle = title == null || title.isBlank() ? "系统会话" : title.trim();
        if (normalizedTitle.length() > 200) throw new IllegalArgumentException("会话标题过长");
        var conversation = AgentConversationEntity.SCHEDULE.equals(source) ? null
                : mapper.findConversationBySource(agentId, source, sourceRef);
        // 同一工单待上线与已上线的环境可以不同，不能沿用上一次复查的范围和原生会话。
        if (conversation != null && scope != null && (AgentConversationEntity.TICKET_RECHECK.equals(source)
                || AgentConversationEntity.SIGNAL.equals(source))) {
            var binding = mapper.memoryBinding(conversation.id());
            if (binding == null || !scope.equals(binding.scope())) conversation = null;
        }
        if (conversation == null) {
            conversation = new AgentConversationEntity(id(), agentId, normalizedTitle, null, null, 0, requestedBy, 0, now(), now(),
                    source, sourceRef);
            mapper.insertConversation(conversation);
            audit("CONVERSATION", conversation.id(), "CREATE", requestedBy, Map.of("title", normalizedTitle, "source", source, "sourceRef", String.valueOf(sourceRef)));
        }
        if (prepared != null) prepared.accept(agent, conversation);
        var userMessage = appendUserMessage(conversation, content, null, requestedBy);
        var assistant = appendAssistantMessage(conversation, requestedBy);
        var run = scope==null ? workbench.enqueueTurn(agentId, conversation.id(), assistant.id(), "system:" + userMessage.id(), content, requestedBy)
                : workbench.enqueueScoped(agentId,conversation.id(),assistant.id(),"system:"+userMessage.id(),content,requestedBy,scope);
        checkChanged(mapper.updateMessageRun(assistant.id(), run.id()));
        mapper.touchConversation(conversation.id(), now());
        audit("CONVERSATION", conversation.id(), "SEND", requestedBy, Map.of("messageId", userMessage.id(),
                "source", source, "contentLength", content.length(), "runId", run.id()));
        return new SystemTurn(conversation.id(), userMessage.id(), run);
    }

    /** 会话可见性：创建人、员工归属人与 agent:manage 可看；其他人不可见。 */
    private void requireConversationAccess(AgentAccessService.Actor actor, AgentDefinitionEntity agent, AgentConversationEntity conversation) {
        if (!conversation.createdBy().equals(actor.name()) && !agent.ownerName().equals(actor.name()) && !actor.has("agent:manage")) {
            throw new AccessDeniedException("无权查看该会话");
        }
    }

    /** 发送/重发的操作口径：发起人为会话创建人、员工归属人或 agent:manage（配合入队的 agent:task:operate）。 */
    private void requireTurnAccess(AgentAccessService.Actor actor, AgentDefinitionEntity agent, AgentConversationEntity conversation) {
        if (!conversation.createdBy().equals(actor.name()) && !agent.ownerName().equals(actor.name()) && !actor.has("agent:manage")) {
            throw new AccessDeniedException("无权在该会话中发送消息");
        }
    }

    /** 同一会话同一时间只进行一轮，保证消息顺序；其他会话与系统发起的轮次由派发循环按员工串行。 */
    private void requireNoActiveTurn(String conversationId) {
        if (mapper.countActiveRunsByConversation(conversationId) > 0) {
            throw new IllegalStateException("当前会话正在回复中，请等待本轮完成后再发送");
        }
    }

    private AgentMessageEntity appendUserMessage(AgentConversationEntity conversation, String content, String requestKey, String createdBy) {
        int ordinal = mapper.nextMessageOrdinal(conversation.id());
        var message = new AgentMessageEntity(id(), conversation.id(), conversation.agentId(), ordinal, "USER",
                content, null, requestKey, createdBy, now());
        mapper.insertMessage(message);
        return message;
    }

    private AgentMessageEntity appendAssistantMessage(AgentConversationEntity conversation, String createdBy) {
        var message = new AgentMessageEntity(id(), conversation.id(), conversation.agentId(), mapper.nextMessageOrdinal(conversation.id()), "ASSISTANT",
                "", null, null, createdBy, now());
        mapper.insertMessage(message);
        return message;
    }

    private AgentConversationEntity requireConversation(String agentId, String conversationId) {
        var conversation = mapper.findConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        return conversation;
    }

    /** 发送/重发的统一响应：按配对的员工消息回读轮次（同会话多条排队时不误取最后一条消息）。 */
    private AgentConversationTurnResponse turnResponse(AgentMessageEntity userMessage, AgentMessageEntity assistant) {
        var run = assistant == null || assistant.runId() == null ? null : mapper.findRun(assistant.runId());
        var runIds = assistant == null || assistant.runId() == null ? List.<String>of() : List.of(assistant.runId());
        var deliverables = deliverablesByRun(runIds);
        var thinkingMap = thinkingByRun(runIds);
        var process = processByRun(runIds);
        if (run != null && (control != null || !thinkingMap.isEmpty() || !process.isEmpty())) {
            if (!run.messageId().equals(assistant.id()) || !run.conversationId().equals(assistant.conversationId())
                    || !run.agentId().equals(assistant.agentId())) throw new AccessDeniedException("消息与轮次不匹配");
            access.requireProcessScope(mapper.findAgent(run.agentId()), run);
        }
        return new AgentConversationTurnResponse(userMessage == null ? null : message(row(userMessage, run, 0), List.of(), null, null, null),
                assistant == null ? null : message(row(assistant, run, run == null ? 0 : reportCount(run.id())),
                        deliverables.getOrDefault(assistant.runId(), List.of()), thinkingMap.get(assistant.runId()),
                        process.get(assistant.runId()), control == null || run == null ? null
                                : control.feedback(run.id(),run.status())),
                run == null ? null : workbench.runResponse(run));
    }

    private AgentConversationSummaryResponse summary(AgentMapper.ConversationSummaryRow row) {
        // 回复中的轮次员工消息尚为空文，摘要回落到最近一条用户消息
        String preview = row.lastMessageContent() == null ? "" : row.lastMessageContent().strip();
        if (preview.isEmpty() && row.lastUserContent() != null) preview = row.lastUserContent().strip();
        if (preview.length() > PREVIEW_CHARS) preview = preview.substring(0, PREVIEW_CHARS) + "…";
        return new AgentConversationSummaryResponse(row.id(), row.agentId(), row.title(), row.activeTurns() > 0,
                row.activeRunId(), preview, row.createdBy(), row.source(), row.createdAt(), row.updatedAt(), row.version());
    }

    private record ThinkingView(String text, Long durationMs) { }

    /** 员工消息状态按轮次合成：QUEUED/RUNNING/CANCELLING→回复中，COMPLETED→完成，FAILED→失败（可重发），CANCELLED→已停止（可重发），其余→已中断。 */
    private AgentMessageResponse message(AgentMapper.MessageRow row, List<AgentDeliverableResponse> deliverables,
                                         ThinkingView thinking, AgentChatProcess.Summary process, AgentChatFeedback feedback) {
        String status = null;
        boolean retryAllowed = false;
        String thinkingText = null;
        Long thinkingDurationMs = null;
        if ("ASSISTANT".equals(row.role())) {
            status = messageStatus(row.runStatus());
            retryAllowed = Set.of("FAILED", "CANCELLED").contains(row.runStatus());
            if (process == null && thinking != null && thinking.text() != null && !thinking.text().isBlank()) {
                thinkingText = thinking.text();
                thinkingDurationMs = thinking.durationMs();
            }
        }
        return new AgentMessageResponse(row.id(), row.conversationId(), row.agentId(), row.ordinal(), row.role(),
                row.content(), row.runId(), status, retryAllowed, row.runReportAvailable() > 0,
                row.runErrorMessage(), deliverables, row.createdAt(), thinkingText, thinkingDurationMs, process, feedback);
    }

    private Map<String, AgentChatProcess.Summary> processByRun(List<String> runIds) {
        var ids = runIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        var result = new java.util.HashMap<String, AgentChatProcess.Summary>();
        if (!ids.isEmpty()) mapper.processSummaries(ids).forEach(item -> result.put(item.runId(), item));
        return result;
    }

    /** 批量读取旧协议已明确公开的摘要，同一轮多条取最后一条。 */
    private Map<String, ThinkingView> thinkingByRun(List<String> runIds) {
        var ids = runIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        var result = new java.util.LinkedHashMap<String, ThinkingView>();
        for (var event : mapper.listThinkingEventsByRuns(ids)) {
            try {
                var node = json.readTree(event.payloadJson());
                if (!node.path("publicSummary").asBoolean(false)) continue;
                String text = node.path("text").asText("");
                if (text.isBlank()) continue;
                long duration = node.path("durationMs").asLong(0L);
                result.put(event.runId(), new ThinkingView(text, duration > 0 ? duration : null));
            } catch (RuntimeException ignored) { }
        }
        return result;
    }

    static String messageStatus(String runStatus) {
        return switch (runStatus == null ? "" : runStatus) {
            case "QUEUED", "RUNNING", "CANCELLING" -> "REPLYING";
            case "COMPLETED" -> "COMPLETED";
            case "FAILED" -> "FAILED";
            case "CANCELLED" -> "STOPPED";
            default -> "INTERRUPTED";
        };
    }

    private long reportCount(String runId) {
        return runId == null ? 0 : reports.count(runId);
    }

    /** 消息附件视图按轮次一次取回（不含 content 大字段），同一轮的消息共享附件列表。 */
    private Map<String, List<AgentDeliverableResponse>> deliverablesByRun(List<String> runIds) {
        var ids = runIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        return mapper.listDeliverableViewsByRuns(ids).stream()
                .map(entity -> new AgentDeliverableResponse(entity.id(), entity.agentId(), entity.runId(), entity.messageId(), entity.filename(),
                        entity.contentType(), entity.sizeBytes(), entity.sha256(), entity.description(), entity.createdAt()))
                .collect(java.util.stream.Collectors.groupingBy(AgentDeliverableResponse::runId));
    }

    private static AgentMapper.MessageRow row(AgentMessageEntity entity, AgentRunEntity run, long reportAvailable) {
        return new AgentMapper.MessageRow(entity.id(), entity.conversationId(), entity.agentId(), entity.ordinal(),
                entity.role(), entity.content(), entity.runId(), entity.requestKey(), entity.createdBy(), entity.createdAt(),
                run == null ? null : run.status(), run == null ? null : run.errorMessage(), reportAvailable,
                run == null ? null : run.specificationJson());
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
