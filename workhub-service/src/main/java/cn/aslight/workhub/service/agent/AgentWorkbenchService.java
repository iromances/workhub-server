package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.system.DictService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 数字员工工作台（REQ-c051a911）：员工增删改查与启停、定时（挂在员工上）、轮次入队、轮次详情/停止/报告。
 * 执行、定时派发与对话内工具不在此处（分别见 AgentExecutionCoordinator、AgentScheduleDispatcher、AgentChatBridgeService）。
 */
@Service
public class AgentWorkbenchService {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolEvidence patrolEvidence;
    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED");
    /** 数字员工岗位字典类型；选项由迁移种子维护（REQ-33693caf）。 */
    static final String POSITION_DICT_TYPE = "agentPosition";
    private AgentReportService reports;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolReportDecisions decisions;
    @Autowired
    public void setReports(AgentReportService reports) { this.reports = reports; }
    private AgentConfigurationModelService configurationModels;
    @Autowired
    public void setConfigurationModels(AgentConfigurationModelService configurationModels) {
        this.configurationModels = configurationModels;
    }
    private DictService dicts;
    /** 岗位字典：保存时校验岗位；按需装配，未装配（测试与裁剪组装）时不带岗位的配置照常保存。 */
    @Autowired
    public void setDicts(DictService dicts) { this.dicts = dicts; }
    private AgentMonitorRunMapper monitorRuns;
    @Autowired
    public void setMonitorRuns(AgentMonitorRunMapper monitorRuns) { this.monitorRuns = monitorRuns; }
    private AgentMemoryCleanup cleanup;
    @Autowired
    public void setMemoryCleanup(AgentMemoryCleanup cleanup) { this.cleanup = cleanup; }

    void cleanupMemory(String agentId, String conversationId, String user) {
        if (cleanup != null) cleanup.schedule(agentId, conversationId, user);
    }

    /** REQ-2f35ccc2：组织任务与组织关系按需装配（延迟，避免与会话服务成环）；未配置时入队走原有准入、删除不做级联。 */
    private AgentOrgTasks orgTasks;
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    public void setOrgTasks(AgentOrgTasks orgTasks) { this.orgTasks = orgTasks; }
    /** REQ-79894896：A2A 任务的轮次按任务与服务准入（延迟，避免与会话服务成环）；员工停用时服务随之停用。 */
    private A2aTasks a2aTasks;
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    public void setA2aTasks(A2aTasks a2aTasks) { this.a2aTasks = a2aTasks; }
    private AgentOrganizationService organization;
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    public void setOrganization(AgentOrganizationService organization) { this.organization = organization; }
    private final AgentMapper mapper;
    private final AgentAccessService access;
    private final AiProviderConfigService providers;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public AgentWorkbenchService(AgentMapper mapper, AgentAccessService access, AiProviderConfigService providers,
                                 ObjectMapper json) {
        this(mapper, access, providers, json, Clock.systemUTC());
    }

    AgentWorkbenchService(AgentMapper mapper, AgentAccessService access, AiProviderConfigService providers,
                           ObjectMapper json, Clock clock) {
        this.mapper = mapper;
        this.access = access;
        this.providers = providers;
        this.json = json;
        this.clock = clock;
    }

    // ---- 员工 ----

    /** 员工清单：管理员取全部；其他人取自己名下的全部员工，加上启用的平台数字员工（REQ-d3447596，范围在 AgentMapper 里）。 */
    public AgentPage<AgentDefinitionResponse> list(String user, int page, int pageSize) {
        var actor = access.actor(user);
        actor.require("agent:view");
        String owner = actor.has("agent:manage") ? null : actor.name();
        int size = pageSize(pageSize);
        return new AgentPage<>(mapper.countAgents(owner),
                mapper.listAgents(owner, offset(page, size), size).stream().map(this::response).toList());
    }

    public AgentDefinitionResponse detail(String id, String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        var agent = mapper.findAgent(id);
        access.requireAgentUse(actor, agent);
        return response(agent);
    }

    @Transactional
    public AgentDefinitionResponse create(AgentSaveRequest request, String user) {
        var actor = access.actor(user);
        // 人人可创建归属自己的数字员工，创建权限为 agent:view；归属人固定为创建者，agent:manage 仍可管理全部员工。
        actor.require("agent:view");
        // REQ-d3447596：不传类型即私有员工；平台数字员工仅管理员能创建。
        String employeeType = employeeType(request.employeeType(), null, actor);
        var configuration = resolveConfiguration(request.configuration(), null);
        validateConfiguration(configuration, actor);
        LocalDateTime now = now();
        var agent = new AgentDefinitionEntity(id(), configuration.name(), encode(configuration),
                false, actor.name(), 0, now, now).withAgentType(employeeType);
        mapper.insertAgent(agent);
        mapper.initializeMemory(agent.id(), now);
        audit("AGENT", agent.id(), "CREATE", actor.name(), Map.of("name", agent.name()));
        return response(agent);
    }

