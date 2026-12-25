package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentCounterpartView;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentOrganizationResponse;
import cn.aslight.workhub.model.agent.AgentRelationView;
import cn.aslight.workhub.model.agent.AgentReportRows;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.agent.AgentSubordinateRequest;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.function.Function;

/**
 * 数字员工组织关系（REQ-2f35ccc2）：上下级汇报关系的维护、读取与工位指引段，以及两个只读工具的结果。
 * 关系只说明责任分工，不进入员工自身的鉴权链路；维护权限比照员工配置，且操作人须对两名员工都有管理权。
 * 派发、汇报与组织任务轮次的准入在 {@link AgentOrgTasks}。
 */
@Service
public class AgentOrganizationService {
    /** 单个员工的下属与上级上限，同时约束写进指引的文本量。 */
    static final int MAX_SUBORDINATES = 50;
    static final int MAX_SUPERIORS = 10;
    static final int DUTY_MAX = 200;
    /** 组织层级上限：一条上下级链上的关系条数，沿用协作平台的五级。 */
    static final int MAX_DEPTH = 5;
    static final String READ_TOOL = "get_agent_organization";
    static final String REPORTS_TOOL = "list_subordinate_reports";
    /** 读报告：每个下属默认 3 份、最多 10 份，一次调用合计最多 20 份。 */
    static final int DEFAULT_REPORTS = 3;
    static final int MAX_REPORTS = 10;
    static final int REPORT_TOTAL = 20;
    /** 报告投影里单个文本字段的上限。 */
    static final int TEXT_MAX = 2000;
    /** 关系限定业务线时在该下属最近这么多份报告里按范围筛选，再取 limit 份；筛选先于截断，避免被范围外的报告挤掉。 */
    static final int REPORT_CANDIDATES = 100;
    /** 列表里带出的近期组织任务条数。 */
    static final int RECENT_TASKS = 10;
    static final String HEADER = "## 组织关系\n以下关系由管理员设定，说明责任分工，不扩大你的授权范围：范围外的数据与工具仍然不可用。\n";
    static final String REPORT_ONLY_RULE = "来自下属的汇报会话（会话来源「下属汇报」）只读：其中不能再派发或汇报。";

    private final AgentMapper agents;
    private final AgentOrgRelationMapper relations;
    private final AgentAccessService access;
    private final BusinessLineMapper businessLines;
    private final AgentRunStore store;
    private final AgentReportMapper reports;
    private final ObjectMapper json;
    private final Clock clock;
    /** 组织任务服务按需装配：列表里的近期任务与报告对应的任务标识由它提供，未装配时为空。 */
    private AgentOrgTasks tasks;
    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    @Autowired
    public AgentOrganizationService(AgentMapper agents, AgentOrgRelationMapper relations, AgentAccessService access,
                                    BusinessLineMapper businessLines, AgentRunStore store, AgentReportMapper reports,
                                    ObjectMapper json) {
        this(agents, relations, access, businessLines, store, reports, json, Clock.systemUTC());
    }

    AgentOrganizationService(AgentMapper agents, AgentOrgRelationMapper relations, AgentAccessService access,
                             BusinessLineMapper businessLines, AgentRunStore store, AgentReportMapper reports,
                             ObjectMapper json, Clock clock) {
        this.agents = agents;
        this.relations = relations;
        this.access = access;
        this.businessLines = businessLines;
        this.store = store;
        this.reports = reports;
        this.json = json;
        this.clock = clock;
    }

    @Autowired(required = false)
    @Lazy
    public void setTasks(AgentOrgTasks tasks) { this.tasks = tasks; }

    // ---- 维护 ----

    /** 员工的上级、下属与近期组织任务；可见性同员工详情（归属人或 agent:manage）。 */
    public AgentOrganizationResponse organization(String agentId, String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        var agent = requireAgent(agentId);
        access.requireAgentManage(actor, agent);
        // 能读到这段关系的归属人与 agent:manage 都可以解除；添加下属还要对所选员工有管理权，由添加接口另行校验。
        boolean editable = agent.ownerName().equals(actor.name()) || actor.has("agent:manage");
        return new AgentOrganizationResponse(superiorViews(agentId), subordinateViews(agentId),
                tasks == null ? List.of() : tasks.recentViews(agentId, RECENT_TASKS), editable);
    }

