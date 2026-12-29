package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** 数字员工的访问口径（REQ-c051a911 统一为对话口径，不再区分任务与对话）。 */
@Service
public class AgentAccessService {
    /** REQ-f28567e3：平台任务还在等待发起、或轮次已发起尚未收口时的状态。 */
    private static final Set<String> AGENT_INTEGRATION_TURN_STATUSES = Set.of(
            cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED,
            cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_QUEUED);
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.collaboration.PatrolEvidence patrol;
    /** REQ-2f35ccc2：组织任务的轮次按关系准入；延迟注入，避免与运行存储成环。 */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private AgentOrgTasks orgTasks;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.dao.ops.signal.SignalBatchMapper signalBatches;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ticket.TicketRecheckService rechecks;
    /** REQ-f28567e3：平台任务的轮次按任务记录准入（发起人是接入平台里 @ 的人，不是员工归属人）；未装配时按普通轮次处理。 */
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.dao.im.AgentImTaskMapper imTasks;
    private final PermissionContextService permissions;
    private final BusinessLineMapper businessLines;
    private final AgentMapper mapper;
    private final ObjectMapper json;

    public AgentAccessService(PermissionContextService permissions, BusinessLineMapper businessLines,
                              AgentMapper mapper, ObjectMapper json) {
        this.permissions = permissions;
        this.businessLines = businessLines;
        this.mapper = mapper;
        this.json = json;
    }

    long accountId(String userName) {
        return permissions.requireActiveUser(userName).getId();
    }

    void requireMemoryScope(AgentDefinitionEntity agent, AgentScope scope) {
        if (scope == null) return;
        if (scope.businessLineCode() == null || scope.environmentCode() == null
                || scope.businessLineCode().contains("*") || scope.environmentCode().contains("*")
                || scope.businessLineCode().isBlank() || scope.environmentCode().isBlank()) {
            throw AgentMemoryException.bad("需要明确业务线与环境");
        }
        validateScopes(List.of(scope));
        if (!json.readValue(agent.configurationJson(), AgentConfiguration.class).allowsScope(scope)) {
            throw new AccessDeniedException("业务线和环境不在当前员工的记忆范围内");
        }
    }

    public Actor actor(String userName) {
        var user = permissions.requireActiveUser(userName);
        return new Actor(user.getUserName(), Set.copyOf(permissions.permissionCodes(user.getId())));
    }

    /** REQ-79894896：A2A 任务的轮次按任务与服务准入；延迟注入，避免与运行存储成环。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private A2aTasks a2aTasks;

    /** 管理级（REQ-d3447596 由 requireAgent 改名，放行条件不变）：员工归属人，或持 agent:manage。 */
    public void requireAgentManage(Actor actor, AgentDefinitionEntity agent) {
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        if (!canManage(actor, agent)) throw new AccessDeniedException("无权访问该数字员工");
    }

    /** 与调整定时的入口复用管理权限，预检不写配置。 */
    public void requireScheduleAccess(AgentToolContext context) {
        var agent = mapper.findAgent(context.agentId());
        requireAgentManage(actor(context.requestedBy()), agent);
        actor(agent.ownerName()).require("agent:task:operate");
    }

    public boolean canManage(Actor actor, AgentDefinitionEntity agent) {
        return agent != null && (agent.ownerName().equals(actor.name()) || actor.has("agent:manage"));
    }

    /** 使用级（REQ-d3447596）：能管理该员工，或员工是平台数字员工（对全员开放使用）。 */
    public boolean canUse(Actor actor, AgentDefinitionEntity agent) {
        return agent != null && (agent.platform() || canManage(actor, agent));
    }

    public void requireAgentUse(Actor actor, AgentDefinitionEntity agent) {
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        if (!canUse(actor, agent)) throw new AccessDeniedException("无权访问该数字员工");
    }

    public void validateScopes(List<AgentScope> scopes) {
        if (new HashSet<>(scopes).size() != scopes.size()) throw new IllegalArgumentException("业务线/环境范围重复");
        for (AgentScope scope : scopes) {
            BusinessLineEntity line = businessLines.findByCode(scope.businessLineCode());
            if (line == null || !Boolean.TRUE.equals(line.getEnabled())) {
                throw new IllegalArgumentException("业务线不存在或已停用: " + scope.businessLineCode());
            }
            Set<String> environments = line.getSupportedEnvironments() == null ? Set.of()
                    : new HashSet<>(Arrays.asList(line.getSupportedEnvironments().split(",")));
            if (!environments.contains(scope.environmentCode())) {
                throw new IllegalArgumentException("业务线未配置环境: " + scope.businessLineCode() + "/" + scope.environmentCode());
            }
        }
    }