    /** 配置保存：用请求里的配置整体覆盖；定时字段不受影响。 */
    @Transactional
    public AgentDefinitionResponse update(String id, AgentSaveRequest request, String user) {
        var actor = access.actor(user);
        // 配置修改放宽为归属人即可；管理级访问保证仅归属人或 agent:manage 可操作。
        actor.require("agent:view");
        // 目录可能需刷新。先校验归属和版本，在持有员工行锁之前完成匹配。
        var current = mapper.findAgent(id);
        access.requireAgentManage(actor, current);
        requireVersion(current.version(), request.expectedVersion());
        var submitted = resolveConfiguration(request.configuration(), configuration(current.configurationJson()));
        var agent = mapper.lockAgent(id);
        access.requireAgentManage(actor, agent);
        requireVersion(agent.version(), request.expectedVersion());
        validateConfiguration(submitted, actor);
        // REQ-d3447596：不传类型即保持原值；类型在创建时决定，保存时不能改。
        String employeeType = employeeType(request.employeeType(), agent.agentType(), actor);
        checkChanged(mapper.updateAgent(agent.withConfiguration(encode(submitted), agent.enabled(),
                agent.version(), now()).withAgentType(employeeType)));
        revokeIneligible(id, submitted, actor.name());
        audit("AGENT", id, "UPDATE", actor.name(), Map.of("name", submitted.name()));
        return response(mapper.findAgent(id));
    }

    @Transactional
    public AgentDefinitionResponse setEnabled(String id, long version, boolean enabled, String user) {
        var actor = access.actor(user);
        // 启停放宽为归属人即可；停用时级联请求取消未结束轮次。
        actor.require("agent:view");
        var agent = mapper.lockAgent(id);
        access.requireAgentManage(actor, agent);
        requireVersion(agent.version(), version);
        if (enabled) {
            validateConfiguration(configuration(agent.configurationJson()), actor);
            requireProviderEnabled(configuration(agent.configurationJson()));
        }
        checkChanged(mapper.setEnabled(id, version, enabled, now()));
        if (!enabled) {
            revokeIneligible(id, null, actor.name());
            // REQ-79894896：员工的 A2A 服务随之停用并留痕，在途任务按服务停用的规则收尾。
            if (a2aTasks != null) a2aTasks.agentDisabled(id, actor.name());
            for (String runId : mapper.findActiveRunIds(id)) {
                AgentRunEntity run = mapper.lockRun(runId);
                if (!TERMINAL.contains(run.status()) && !run.cancelRequested()) {
                    checkChanged(mapper.requestCancel(runId, run.version(), now()));
                    event(runId, "disabled:" + (version + 1), "CANCEL_REQUESTED", Map.of("reason", "数字员工已停用"), actor.name());
                }
            }
        }
        audit("AGENT", id, enabled ? "ENABLE" : "DISABLE", actor.name(), Map.of("version", version));
        return response(mapper.findAgent(id));
    }