    /** 给 superiorId 添加下属：校验通过后写入关系并记审计，返回关系视图。 */
    @Transactional
    public AgentRelationView addSubordinate(String superiorId, AgentSubordinateRequest request, String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        var superior = requireAgent(superiorId);
        var subordinate = requireAgent(request.agentId());
        if (superior.id().equals(subordinate.id())) throw new IllegalArgumentException("不能把自己设为自己的下属");
        // 没有管理权的归属人只能在自己名下的员工之间建立关系，不能单方面让自己的员工成为别人的上级或下属。
        access.requireAgentManage(actor, superior);
        access.requireAgentManage(actor, subordinate);
        // 按标识升序锁定两名员工，同一对员工的并发添加因此串行。
        for (String id : Stream.of(superior.id(), subordinate.id()).sorted().toList()) {
            if (agents.lockAgent(id) == null) throw new IllegalArgumentException("数字员工不存在");
        }
        String line = normalizeLine(request.businessLineCode());
        String duty = request.duty() == null || request.duty().isBlank() ? null : request.duty().strip();
        if (duty != null && duty.length() > DUTY_MAX) throw new IllegalArgumentException("职责说明超过 " + DUTY_MAX + " 字符");
        if (!line.isEmpty()) {
            BusinessLineEntity businessLine = businessLines.findByCode(line);
            if (businessLine == null || !Boolean.TRUE.equals(businessLine.getEnabled())) {
                throw new IllegalArgumentException("业务线不存在或已停用");
            }
            // 下属没有配置业务线时任何启用业务线都可以，否则须在它配置的业务线里。
            var configuration = json.readValue(subordinate.configurationJson(), AgentConfiguration.class);
            boolean unrestricted = configuration.scopes() == null || configuration.scopes().isEmpty();
            if (!unrestricted && configuration.scopes().stream().noneMatch(scope -> line.equals(scope.businessLineCode()))) {
                throw new IllegalArgumentException("所选员工未配置该业务线");
            }
        }
        if (relations.findPair(superior.id(), subordinate.id(), line) != null) throw new IllegalArgumentException("该关系已存在");
        if (relations.countSubordinates(superior.id()) >= MAX_SUBORDINATES) {
            throw new IllegalArgumentException("一名员工的下属不能超过 " + MAX_SUBORDINATES + " 个");
        }
        if (relations.countSuperiors(subordinate.id()) >= MAX_SUPERIORS) {
            throw new IllegalArgumentException("一名员工的上级不能超过 " + MAX_SUPERIORS + " 个");
        }
        checkChain(superior.id(), subordinate.id());
        LocalDateTime now = now();
        var entity = new AgentOrgRelationEntity(UUID.randomUUID().toString(), superior.id(), subordinate.id(), line, duty,
                actor.name(), now, now);
        try {
            relations.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("该关系已存在");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("relationId", entity.id());
        payload.put("superiorAgentId", superior.id());
        payload.put("subordinateAgentId", subordinate.id());
        payload.put("businessLineCode", line);
        payload.put("duty", duty == null ? "" : duty);
        audit(superior.id(), "ADD_SUBORDINATE", actor.name(), payload);
        return view(relations.find(entity.id()), subordinate.id());
    }

    /** 解除关系：关系的上级或下属任一侧都可以发起，审计记在上级员工上。 */
    @Transactional
    public void remove(String agentId, String relationId, String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        access.requireAgentManage(actor, requireAgent(agentId));
        var relation = relations.find(relationId);
        if (relation == null || !(agentId.equals(relation.superiorAgentId()) || agentId.equals(relation.subordinateAgentId()))) {
            throw new IllegalArgumentException("组织关系不存在");
        }
        if (relations.delete(relation.id()) != 1) throw new IllegalArgumentException("组织关系不存在");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("relationId", relation.id());
        payload.put("superiorAgentId", relation.superiorAgentId());
        payload.put("subordinateAgentId", relation.subordinateAgentId());
        payload.put("businessLineCode", relation.lineCode());
        payload.put("removedFrom", agentId);
        audit(relation.superiorAgentId(), "REMOVE_SUBORDINATE", actor.name(), payload);
    }

    /** 删除员工时一并删除它作为上级或下级的关系，返回条数供审计。须在调用方的事务内执行。 */
    public int deleteByAgent(String agentId) { return relations.deleteByAgent(agentId); }

    /**
     * 新增上级→下属后不得成环：沿上级方向从新上级出发不能走到新下属（否则本条把链首尾接上）。
     * 经过这条关系的最长链是新上级往上的最长链、本条与新下属往下的最长链之和，不能超过上限。
     */
    private void checkChain(String superior, String subordinate) {
        Map<String, List<String>> upward = new HashMap<>();
        Map<String, List<String>> downward = new HashMap<>();
        for (var relation : relations.listAll()) {
            upward.computeIfAbsent(relation.subordinateAgentId(), ignored -> new ArrayList<>()).add(relation.superiorAgentId());
            downward.computeIfAbsent(relation.superiorAgentId(), ignored -> new ArrayList<>()).add(relation.subordinateAgentId());
        }
        if (reachable(upward, superior, subordinate)) throw new IllegalArgumentException("组织关系成环或超过五级");
        int above = longestChain(upward, superior, 1, new HashMap<>());
        int below = longestChain(downward, subordinate, 1, new HashMap<>());
        if (above + 1 + below > MAX_DEPTH) throw new IllegalArgumentException("组织关系成环或超过五级");
    }

    private boolean reachable(Map<String, List<String>> adjacent, String node, String target) {
        Set<String> seen = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>(adjacent.getOrDefault(node, List.of()));
        while (!pending.isEmpty()) {
            String current = pending.pop();
            if (!seen.add(current)) continue;
            if (current.equals(target)) return true;
            pending.addAll(adjacent.getOrDefault(current, List.of()));
        }
        return false;
    }

    /** 从 node 出发沿 adjacent 方向的最长链（关系条数），同一节点只算一次。存量数据成环时递归深度会超过上限，按同一原因拒绝。 */
    private int longestChain(Map<String, List<String>> adjacent, String node, int depth, Map<String, Integer> known) {
        Integer cached = known.get(node);
        if (cached != null) return cached;
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("组织关系成环或超过五级");
        int longest = 0;
        for (String next : adjacent.getOrDefault(node, List.of())) {
            longest = Math.max(longest, 1 + longestChain(adjacent, next, depth + 1, known));
        }
        known.put(node, longest);
        return longest;
    }

    // ---- 运行期读取 ----

    /** 员工的直接上级，按对方员工呈现。 */
    public List<AgentRelationView> superiorViews(String agentId) {
        return relations.listSuperiors(agentId).stream().map(relation -> view(relation, relation.superiorAgentId())).toList();
    }

    /** 员工的直接下属，按对方员工呈现。 */
    public List<AgentRelationView> subordinateViews(String agentId) {
        return relations.listSubordinates(agentId).stream().map(relation -> view(relation, relation.subordinateAgentId())).toList();
    }

    /** 关系视图：对方员工每次读取时取当前值，不做快照；范围按关系的业务线限定裁剪。 */
    private AgentRelationView view(AgentOrgRelationEntity relation, String counterpartId) {
        var agent = agents.findAgent(counterpartId);
        var configuration = agent == null ? null : json.readValue(agent.configurationJson(), AgentConfiguration.class);
        boolean unrestricted = configuration == null || configuration.scopes() == null || configuration.scopes().isEmpty();
        List<AgentScope> scopes;
        if (unrestricted) {
            // 未限定范围的员工按全部启用业务线取，口径同 /api/agents/options 的 scopes；关系限定业务线时只取该业务线。
            scopes = access.allEnabledScopes().stream()
                    .filter(scope -> !relation.limited() || relation.lineCode().equals(scope.businessLineCode())).toList();
        } else {
            scopes = configuration.scopes().stream()
                    .filter(scope -> !relation.limited() || relation.lineCode().equals(scope.businessLineCode())).toList();
        }
        boolean available = relation.limited() ? !scopes.isEmpty() : true;
        return new AgentRelationView(relation.id(), counterpartId, agent == null ? "已删除的数字员工" : agent.name(),
                agent != null && agent.enabled(), relation.limited() ? relation.lineCode() : null, scopes, unrestricted, available,
                relation.duty());
    }

    /** 这名员工当前轮次所在会话的来源；轮次不属于它，或轮次与会话不存在时返回 null。 */
    String conversationSourceOf(String agentId, String runId) {
        if (runId == null || runId.isBlank()) return null;
        var run = agents.findRun(runId);
        if (run == null || !Objects.equals(agentId, run.agentId()) || run.conversationId() == null) return null;
        var conversation = agents.findConversation(run.conversationId());
        return conversation == null ? null : conversation.source();
    }

    /**
     * 工位指引的「组织关系」段（REQ-2f35ccc2）：没有任何关系时返回空串，调用方据此保持原有输出。
     * 带工具的通道写明工具名；当前轮次来自下属的汇报会话时多一条只读要求。
     */
    public String guideSection(String agentId, String runId, AgentPlatformGuide.Channel channel) {
        var superiors = superiorViews(agentId);
        var subordinates = subordinateViews(agentId);
        if (superiors.isEmpty() && subordinates.isEmpty()) return "";
        boolean tools = channel == AgentPlatformGuide.Channel.CLI_WITH_MCP;
        StringBuilder text = new StringBuilder(HEADER);
        if (!subordinates.isEmpty()) {
            text.append("你负责以下数字员工的工作：\n");
            subordinates.forEach(view -> text.append("- ").append(describe(view, businessLineNames::label)).append('\n'));
        }
        if (!superiors.isEmpty()) {
            text.append("你的上级：\n");
            superiors.forEach(view -> text.append("- ").append(describe(view, businessLineNames::label)).append('\n'));
        }
        text.append("遵循要求：\n");
        if (!subordinates.isEmpty()) text.append("- ").append(superiorRule(tools)).append('\n');
        if (!superiors.isEmpty()) text.append("- ").append(subordinateRule(tools)).append('\n');
        if (AgentConversationEntity.ORG_REPORT.equals(conversationSourceOf(agentId, runId))) {
            text.append("- ").append(REPORT_ONLY_RULE).append('\n');
        }
        if (tools) text.append("关系可能在本轮开始后变化，需要最新关系时调用 ").append(READ_TOOL).append("。\n");
        return text.toString();
    }

    /** MCP 工具 get_agent_organization：只认本轮令牌，返回当前员工的直接上级、直接下属与行为要求。 */
    public Map<String, Object> readForChatTurn() {
        var run = AgentChatRunLocator.requireRunByToken(agents, READ_TOOL);
        store.toolContext(run.id());
        var agent = requireAgent(run.agentId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agent", new AgentCounterpartView(agent.id(), agent.name(), agent.enabled()));
        result.put("superiors", superiorViews(agent.id()).stream().map(this::toolView).toList());
        result.put("subordinates", subordinateViews(agent.id()).stream().map(this::toolView).toList());
        result.put("rules", superiorRule(true) + "\n" + subordinateRule(true));
        return result;
    }

    /**
     * MCP 工具 list_subordinate_reports：直接下属最近已结束轮次的正式报告投影。
     * 关系限定业务线时只返回执行范围全部落在该业务线内的轮次；投影不含证据的原始结果与定位。
     */
    public Map<String, Object> reportsForChatTurn(String subordinateAgentId, Integer limit) {
        var run = AgentChatRunLocator.requireRunByToken(agents, REPORTS_TOOL);
        store.toolContext(run.id());
        var agent = requireAgent(run.agentId());
        int size = limit == null ? DEFAULT_REPORTS : Math.max(1, Math.min(MAX_REPORTS, limit));
        boolean specified = subordinateAgentId != null && !subordinateAgentId.isBlank();
        var subordinates = relations.listSubordinates(agent.id()).stream()
                .filter(relation -> !specified || subordinateAgentId.equals(relation.subordinateAgentId())).toList();
        if (specified && subordinates.isEmpty()) throw new IllegalArgumentException("该员工不是你的直接下属");
        List<Map<String, Object>> items = new ArrayList<>();
        for (var relation : subordinates) {
            if (items.size() >= REPORT_TOTAL) break;
            int taken = 0;
            for (var report : reports.listRecentByAgent(relation.subordinateAgentId(), relation.limited() ? REPORT_CANDIDATES : size)) {
                if (taken >= size || items.size() >= REPORT_TOTAL) break;
                var owner = agents.findRun(report.runId());
                // 关系限定业务线时只返回范围完全落在这条业务线内的轮次，避免把关系之外的业务线内容带给上级。
                if (owner == null || relation.limited() && !inside(owner, relation.lineCode())) continue;
                items.add(reportView(relation, report, owner));
                taken++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("note", "报告是下属提交的正式报告的投影，不含证据的原始结果与定位；汇总时注明依据来自哪份报告。");
        return result;
    }

    private boolean inside(AgentRunEntity run, String line) {
        var spec = json.readValue(run.specificationJson(), AgentRunSpec.class);
        return !spec.scopes().isEmpty() && spec.scopes().stream().allMatch(scope -> line.equals(scope.businessLineCode()));
    }

    private Map<String, Object> reportView(AgentOrgRelationEntity relation, AgentReportRows.Report report, AgentRunEntity owner) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("subordinate", counterpart(relation.subordinateAgentId()));
        item.put("runId", report.runId());
        item.put("finishedAt", owner.updatedAt() == null ? null : owner.updatedAt().toInstant(ZoneOffset.UTC).toString());
        item.put("taskId", tasks == null ? null : tasks.taskIdOfRun(report.runId()));
        item.put("scopes", json.readValue(owner.specificationJson(), AgentRunSpec.class).scopes());
        ObjectNode projection = json.createObjectNode();
        projection.put("reportType", report.reportType()).put("title", cut(report.title())).put("conclusion", cut(report.conclusion()))
                .put("assessment", report.assessment());
        projection.set("limitations", cutAll(json.readTree(report.limitationsJson())));
        var checks = json.createArrayNode();
        for (var check : reports.listCheck(report.id())) {
            checks.addObject().put("key", check.key()).put("category", cut(check.category())).put("title", cut(check.title()))
                    .put("outcome", check.outcome()).put("result", cut(check.result()));
        }
        projection.set("checks", checks);
        var findings = json.createArrayNode();
        for (var finding : reports.listFinding(report.id())) {
            // 只带问题本身：不带签名、关联工单与问题引入人。
            findings.addObject().put("key", finding.key()).put("title", cut(finding.title())).put("severity", finding.severity())
                    .put("category", cut(finding.category())).put("verificationStatus", finding.verificationStatus())
                    .put("disposition", finding.disposition()).put("trigger", cut(finding.trigger())).put("analysis", cut(finding.analysis()))
                    .put("impact", cut(finding.impact())).put("recommendation", cut(finding.recommendation()));
        }
        projection.set("findings", findings);
        var actions = json.createArrayNode();
        for (var action : reports.listAction(report.id())) {
            actions.addObject().put("key", action.key()).put("findingKey", action.findingKey()).put("priority", action.priority())
                    .put("description", cut(action.description())).put("acceptanceCriteria", cut(action.acceptanceCriteria()))
                    .put("prerequisite", cut(action.prerequisite()));
        }
        projection.set("actions", actions);
        // 证据只给引用：不带原始结果与可复现定位，原始数据留在下属自己的授权范围内。
        var evidence = json.createArrayNode();
        for (var row : reports.listEvidence(report.id())) {
            evidence.addObject().put("key", row.key()).put("targetType", row.targetType()).put("targetKey", row.targetKey())
                    .put("type", row.type()).put("source", cut(row.source()));
        }
        projection.set("evidenceRefs", evidence);
        item.put("report", projection);
        return item;
    }

    private ArrayNode cutAll(JsonNode values) {
        var result = json.createArrayNode();
        if (values != null && values.isArray()) for (JsonNode value : values) result.add(cut(value.asText()));
        return result;
    }

    private static String cut(String value) {
        return value == null || value.length() <= TEXT_MAX ? value : value.substring(0, TEXT_MAX);
    }

    private Map<String, Object> toolView(AgentRelationView view) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("relationId", view.relationId());
        item.put("agentId", view.agentId());
        item.put("name", view.name());
        item.put("enabled", view.enabled());
        item.put("businessLineCode", view.businessLineCode());
        item.put("businessLineLabel", view.businessLineCode() == null ? null : businessLineNames.label(view.businessLineCode()));
        item.put("scopes", view.scopes());
        item.put("unrestricted", view.unrestricted());
        item.put("scopeAvailable", view.scopeAvailable());
        item.put("duty", view.duty());
        return item;
    }

    private static String describe(AgentRelationView view, Function<String, String> businessLine) {
        StringBuilder line = new StringBuilder("「").append(view.name()).append("」");
        if (!view.enabled()) line.append("（已停用）");
        line.append("：范围 ").append(scopeText(view, businessLine));
        if (view.duty() != null && !view.duty().isBlank()) line.append("；职责：").append(view.duty());
        return line.toString();
    }

    static String scopeText(AgentRelationView view) {
        return scopeText(view, code -> code);
    }

    /** @param businessLine 业务线写给人看的文字（名称（编码）），按编码取 */
    static String scopeText(AgentRelationView view, Function<String, String> businessLine) {
        if (view.unrestricted() && view.businessLineCode() == null) return "未限定（全部启用业务线及其环境）";
        if (!view.scopeAvailable()) return businessLine.apply(view.businessLineCode()) + "（不在该员工当前授权范围内）";
        return view.scopes().stream().map(scope -> businessLine.apply(scope.businessLineCode()) + "/" + scope.environmentCode())
                .collect(Collectors.joining("、"));
    }

    static String superiorRule(boolean tools) {
        String tail = "涉及这些范围的汇总或回答，写明依据来自哪份报告或任务；拿不到时如实说明，不替其下结论，不替其出具原始巡检报告。";
        return tools
                ? "作为上级：对所负责员工在约定范围内的工作负责跟进与复核。可用 list_subordinate_reports 读取其最近的正式报告；"
                + "需要其执行或补查时用 assign_subordinate_task 派发，一次指明一个业务线与环境，写清任务与截止，结果会作为汇报回到你的会话。" + tail
                : "作为上级：对所负责员工在约定范围内的工作负责跟进与复核。可以读取其正式报告、向其派发任务，这些需要接入 WorkHub MCP 的对话轮次。" + tail;
    }

    static String subordinateRule(boolean tools) {
        String tail = "在上级负责的范围内，把需要上级知晓的结论、阻塞和升级事项在回复中单独列出，无法核实的内容如实说明。";
        return tools
                ? "作为下属：收到上级派发的任务（会话来源「上级派发」）时按任务执行并在本会话给出结果；"
                + "需要向上级说明阻塞或补充情况时用 report_to_superior 汇报。" + tail
                : "作为下属：收到上级派发的任务（会话来源「上级派发」）时按任务执行并在本会话给出结果。" + tail;
    }

    /** 对方员工的摘要，组织任务视图同样使用。 */
    AgentCounterpartView counterpart(String agentId) {
        var agent = agents.findAgent(agentId);
        return new AgentCounterpartView(agentId, agent == null ? "已删除的数字员工" : agent.name(), agent != null && agent.enabled());
    }

    private AgentDefinitionEntity requireAgent(String agentId) {
        var agent = agents.findAgent(agentId);
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        return agent;
    }

    private static String normalizeLine(String value) {
        if (value == null || value.isBlank()) return "";
        String normalized = value.strip();
        if (normalized.length() > 32) throw new IllegalArgumentException("业务线编码超过长度上限");
        return normalized;
    }

    private void audit(String objectId, String action, String actor, Object payload) {
        agents.insertAudit(UUID.randomUUID().toString(), "AGENT", objectId, action, actor, json.writeValueAsString(payload), now());
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
}