    /** 历史输出不能沿用已经收缩的授权范围。读取不额外要求任务执行权限。 */
    void requireProcessScope(AgentDefinitionEntity agent, AgentRunEntity run) {
        if (!processVisibility(agent).test(run.specificationJson())) {
            throw new AccessDeniedException("本轮过程超出当前员工的业务范围");
        }
    }

    /** 单次请求内复用同一范围的检查结果，下一页、重连或继续发送时重新核对。 */
    Predicate<String> processVisibility(AgentDefinitionEntity agent) {
        var current = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        return new Predicate<>() {
            private Set<AgentScope> enabled;
            private AgentScope single;
            private boolean valid;

            @Override public boolean test(String specification) {
                if (specification == null) return false;
                var scopes = json.readValue(specification, AgentRunSpec.class).scopes();
                if (scopes.isEmpty()) return true;
                if (!scopes.stream().allMatch(current::allowsScope)) return false;
                // 不限业务线的员工可能有数十个环境。每次发送至多取一份当前启用范围，避免逐项查询。
                if (enabled == null && (scopes.size() > 1 || single != null && !single.equals(scopes.getFirst()))) {
                    enabled = Set.copyOf(allEnabledScopes());
                }
                if (enabled != null) return enabled.containsAll(scopes);
                if (single != null) return valid;
                single = scopes.getFirst();
                try {
                    validateScopes(scopes);
                    valid = true;
                } catch (IllegalArgumentException removed) {
                    valid = false;
                }
                return valid;
            }
        };
    }

    /** 未限定范围的员工默认执行范围：全部启用业务线及其已配置环境，与 /api/agents/options 的 scopes 同口径。 */
    public List<AgentScope> allEnabledScopes() {
        return businessLines.findAll(null).stream().filter(line -> Boolean.TRUE.equals(line.getEnabled()))
                .flatMap(line -> (line.getSupportedEnvironments() == null ? List.<String>of()
                        : Arrays.stream(line.getSupportedEnvironments().split(",")).map(String::trim).filter(value -> !value.isEmpty()).toList())
                        .stream().map(environmentCode -> new AgentScope(line.getBusinessLineCode(), environmentCode)))
                .toList();
    }

    /**
     * 多步骤外部操作在每次写入前复核同一操作授权，不能只依赖入口时的权限。
     * REQ-d3447596：对员工的复核按使用级——平台数字员工上非归属人发起的轮次照常执行；带权限的外部操作仍要求发起人与归属人都持有对应权限。
     */
    public void requireExecution(AgentToolContext context, String toolCode, Set<String> requiredPermissions) {
        if (patrol!=null && patrol.delegated(context)) throw new AccessDeniedException("协作轮次仅允许专用工具");
        requireRunAuthorization(context);
        AgentDefinitionEntity current = mapper.findAgent(context.agentId());
        Actor requester = actor(context.requestedBy());
        requireAgentUse(requester, current);
        requester.require("agent:task:operate");
        if (!current.enabled()) throw new AccessDeniedException("数字员工已停用");
        if (requiredPermissions.stream().noneMatch(requester::has) || requiredPermissions.stream().noneMatch(actor(current.ownerName())::has)) {
            throw new AccessDeniedException("无权使用工具: " + toolCode);
        }
    }

    /**
     * 轮次准入：发起人能使用该员工（REQ-d3447596：归属人、agent:manage，或员工是平台数字员工），持 agent:task:operate，
     * 员工归属人持 agent:view，员工启用，AI 接入未变更。
     * 受控协作、组织任务与 A2A 任务按协作执行记录、组织关系或任务与服务准入，不要求发起人是员工的归属人，执行中持续复核。
     * REQ-f28567e3：平台任务的轮次同理按任务记录准入，并且不要求 agent:task:operate（任何启用的账号都可以 @）。
     * 执行前重新检查账号、员工和所选 AI 接入；快照不能延续被撤销的授权。
     */
    public void requireRunAuthorization(AgentToolContext context) {
        var current = mapper.findAgent(context.agentId());
        var requester = actor(context.requestedBy());
        boolean imTurn = imDelegated(context);
        boolean delegated = patrol != null && patrol.delegated(context) || orgTasks != null && orgTasks.delegated(context)
                || imTurn || a2aTasks != null && a2aTasks.delegated(context);
        if (current == null) throw new IllegalArgumentException("数字员工不存在");
        if (!delegated) requireAgentUse(requester, current);
        // 平台任务由 @ 的人发起，不设任务执行权限的门槛；归属人仍须持 agent:view，员工须启用。
        if (!imTurn) requester.require("agent:task:operate");
        // 员工归属人可以是仅持 agent:view 的普通用户，放宽为 agent:view。
        actor(current.ownerName()).require("agent:view");
        if (!current.enabled()) throw new AccessDeniedException("数字员工已停用");
        var configuration = json.readValue(current.configurationJson(), AgentConfiguration.class);
        if (!configuration.providerConfigId().equals(context.configuration().providerConfigId())) {
            throw new AccessDeniedException("数字员工的 AI 接入已修改，请以新配置重新运行；未切换本次轮次的 AI");
        }
    }