    /** 物理删除员工及其会话/消息/轮次/事件/交付物/报告/工单；须已停用、无启用中的定时、无未结束轮次，删除本身先写审计。 */
    @Transactional
    public void deleteAgent(String id, long expectedVersion, String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        var agent = mapper.lockAgent(id);
        access.requireAgentManage(actor, agent);
        requireVersion(agent.version(), expectedVersion);
        if (patrolEvidence != null) patrolEvidence.guard(id, null);
        if (agent.enabled()) throw new IllegalArgumentException("数字员工尚未停用，请先停用后再删除");
        if (agent.scheduleEnabled()) throw new IllegalArgumentException("数字员工存在启用中的定时，请先暂停后再删除");
        if (mapper.countUnfinishedRunsByAgent(id) > 0)
            throw new IllegalArgumentException("数字员工存在未结束的对话轮次（排队或执行中），请先停止并等待结束");
        // REQ-2f35ccc2：它作为上级或下级的关系、发出或收到的组织任务一并删除，条数写进删除审计。
        int deletedOrgRelations = organization == null ? 0 : organization.deleteByAgent(id);
        int deletedOrgTasks = orgTasks == null ? 0 : orgTasks.deleteByAgent(id);
        audit("AGENT", id, "DELETE", actor.name(), Map.of("name", agent.name(),
                "deletedConversations", mapper.countConversationsByAgent(id),
                "deletedMessages", mapper.countMessagesByAgent(id),
                "deletedRuns", mapper.countRunsByAgent(id),
                "deletedDeliverables", mapper.countDeliverablesByAgent(id),
                "deletedOrgRelations", deletedOrgRelations, "deletedOrgTasks", deletedOrgTasks));
        if (reports != null) reports.deleteAgent(id);
        if (monitorRuns != null) monitorRuns.deleteByAgent(id);
        revokeIneligible(id, null, actor.name());
        mapper.deleteAgentMemoryContexts(id);
        mapper.deleteAgentMemoryBindings(id);
        mapper.deleteMemoryGrants(id);
        mapper.deleteMemoryOperations(id);
        mapper.deleteMemoryVersions(id);
        mapper.deleteMemoryHead(id);
        mapper.deleteDeliverablesByAgent(id);
        mapper.deleteEventsByAgent(id);
        mapper.deleteRunsByAgent(id);
        mapper.deleteMessagesByAgent(id);
        mapper.deleteConversationsByAgent(id);
        cleanupMemory(id, null, actor.name());
        checkChanged(mapper.deleteAgentById(id, agent.version()));
    }

    /** 禁用或收窄范围时永久撤销相应引用。恢复配置不等于再次同意共享。 */
    private void revokeIneligible(String id, AgentConfiguration next, String actor) {
        for (var grant : mapper.lockRelevantMemoryGrants(id)) {
            if (next != null && (grant.scope() == null || next.allowsScope(grant.scope()))) continue;
            checkChanged(mapper.changeMemoryGrant(grant, "REVOKED", grant.reviewerId(), "员工停用或范围收窄"));
            AgentMemoryStore.invalidate(mapper, grant);
            audit("MEMORY", id, "REVOKE", actor, Map.of("grantId", grant.grantId(), "reasonCode", "AGENT_CHANGED"));
        }
    }

    // ---- 员工定时 ----

    public AgentScheduleResponse schedule(String agentId, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        access.requireAgentManage(actor, mapper.findAgent(agentId));
        return scheduleResponse(requireAgent(agentId));
    }

    /** 页面只用于暂停与恢复：周期、时区与指令保持原值，以定时版本做乐观锁。 */
    @Transactional
    public AgentScheduleResponse setScheduleEnabled(String agentId, AgentScheduleUpdateRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = requireAgent(agentId);
        access.requireAgentManage(actor, agent);
        if (request.enabled() && !hasCron(agent)) {
            throw new IllegalArgumentException("尚未设置定时周期，请在对话中告诉数字员工定时执行的时间");
        }
        // 乐观锁用页面读到的定时版本（request.expectedVersion），不能换成库里的最新版本
        saveSchedule(agent, new AgentScheduleRequest(request.expectedVersion(), "CRON", agent.cronExpression(), agent.zoneId(),
                agent.misfirePolicy(), request.enabled()), agent.scheduleInstruction(), agent.ownerName(), actor.name());
        return scheduleResponse(requireAgent(agentId));
    }

    /**
     * 写入定时（对话内 update_schedule 工具与页面暂停恢复共用）。发起人须是员工归属人或 agent:manage 且持 agent:task:operate；
     * 定时轮次以员工归属人为发起人，启用前确认归属人具备对话权限。
     */
    @Transactional
    public AgentScheduleResponse updateSchedule(String agentId, AgentScheduleRequest request, String instruction,
                                                String initiatedBy, String operator) {
        var agent = requireAgent(agentId);
        var actor = access.actor(operator);
        // REQ-d3447596：平台数字员工对全员开放使用，但调整定时是设置操作，仅归属人与管理员可用。
        if (!access.canManage(actor, agent)) throw new org.springframework.security.access.AccessDeniedException("无权调整该数字员工的定时");
        actor.require("agent:task:operate");
        saveSchedule(agent, request, instruction, initiatedBy, actor.name());
        return scheduleResponse(requireAgent(agentId));
    }

    private void saveSchedule(AgentDefinitionEntity agent, AgentScheduleRequest request, String instruction,
                              String initiatedBy, String operator) {
        AgentSchedule.validate(request);
        requireVersion(agent.scheduleVersion(), request.expectedVersion());
        // 定时轮次以员工归属人为发起人：启用前确认归属人具备对话权限，否则到点的轮次无法入队。
        if (request.enabled()) access.actor(agent.ownerName()).require("agent:task:operate");
        LocalDateTime nextRunAt = AgentSchedule.next(request, clock.instant());
        var locked = mapper.lockAgent(agent.id());
        if (locked == null || locked.scheduleVersion() != agent.scheduleVersion()) throw new IllegalStateException("定时状态已变化，请重试");
        String normalizedInstruction = instruction == null ? null : instruction.strip();
        if (normalizedInstruction != null && normalizedInstruction.isEmpty()) normalizedInstruction = null;
        if (normalizedInstruction != null && normalizedInstruction.length() > 12000) throw new IllegalArgumentException("定时指令超过 12000 字符上限");
        checkChanged(mapper.updateSchedule(agent.id(), agent.scheduleVersion(), request, normalizedInstruction, nextRunAt, now()));
        Map<String, Object> audit = new java.util.LinkedHashMap<>();
        audit.put("agentId", agent.id());
        audit.put("initiatedBy", initiatedBy);
        audit.put("previous", Map.of("mode", agent.scheduleMode(), "cron", agent.cronExpression() == null ? "" : agent.cronExpression(),
                "enabled", agent.scheduleEnabled()));
        audit.put("schedule", Map.of("mode", request.mode(), "cron", request.cronExpression() == null ? "" : request.cronExpression(),
                "zoneId", request.zoneId(), "misfirePolicy", request.misfirePolicy(), "enabled", request.enabled(),
                "nextRunAt", nextRunAt == null ? "" : nextRunAt.toString(), "instructionChanged",
                !Objects.equals(normalizedInstruction, agent.scheduleInstruction())));
        mapper.insertAudit(id(), "AGENT", agent.id(), "SCHEDULE", operator, json.writeValueAsString(audit), now());
    }

    private static boolean hasCron(AgentDefinitionEntity agent) {
        return agent.cronExpression() != null && !agent.cronExpression().isBlank();
    }

    private static AgentScheduleResponse scheduleResponse(AgentDefinitionEntity agent) {
        return new AgentScheduleResponse(agent.scheduleMode(), agent.cronExpression(), agent.zoneId(), agent.misfirePolicy(),
                agent.scheduleEnabled(), agent.scheduleInstruction(), agent.nextRunAt(), agent.lastScheduledAt(), agent.scheduleVersion());
    }

    // ---- 轮次 ----

    /**
     * 轮次入队（人工对话与系统发起共用）：必带会话与员工消息；同一员工的同一触发键只产生一轮（幂等）。
     * 发起人持 agent:task:operate 且能使用该员工（归属人、agent:manage，或平台数字员工）；入队时快照员工配置、AI 接入与本轮范围，后续修改员工配置不影响已入队的轮次。
     */
    @Transactional
    public AgentRunEntity enqueueTurn(String agentId, String conversationId, String assistantMessageId,
                                      String triggerKey, String objective, String requestedBy) {
        return enqueueScoped(agentId,conversationId,assistantMessageId,triggerKey,objective,requestedBy,null);
    }