    /**
     * REQ-f28567e3：已授权的代理发起。来源为 AGENT_TASK 的会话对应着一条平台任务记录，任务号、会话、发起人三项一致，
     * 且任务仍在已接单或已发起状态时返回真：这一轮是接入平台里 @ 的人发起的，不是员工归属人。
     * 不是 AGENT_TASK 来源、没有任务记录或对不上都返回假，由调用方按原有准入处理。
     */
    boolean imDelegated(AgentConversationEntity conversation, String requestedBy) {
        if (imTasks == null || conversation == null || !AgentConversationEntity.AGENT_TASK.equals(conversation.source())) return false;
        var task = imTasks.findByImTaskId(conversation.sourceRef());
        return task != null && conversation.id().equals(task.getConversationId())
                && requestedBy.equals(task.getRequesterUsername())
                && task.getStatus() != null && AGENT_INTEGRATION_TURN_STATUSES.contains(task.getStatus());
    }

    /** 平台任务的轮次入队时的准入：来源为 AGENT_TASK 就必须有对得上的任务记录，对不上一律拒绝；对上了不要求发起人是归属人。 */
    void requireImTurn(AgentConversationEntity conversation, AgentDefinitionEntity agent, String requestedBy) {
        if (agent == null || !agent.id().equals(conversation.agentId()) || !imDelegated(conversation, requestedBy)) {
            throw new AccessDeniedException("平台任务的会话只能由对应的平台任务发起轮次");
        }
    }

    /** 执行中的复核：按轮次找到会话再判断。任务被拒绝、收口或放弃后，它的轮次不再继续。 */
    private boolean imDelegated(AgentToolContext context) {
        if (imTasks == null) return false;
        var run = mapper.findRun(context.runId());
        var conversation = run == null || run.conversationId() == null ? null : mapper.findConversation(run.conversationId());
        return imDelegated(conversation, context.requestedBy());
    }

    void requireMemorySource(AgentToolContext tools, AgentConversationEntity chat, AgentScope scope) {
        boolean valid = switch (chat.source()) {
            case AgentConversationEntity.ORG_TASK -> orgTasks != null && orgTasks.authorizesMemory(tools, chat);
            case AgentConversationEntity.SIGNAL -> {
                var batch = signalBatches == null ? null : signalBatches.findByRunId(tools.runId());
                yield batch != null && Set.of("QUEUED", "RUNNING").contains(batch.getStatus())
                        && tools.runId().equals(batch.getRunId()) && tools.agentId().equals(batch.getAgentId())
                        && chat.id().equals(batch.getConversationId()) && chat.sourceRef().equals(batch.getSourceRef())
                        && scope.equals(new AgentScope(batch.getBusinessLineCode(), batch.getEnvironmentCode()));
            }
            case AgentConversationEntity.TICKET_RECHECK -> rechecks != null
                    && rechecks.authorizesMemory(tools.runId(), chat, scope);
            case AgentConversationEntity.USER -> true;
            default -> false;
        };
        if (!valid) throw new AccessDeniedException("本轮业务来源或范围不再有效");
    }

    public void requireScope(AgentToolContext context, AgentScope scope) {
        AgentDefinitionEntity current = mapper.findAgent(context.agentId());
        if (current == null || !current.enabled()) throw new AccessDeniedException("数字员工已停用");
        AgentConfiguration currentConfig = json.readValue(current.configurationJson(), AgentConfiguration.class);
        if (!context.configuration().allowsScope(scope) || !context.spec().scopes().contains(scope)
                || !currentConfig.allowsScope(scope)) {
            throw new AccessDeniedException("业务线或环境超出本轮授权");
        }
        validateScopes(List.of(scope));
    }

    /** 无环境字段的工作项只按真实业务线读取；不把可用范围当作该缺陷的发生环境。 */
    public void requireBusinessLine(AgentToolContext context, String line) {
        var current = mapper.findAgent(context.agentId());
        if (current == null || !current.enabled()) throw new AccessDeniedException("数字员工已停用");
        var configuration = json.readValue(current.configurationJson(), AgentConfiguration.class);
        var permitted = context.spec().scopes().stream().filter(scope -> line.equals(scope.businessLineCode()))
                .filter(context.configuration()::allowsScope).filter(configuration::allowsScope).toList();
        if (permitted.isEmpty()) throw new AccessDeniedException("业务线超出本轮授权");
        validateScopes(permitted);
    }

    public record Actor(String name, Set<String> permissions) {
        public boolean has(String code) { return permissions.contains(code); }
        public void require(String code) {
            if (!has(code)) throw new AccessDeniedException("缺少权限: " + code);
        }
    }
}