    @Transactional
    AgentRunEntity enqueueScoped(String agentId,String conversationId,String assistantMessageId,
                                 String triggerKey,String objective,String requestedBy,AgentScope scope) {
        var actor = access.actor(requestedBy);
        var agent = mapper.lockAgent(agentId);
        var conversation = conversationId == null ? null : mapper.findConversation(conversationId);
        // REQ-f28567e3：平台任务的轮次由接入平台里 @ 的人发起，凭任务记录准入，不要求 agent:task:operate。
        boolean imTurn = conversation != null && AgentConversationEntity.AGENT_TASK.equals(conversation.source());
        if (!imTurn) actor.require("agent:task:operate");
        // REQ-79894896：A2A 任务的首轮与重试一轮按任务与服务准入，不要求经办人是本员工的归属人；之后的人工追问走原有准入。
        if (a2aTasks != null && conversation != null && AgentConversationEntity.A2A_TASK.equals(conversation.source())
                && mapper.countRunsByConversation(conversationId) == 0) a2aTasks.validateDispatch(conversation, agent, scope, requestedBy);
        // REQ-2f35ccc2：组织任务的首条轮次按关系准入，不要求发起人是本员工的归属人；之后的追问与重发走原有准入。
        else if (orgTasks != null && conversation != null && AgentConversationEntity.orgSource(conversation.source())
                && mapper.countRunsByConversation(conversationId) == 0) {
            orgTasks.validateDispatch(conversation, agent, scope, requestedBy);
        } else if (imTurn) access.requireImTurn(conversation, agent, requestedBy);
        else if (scope==null) access.requireAgentUse(actor, agent);
        else if (platformSource(conversation)) {
            // REQ-8537152e：信号核实与工单复查是平台自己起的受范围轮次，按发起人与员工的归属关系准入，
            // 范围只有事件或工单所在的业务线与环境，必须是员工授权过的范围；不涉及跨业务线读取，不受协作平台受控轮次的限制。
            access.requireAgentUse(actor, agent);
            access.validateScopes(List.of(scope));
            if (!configuration(agent.configurationJson()).allowsScope(scope)) {
                throw new IllegalArgumentException("所选数字员工没有该业务线或环境的授权");
            }
        }
        else patrolEvidence.validateDispatch(conversation,agent,scope,requestedBy);
        // 人工追问不继承系统来源或委派。系统首轮须提供完整的单一范围。
        boolean business = conversation != null && (AgentConversationEntity.ORG_TASK.equals(conversation.source())
                || platformSource(conversation));
        boolean followUp = business && scope == null && triggerKey.startsWith("chat:");
        if (business && scope == null && triggerKey.startsWith("system:")) {
            throw new org.springframework.security.access.AccessDeniedException("系统任务缺少业务范围");
        }
        if (business && triggerKey.startsWith("retry:")) {
            var prior = mapper.findMessage(conversationId, assistantMessageId);
            var context = prior == null || prior.runId() == null ? null : mapper.memoryContext(prior.runId());
            if (context == null) throw new org.springframework.security.access.AccessDeniedException("无法核实原轮次范围");
            followUp = context.memoryMode() == AgentMemoryData.Mode.NONE;
        }
        if (!followUp) scope = AgentMemoryPolicy.boundScope(mapper, conversation, scope);
        else if (mapper.memoryBinding(conversationId) == null) {
            // 存量系统对话的人工追问仍需一个空绑定，不能带入原任务的业务记忆或历史。
            AgentMemoryPolicy.bind(mapper, conversation, null);
        }
        if (conversation != null && !AgentMemoryPolicy.controlled(conversation)) {
            var head = mapper.memoryHead(agentId);
            if (head != null && "MIGRATING".equals(head.state())) throw AgentMemoryException.conflict("MIGRATION_CONFLICT");
        }
        if (scope != null && conversation != null && AgentConversationEntity.USER.equals(conversation.source())) {
            if (!agent.ownerName().equals(actor.name())) throw new org.springframework.security.access.AccessDeniedException("不允许代用绑定范围");
            access.requireMemoryScope(agent, scope);
        }
        if (triggerKey.length() > 128) throw new IllegalArgumentException("请求标识过长");
        var existing = mapper.findRunByKey(agentId, triggerKey);
        if (existing != null) return existing;
        if (!agent.enabled()) throw new IllegalArgumentException("数字员工已停用，不能开始对话轮次");
        var configuration = configuration(agent.configurationJson());
        var scopes = scope!=null ? List.of(scope) : configuration.scopes() == null || configuration.scopes().isEmpty() ? access.allEnabledScopes() : configuration.scopes();
        var provider = providers.getEnabledById(configuration.providerConfigId());
        boolean cliChannel = "CLI".equalsIgnoreCase(provider.getChannelType());
        String conversationModel = cliChannel && conversation != null ? normalizeOptional(conversation.model()) : null;
        String model = conversationModel != null ? conversationModel
                : (configuration.model() == null || configuration.model().isBlank() ? provider.getDefaultModel() : configuration.model());
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("请选择模型或在 AI 接入中配置默认模型");
        }
        String reasoningLevel = cliChannel && conversation != null ? normalizeOptional(conversation.reasoningLevel()) : null;
        if (reasoningLevel == null) reasoningLevel = configuration.reasoningLevel();
        if (cliChannel && reasoningLevel == null) reasoningLevel = normalizeOptional(provider.getDefaultReasoningLevel());
        if (mapper.countPendingRuns(agentId) >= 100) throw new IllegalStateException("数字员工待执行的对话轮次达到上限");
        var snapshot = new AgentConfiguration(configuration.name(), configuration.description(),
                configuration.providerConfigId(), model,
                scope==null?configuration.scopes():scopes, configuration.position(), reasoningLevel);
        var run = new AgentRunEntity(id(), agentId, triggerKey, actor.name(),
                encode(snapshot), encode(new AgentRunSpec(objective, scopes, reasoningLevel)), encode(AgentProviderBinding.from(provider)), "QUEUED", 0, 0, false,
                null, null, null, null, null, 0, now(), now(), conversationId, assistantMessageId, null);
        mapper.insertRun(run);
        AgentMemoryPolicy.enqueue(mapper, access, conversation, agent, run, scope);
        event(run.id(), "created", "QUEUED", Map.of("trigger", triggerKey, "agentVersion", agent.version(),
                "conversationId", conversationId, "messageId", assistantMessageId, "requestedBy", actor.name()), actor.name());
        return run;
    }

    /** 平台自己起的受范围轮次：信号核实（REQ-8537152e）与工单复查。 */
    private static boolean platformSource(AgentConversationEntity conversation) {
        return conversation != null && (AgentConversationEntity.SIGNAL.equals(conversation.source())
                || AgentConversationEntity.TICKET_RECHECK.equals(conversation.source()));
    }

    /** 按员工与触发键查找轮次（重发的幂等预检）。 */
    public AgentRunEntity findRunByTrigger(String agentId, String triggerKey) {
        return mapper.findRunByKey(agentId, triggerKey);
    }

    public Map<String, Object> report(String agentId, String runId, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var run = mapper.findRun(runId);
        if (run == null || !agentId.equals(run.agentId())) throw new IllegalArgumentException("轮次不存在");
        access.requireAgentUse(actor, mapper.findAgent(agentId));
        var report = reports.read(runId);
        if (report == null) return Map.of("available", false);
        return Map.of("available", true, "report", report, "schemaVersion", reports.schemaVersion(runId),
                "decisions", decisions == null ? List.of() : decisions.notes(runId, user));
    }

    /** 交付物内容下载：能使用该员工即可（REQ-d3447596：归属人、agent:manage 或平台数字员工）；会话参与者不可下载他人员工的附件。 */
    public AgentDeliverableEntity deliverableContent(String agentId, String runId, String deliverableId, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        if (!access.canUse(actor, agent)) {
            throw new org.springframework.security.access.AccessDeniedException("无权下载该数字员工的交付物");
        }
        var deliverable = mapper.findDeliverable(deliverableId);
        if (deliverable == null || !agentId.equals(deliverable.agentId()) || !runId.equals(deliverable.runId())) {
            throw new IllegalArgumentException("交付物不存在");
        }
        return deliverable;
    }

    /** 轮次详情（过程明细）：运行、配置快照、范围快照、通道绑定与事件。 */
    public AgentRunDetailResponse runDetail(String agentId, String runId, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgentUse(actor, agent);
        var run = requireRun(agentId, runId, false);
        if (run.conversationId() != null) {
            var conversation = mapper.findConversation(run.conversationId());
            if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
            if (!conversation.isSystem()) access.requireProcessScope(agent, run);
        }
        var events = mapper.listEvents(runId).stream()
                .filter(event -> !"CHAT_THINKING".equals(event.kind())).toList();
        // REQ-d3447596：本轮实际使用的密钥来源。快照里只有来源、掩码与版本；未解析的轮次（旧数据或未装配解析器）不返回这一项。
        var snapshot = run.aiCredentialJson() == null || run.aiCredentialJson().isBlank() ? null
                : json.readValue(run.aiCredentialJson(), cn.aslight.workhub.service.ai.AiCredentialSnapshot.class);
        return new AgentRunDetailResponse(response(run), configuration(run.configurationJson()),
                json.readValue(run.specificationJson(), AgentRunSpec.class), json.readValue(run.providerBindingJson(), AgentProviderBinding.class), events,
                snapshot == null ? null : new AgentRunDetailResponse.AiKey(snapshot.source(), snapshot.describe().label()));
    }

    /** 请求停止：排队中的轮次直接取消，执行中的置为取消中，由执行器确认 CLI 进程树停止后收尾。 */
    @Transactional
    public AgentRunResponse cancel(String agentId, String runId, long version, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var run = requireRun(agentId, runId, true);
        access.requireAgentUse(actor, mapper.lockAgent(run.agentId()));
        if (TERMINAL.contains(run.status()) || run.cancelRequested()) return response(run);
        requireVersion(run.version(), version);
        checkChanged(mapper.requestCancel(runId, version, now()));
        event(runId, "cancel:" + version, "CANCEL_REQUESTED", Map.of("version", version), actor.name());
        return response(mapper.findRun(runId));
    }

    /** 供会话服务组装发送/重发响应。 */
    public AgentRunResponse runResponse(AgentRunEntity entity) {
        return response(entity);
    }

    /** 会话级模型与推理档位覆盖值（空表示沿用默认）。 */
    record ConversationModelSelection(String model, String reasoningLevel) { }

    /**
     * 校验并归一化会话级模型与推理档位覆盖（REQ-a94537c5）：
     * 仅 CLI 接入允许设置非空覆盖值；空串统一归一化为 null（恢复员工/AI 接入默认值）。
     */
    ConversationModelSelection validateConversationModel(AgentDefinitionEntity agent, String rawModel, String rawReasoningLevel) {
        String model = normalizeOptional(rawModel);
        String reasoning = normalizeOptional(rawReasoningLevel);
        if (model == null && reasoning == null) return new ConversationModelSelection(null, null);
        var configuration = configuration(agent.configurationJson());
        var provider = providers.requireExisting(configuration.providerConfigId());
        if (!"CLI".equalsIgnoreCase(provider.getChannelType())) {
            throw new IllegalArgumentException("仅 CLI 接入的数字员工支持在会话中切换模型或推理强度");
        }
        if (model != null && (model.length() > 128
                || model.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
                || model.contains("$") || model.startsWith("/") || model.endsWith("/"))) {
            throw new IllegalArgumentException("模型标识格式无效");
        }
        if (reasoning != null && (reasoning.length() > 32
                || reasoning.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))) {
            throw new IllegalArgumentException("推理强度格式无效");
        }
        String cliType = cn.aslight.workhub.service.ai.AiCliType.resolve(provider.getCliType(), provider.getCliCommand());
        if ("ZCODE".equals(cliType)) {
            String effectiveModel = model != null ? model
                    : (configuration.model() == null || configuration.model().isBlank() ? provider.getDefaultModel() : configuration.model());
            String effectiveReasoning = reasoning != null ? reasoning : configuration.reasoningLevel();
            if (effectiveReasoning == null) effectiveReasoning = provider.getDefaultReasoningLevel();
            cn.aslight.workhub.service.ai.AiCliType.requireSelection(effectiveModel, effectiveReasoning);
        }
        return new ConversationModelSelection(model, reasoning);
    }

    private static String normalizeOptional(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 需求确认设计前的只读准入检查；实际入队时仍复核最新授权。 */
    public void requireAssignable(String agentId, List<AgentScope> scopes, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:operate");
        var agent = mapper.findAgent(agentId);
        if (agent == null) throw new IllegalArgumentException("所选数字员工不存在，请重新选择");
        access.requireAgentUse(actor, agent);
        if (!agent.enabled()) throw new IllegalArgumentException("所选数字员工已停用，请选择可用的数字员工");
        var configuration = configuration(agent.configurationJson());
        if (scopes.stream().anyMatch(scope -> !configuration.allowsScope(scope)))
            throw new IllegalArgumentException("所选数字员工没有该需求业务线或环境的授权，请选择已授权的数字员工");
        access.validateScopes(scopes);
        requireProviderEnabled(configuration);
    }

    /** 只有选择了模型和档位才需要匹配。旧客户端保存其他字段时也应保留员工已选档位。 */
    private AgentConfiguration resolveConfiguration(AgentConfiguration submitted, AgentConfiguration existing) {
        if (submitted.providerConfigId() == null) {
            if (submitted.model() == null || submitted.model().isBlank()) throw new IllegalArgumentException("请选择模型");
            var choice = configurationModels.resolve(submitted.model(), submitted.reasoningLevel(), existing);
            return submitted.withModel(choice.providerConfigId(), choice.model(), choice.reasoningLevel());
        }
        if (existing != null && submitted.providerConfigId().equals(existing.providerConfigId())
                && Objects.equals(submitted.model(), existing.model())
                && (submitted.reasoningLevel() == null || Objects.equals(submitted.reasoningLevel(), existing.reasoningLevel()))) {
            return submitted.withModel(existing.providerConfigId(), existing.model(), existing.reasoningLevel());
        }
        if (submitted.reasoningLevel() != null) throw new IllegalArgumentException("请重新选择模型和推理强度");
        return submitted;
    }

    private void validateConfiguration(AgentConfiguration configuration, AgentAccessService.Actor actor) {
        if (configuration.model() != null && configuration.model().length() > 128) {
            throw new IllegalArgumentException("模型标识过长");
        }
        providers.requireExisting(configuration.providerConfigId());
        access.validateScopes(configuration.scopes());
        requirePositionIfPresent(configuration.position());
    }

    /** 岗位可选（REQ-33693caf）；填了则须为字典 agentPosition 的在用项。 */
    private void requirePositionIfPresent(String position) {
        if (position == null || position.isBlank()) return;
        if (dicts == null) throw new IllegalStateException("岗位字典未装配，无法校验岗位");
        if (dicts.query(AgentOptionsService.positionQuery(position)).isEmpty()) {
            throw new IllegalArgumentException("岗位不存在或已停用，请重新选择");
        }
    }

    private void requireProviderEnabled(AgentConfiguration configuration) {
        var provider = providers.getEnabledById(configuration.providerConfigId());
        if ((configuration.model() == null || configuration.model().isBlank())
                && (provider.getDefaultModel() == null || provider.getDefaultModel().isBlank())) {
            throw new IllegalArgumentException("请选择模型或在 AI 接入中配置默认模型");
        }
    }

    private AgentDefinitionEntity requireAgent(String id) {
        var agent = mapper.findAgent(id);
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        return agent;
    }

    /**
     * 员工类型（REQ-d3447596）：创建时不传即私有员工，保存时不传即保持原值；取值只能是 PRIVATE 或 PLATFORM。
     * 身份在创建时决定，之后不能修改：保存时带了与现有类型不同的值一律拒绝，归属人与管理员都一样。
     * 创建为平台数字员工仅限持 agent:manage 的管理员。
     */
    static String employeeType(String submitted, String current, AgentAccessService.Actor actor) {
        if (submitted == null || submitted.isBlank()) {
            return current == null ? AgentDefinitionEntity.PRIVATE : current;
        }
        if (!AgentDefinitionEntity.PRIVATE.equals(submitted) && !AgentDefinitionEntity.PLATFORM.equals(submitted)) {
            throw new IllegalArgumentException("员工类型只能是私有员工或平台数字员工");
        }
        if (current == null) {
            if (AgentDefinitionEntity.PLATFORM.equals(submitted)) actor.require("agent:manage");
        } else if (!current.equals(submitted)) {
            throw new IllegalArgumentException("数字员工的类型在创建后不能修改");
        }
        return submitted;
    }

    private AgentRunEntity requireRun(String agentId, String runId, boolean lock) {
        var run = lock ? mapper.lockRun(runId) : mapper.findRun(runId);
        if (run == null || !agentId.equals(run.agentId())) throw new IllegalArgumentException("轮次不属于当前数字员工");
        return run;
    }

    private void event(String runId, String key, String kind, Object payload, String actor) {
        mapper.insertEvent(new AgentEventEntity(id(), runId, key, mapper.nextEventOrdinal(runId), kind, encode(payload), actor, now()));
    }

    private void audit(String type, String objectId, String action, String actor, Object payload) {
        mapper.insertAudit(id(), type, objectId, action, actor, encode(payload), now());
    }

    private AgentDefinitionResponse response(AgentDefinitionEntity entity) {
        return new AgentDefinitionResponse(entity.id(), configuration(entity.configurationJson()), entity.enabled(),
                entity.ownerName(), entity.agentType(), entity.scheduleEnabled(), entity.version(), entity.createdAt(), entity.updatedAt());
    }

    private AgentRunResponse response(AgentRunEntity entity) {
        return new AgentRunResponse(entity.id(), entity.agentId(), entity.status(), entity.stepCount(),
                entity.elapsedMillis(), entity.cancelRequested(), entity.resultText(), entity.errorMessage(),
                entity.ownerToken() == null && entity.externalHandle() == null && Set.of("FAILED", "CANCELLED", "WAITING_RESOURCE").contains(entity.status()),
                entity.version(), entity.createdAt(), entity.updatedAt(), entity.conversationId());
    }

    private AgentConfiguration configuration(String value) { return json.readValue(value, AgentConfiguration.class); }

    private String encode(Object value) { return json.writeValueAsString(value); }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private static String id() { return UUID.randomUUID().toString(); }
    private static int pageSize(int size) { return Math.clamp(size, 1, 100); }
    private static int offset(int page, int size) { return Math.multiplyExact(Math.max(page, 1) - 1, size); }
    private static void checkChanged(int rows) {
        if (rows != 1) throw new IllegalStateException("状态已变化，请刷新后重试");
    }
    private static void requireVersion(long actual, Long expected) {
        if (expected == null || actual != expected) throw new IllegalStateException("版本已变化，请刷新后重试");
    }
}
