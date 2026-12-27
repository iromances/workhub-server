package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.ops.signal.SignalBatchMapper;
import cn.aslight.workhub.dao.ops.signal.SignalFingerprintMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ops.signal.SignalMergeRuleMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolTaskMapper;
import cn.aslight.workhub.dao.ops.signal.SignalRowMapper;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolTaskResponse;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchItemEntity;
import cn.aslight.workhub.model.ops.signal.SignalEventView;
import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalMergeRuleEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.model.ops.signal.SignalRowEntity;
import cn.aslight.workhub.service.ops.patrol.PatrolCheckJson;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 信号事件的查询与人工操作（REQ-8537152e，T-09）：事件列表与详情、批次、指纹字典、归并特例；
 * 标噪声与合并、拆分的反馈。页面只做配置与展示，分流与分发的判定都在归并任务里。
 */
@Service
public class SignalQueryService {
    static final int MAX_PAGE_SIZE = 200;
    private static final Set<String> INCIDENT_PHASES = Set.of("DISCOVERED", "RECURRENT", "LIVE", "SPIKE", "FALLING", "STOPPED");
    private static final Set<String> CATEGORIES = Set.of(SignalSupport.CATEGORY_UNKNOWN, SignalSupport.CATEGORY_NOISE, SignalSupport.CATEGORY_KNOWN_ISSUE);
    private static final Set<String> MATCH_TYPES = Set.of("LOGGER", "EXCEPTION");
    /** 消息模板里的占位符，与 {@link SignalFingerprint} 的替换结果一致。 */
    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("<(N|NO|ID|TIME|URL|PATH|STR)>");
    static final String PERMISSION = "ops:system-alert:manage";

    private final SignalIncidentMapper incidents;
    private final SignalBatchMapper batches;
    private final SignalFingerprintMapper dictionary;
    private final SignalMergeRuleMapper rules;
    private final SignalRowMapper rows;
    private final PatrolTaskMapper tasks;
    private final AgentMapper agents;
    private final AgentReportMapper reports;
    private final SystemAuditService audit;
    private final ObjectMapper json;
    private final SignalLifecycleService lifecycle;

    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public SignalQueryService(SignalIncidentMapper incidents, SignalBatchMapper batches, SignalFingerprintMapper dictionary,
                              SignalMergeRuleMapper rules, SignalRowMapper rows, PatrolTaskMapper tasks, AgentMapper agents,
                              AgentReportMapper reports, SystemAuditService audit, ObjectMapper json, SignalLifecycleService lifecycle) {
        this(incidents, batches, dictionary, rules, rows, tasks, agents, reports, audit, json, lifecycle, Clock.systemUTC());
    }

    SignalQueryService(SignalIncidentMapper incidents, SignalBatchMapper batches, SignalFingerprintMapper dictionary,
                              SignalMergeRuleMapper rules, SignalRowMapper rows, PatrolTaskMapper tasks, AgentMapper agents,
                              AgentReportMapper reports, SystemAuditService audit, ObjectMapper json, SignalLifecycleService lifecycle, Clock clock) {
        this.clock = clock;
        this.lifecycle = lifecycle;
        this.incidents = incidents;
        this.batches = batches;
        this.dictionary = dictionary;
        this.rules = rules;
        this.rows = rows;
        this.tasks = tasks;
        this.agents = agents;
        this.reports = reports;
        this.audit = audit;
        this.json = json;
    }

    // ---- 事件 ----

    static final int HISTORY_SIZE = 20;

    @Transactional(readOnly = true)
    public SignalModels.Page<SignalModels.SignalIncidentResponse> incidents(String line, String environment, String status, String reason,
                                                                           String service, String keyword, int page, int pageSize) {
        if (status != null && status.contains(",")) {
            String[] phases = status.split(",", -1);
            if (phases.length > INCIDENT_PHASES.size() || !INCIDENT_PHASES.containsAll(List.of(phases))) {
                throw new IllegalArgumentException("事件状态组合无效");
            }
        }
        int size = size(pageSize);
        long offset = Math.max(page - 1L, 0) * size;
        return new SignalModels.Page<>(incidents.countEvents(line, environment, status, reason, service, keyword),
                incidents.listEvents(line, environment, status, reason, service, keyword, size, offset).stream()
                        .map(SignalQueryService::toResponse).toList());
    }

    @Transactional(readOnly = true)
    public SignalModels.SignalIncidentDetail incident(long id) {
        SignalEventView entity = eventMember(id);
        List<SignalModels.SignalRow> signals = rows.findByIncident(id, 50).stream().map(SignalQueryService::toRow).toList();
        List<SignalModels.SignalIncidentResponse> history = historyRows(entity, 1);
        List<SignalModels.SignalIncidentResponse> otherLines = incidents.listOtherLines(entity.getFingerprint(), entity.getBusinessLineCode(), 10)
                .stream().map(SignalQueryService::toResponse).toList();
        SignalModels.SignalBatchResponse current = entity.getCurrentBatchId() == null ? null : batch(entity.getCurrentBatchId());
        return new SignalModels.SignalIncidentDetail(toResponse(entity), signals, history, otherLines, current, entity.getHistoryTotal());
    }

    @Transactional(readOnly = true)
    public SignalModels.Page<SignalModels.SignalIncidentResponse> history(long id, int page) {
        var entity = eventMember(id);
        return new SignalModels.Page<>(entity.getHistoryTotal(), historyRows(entity, page));
    }

    private List<SignalModels.SignalIncidentResponse> historyRows(SignalIncidentEntity entity, int page) {
        return incidents.listHistory(entity.getBusinessLineCode(), entity.getEnvironmentCode(), entity.getFingerprint(),
                        entity.getId(), HISTORY_SIZE, Math.max(0, page - 1L) * HISTORY_SIZE).stream()
                .map(SignalQueryService::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public SignalModels.IncidentTrend trend(long id) {
        // 范围统计已限定到选定轮次，避免为单张趋势图再聚合全表事件摘要。
        var event = incidents.findById(id);
        if (event == null) throw new IllegalArgumentException("事件不存在: " + id);
        var range = incidents.activityRange(event);
        // 日志入库时间使用平台本地时间，状态流水和事件登记时间使用 UTC。
        ZoneId zone = SignalSupport.STATE.equals(event.getSignalType()) ? ZoneOffset.UTC : ZoneId.systemDefault();
        var start = range.firstSeenAt();
        if (range.firstSampleAt() != null) {
            var firstSample = range.firstSampleAt().atZone(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
            if (firstSample.isBefore(start)) start = firstSample;
        }
        var end = SignalSupport.ACTIVE.equals(event.getStatus()) ? now() : event.getStoppedAt();
        if (end == null) end = event.getLastSeenAt();
        if (end.isBefore(start)) end = start;
        long seconds = java.time.Duration.between(start, end).getSeconds();
        long step = 60;
        for (long candidate : new long[]{60, 300, 900, 3600, 21600, 86400, 604800}) {
            step = candidate;
            if (seconds / step < 240) break;
        }
        if (seconds / step >= 240) step = (seconds / 240 / 86400 + 1) * 86400;
        int size = (int) (seconds / step) + 1;
        var counts = new ArrayList<>(java.util.Collections.nCopies(size, 0L));
        var from = start.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime();
        var to = end.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime();
        for (var bucket : incidents.activityCounts(event, from, to, step)) {
            if (bucket.slot() >= 0 && bucket.slot() < size) counts.set(bucket.slot(), bucket.hits());
        }
        return new SignalModels.IncidentTrend(start, end, step, counts, range.expectedCount());
    }

    private SignalEventView eventMember(long id) {
        SignalEventView member = incidents.findEventMember(id);
        if (member == null) throw new IllegalArgumentException("事件不存在: " + id);
        return member;
    }

    @Transactional
    public SignalModels.SignalIncidentResponse resolve(long id, String reason, String operator) {
        if (reason == null || reason.isBlank() || reason.strip().length() > 1000) {
            throw new IllegalArgumentException("请填写解决说明，最多 1000 字");
        }
        var event = incidents.lockById(id);
        if (event == null) throw new IllegalArgumentException("事件不存在");
        if (SignalSupport.STOPPED.equals(event.getStatus())) return toResponse(event);
        lifecycle.resolve(event, operator, reason.strip(), now());
        var result = incidents.findById(id);
        record(operator, "RESOLVE", "SIGNAL_INCIDENT", id, event, result);
        return toResponse(result);
    }

    /** 标为噪声：同指纹的字典归为噪声，未结束的事件关闭，之后同一指纹的新信号不再生成事件。 */
    @Transactional
    public SignalModels.SignalIncidentResponse dismiss(long id, String reason, String operator) {
        SignalIncidentEntity entity = incidents.lockById(id);
        if (entity == null) throw new IllegalArgumentException("事件不存在");
        if (!Long.valueOf(0L).equals(entity.getActiveKey())) throw new IllegalArgumentException("该事件已结束，请在最新一轮操作");
        LocalDateTime now = now();
        List<SignalFingerprintEntity> entries = dictionary.listByFingerprint(entity.getBusinessLineCode(), entity.getEnvironmentCode(), entity.getFingerprint());
        for (SignalFingerprintEntity entry : entries) {
            dictionary.updateCategory(entry.getId(), SignalSupport.CATEGORY_NOISE, reason, entry.getRelatedTicketId(), now);
        }
        for (SignalIncidentEntity open : incidents.listOpenByFingerprint(entity.getBusinessLineCode(), entity.getEnvironmentCode(), entity.getFingerprint())) {
            incidents.dismiss(open.getId(), operator, reason, now);
        }
        record(operator, "DISMISS", "SIGNAL_INCIDENT", id, entity, Map.of("fingerprint", entity.getFingerprint(), "reason", String.valueOf(reason),
                "dictionaryEntries", entries.size()));
        return toResponse(incidents.findById(id));
    }

    /** 人工反馈：MERGE 表示与另一个事件是同一个问题（生成一条把它并过去的特例）；SPLIT 表示这里混了两个问题（生成一条待调整的停用特例）。 */
    @Transactional
    public SignalMergeRuleEntity feedback(long id, SignalModels.SignalFeedback feedback, String operator) {
        SignalIncidentEntity entity = requireIncident(id);
        if (feedback.action() == null || feedback.targetIncidentId() == null) throw new IllegalArgumentException("请选择反馈类型与对照的事件");
        SignalIncidentEntity target = requireIncident(feedback.targetIncidentId());
        if ("MERGED".equals(entity.getStatus()) || "MERGED".equals(target.getStatus())) {
            throw new IllegalArgumentException("已并入的记录仅供回看，请选择当前轮次");
        }
        if (!Objects.equals(entity.getBusinessLineCode(), target.getBusinessLineCode())
                || !Objects.equals(entity.getEnvironmentCode(), target.getEnvironmentCode())) {
            throw new IllegalArgumentException("只能对同一业务线、同一环境的事件提交归并反馈");
        }
        LocalDateTime now = now();
        SignalMergeRuleEntity rule = new SignalMergeRuleEntity();
        rule.setMatchType("EXCEPTION");
        rule.setMatchValue(entity.getExceptionClass() == null ? "UNKNOWN" : entity.getExceptionClass());
        rule.setOrigin("FEEDBACK");
        rule.setRemark("反馈：" + describe(feedback.action()) + "；事件 #" + id + "（" + entity.getServiceName() + "）与 #"
                + target.getId() + "（" + target.getServiceName() + "）" + (feedback.note() == null || feedback.note().isBlank() ? "" : "；" + feedback.note()));
        rule.setCreatedBy(operator);
        rule.setCreatedAt(now);
        rule.setUpdatedAt(now);
        switch (feedback.action().toUpperCase(java.util.Locale.ROOT)) {
            case "MERGE" -> {
                if (Objects.equals(entity.getFingerprint(), target.getFingerprint())) {
                    throw new IllegalArgumentException("两条记录已属于同一事件，无需重复生成归并特例");
                }
                if (target.getMessageTemplate() == null) throw new IllegalArgumentException("对照事件没有消息模板，无法生成合并特例");
                if (!Objects.equals(entity.getExceptionClass(), target.getExceptionClass())
                        || !Objects.equals(entity.getAppFrame(), target.getAppFrame()) || !Objects.equals(entity.getServiceName(), target.getServiceName())) {
                    throw new IllegalArgumentException("两个事件的异常、应用帧或服务不同，不能直接合并；请在归并特例里手工调整替换规则");
                }
                boolean byLogger = entity.getLoggerName() != null;
                if (byLogger && !Objects.equals(entity.getLoggerName(), target.getLoggerName())) {
                    throw new IllegalArgumentException("两个事件的 logger 不同，替换规则合并不了；请在归并特例里手工调整");
                }
                // 只把这个事件的消息改写成对照事件的模板：同一 logger 或同一异常类下的其他消息不受影响
                rule.setMatchType(byLogger ? "LOGGER" : "EXCEPTION");
                rule.setMatchValue(byLogger ? entity.getLoggerName() : entity.getExceptionClass() == null ? "UNKNOWN" : entity.getExceptionClass());
                var replacements = json.createArrayNode();
                var pair = replacements.addArray();
                pair.add(templateRegex(entity.getMessageTemplate()));
                pair.add(target.getMessageTemplate());
                rule.setExtraReplacements(replacements.toString());
                rule.setFixedTemplate(null);
                rule.setEnabled(true);
            }
            case "SPLIT" -> {
                // 这里混了两个问题：说明模板去得太多。平台不替人决定保留哪个变量，先生成一条停用的特例，等人调整替换规则后启用。
                rule.setExtraReplacements("[]");
                rule.setEnabled(false);
            }
            default -> throw new IllegalArgumentException("反馈类型只能是 MERGE 或 SPLIT");
        }
        rules.insert(rule);
        record(operator, "FEEDBACK_" + feedback.action().toUpperCase(java.util.Locale.ROOT), "SIGNAL_MERGE_RULE", rule.getId(), entity,
                Map.of("ruleId", rule.getId(), "action", feedback.action(), "targetIncidentId", target.getId(), "matchType", rule.getMatchType(),
                        "matchValue", String.valueOf(rule.getMatchValue()), "fixedTemplate", String.valueOf(rule.getFixedTemplate()), "enabled", rule.getEnabled()));
        return rule;
    }

    /**
     * 把消息模板还原成能匹配原文的正则：占位符处换成对应的宽泛匹配，其余按字面。
     * 原文里被替换掉的变量多种多样，所以生成的规则只在变量形态一致时命中；不命中时由人在归并特例里调整。
     */
    static String templateRegex(String template) {
        StringBuilder regex = new StringBuilder("^");
        Matcher placeholders = PLACEHOLDER.matcher(template == null ? "" : template);
        int cursor = 0;
        while (placeholders.find()) {
            if (placeholders.start() > cursor) regex.append(Pattern.quote(template.substring(cursor, placeholders.start())));
            regex.append(switch (placeholders.group(1)) {
                case "N" -> "\\d+(?:\\.\\d+)?";
                case "NO" -> "[A-Za-z0-9]+";
                case "TIME" -> "(?:\\d{2,4}[-/.]\\d{1,2}[-/.]\\d{1,2}(?:[T ]\\d{1,2}:\\d{2}(?::\\d{2})?)?|\\d{1,2}:\\d{2}(?::\\d{2})?)";
                case "STR" -> "(?:\"[^\"]{24,}\"|'[^']{24,}')";
                default -> "\\S+"; // ID、URL、PATH
            });
            cursor = placeholders.end();
        }
        if (cursor < (template == null ? 0 : template.length())) regex.append(Pattern.quote(template.substring(cursor)));
        return regex.append("$").toString();
    }

    // ---- 批次与任务 ----

    public SignalModels.Page<SignalModels.SignalBatchResponse> batches(String line, String environment, String status, int page, int pageSize) {
        int size = size(pageSize);
        int offset = Math.max(page - 1, 0) * size;
        return new SignalModels.Page<>(batches.count(line, environment, status),
                batches.list(line, environment, status, size, offset).stream().map(this::toResponse).toList());
    }

    public SignalModels.SignalBatchResponse batch(long id) {
        SignalBatchEntity entity = batches.findById(id);
        if (entity == null) throw new IllegalArgumentException("批次不存在: " + id);
        return toResponse(entity);
    }

    /** 巡检任务：定时、即时派发、信号三类；应检清单快照与缺项解析成数组。 */
    public SignalModels.Page<PatrolTaskResponse> tasks(String triggerType, String line, String environment, String status, int page, int pageSize) {
        int size = size(pageSize);
        int offset = Math.max(page - 1, 0) * size;
        List<PatrolTaskEntity> entities = tasks.list(triggerType, line, environment, status, null, size, offset);
        Map<String, String> names = new HashMap<>();
        for (PatrolTaskEntity entity : entities) {
            if (entity.getAgentId() == null || names.containsKey(entity.getAgentId())) continue;
            var agent = agents.findAgent(entity.getAgentId());
            names.put(entity.getAgentId(), agent == null ? null : agent.name());
        }
        List<PatrolTaskResponse> items = new ArrayList<>();
        for (PatrolTaskEntity entity : entities) {
            items.add(PatrolTaskResponse.of(entity, names.get(entity.getAgentId()),
                    PatrolCheckJson.requiredChecks(entity.getRequiredChecksJson(), json),
                    PatrolCheckJson.missing(entity.getMissingJson(), json)));
        }
        return new SignalModels.Page<>(tasks.count(triggerType, line, environment, status, null), items);
    }

    // ---- 指纹字典 ----

    public SignalModels.Page<SignalFingerprintEntity> dictionary(String line, String environment, String category, String keyword, int page, int pageSize) {
        int size = size(pageSize);
        int offset = Math.max(page - 1, 0) * size;
        return new SignalModels.Page<>(dictionary.count(line, environment, category, keyword),
                dictionary.list(line, environment, category, keyword, size, offset));
    }

    /**
     * 改归类与处置说明。标为噪声时顺带关闭同指纹的未结束事件；标为已知问题时撤掉它们的待派标记
     * （人已经认定是已知问题，就不再派给巡检员工核实；还在未结束批次里的由批次收口决定）。
     */
    @Transactional
    public SignalFingerprintEntity categorize(long id, SignalModels.SignalCategoryRequest request, String operator) {
        SignalFingerprintEntity entity = dictionary.findById(id);
        if (entity == null) throw new IllegalArgumentException("指纹不存在: " + id);
        String category = request.category() == null ? "" : request.category().strip().toUpperCase(java.util.Locale.ROOT);
        if (!CATEGORIES.contains(category)) throw new IllegalArgumentException("归类只能是 UNKNOWN、NOISE 或 KNOWN_ISSUE");
        LocalDateTime now = now();
        dictionary.updateCategory(id, category, request.handlingNote(), entity.getRelatedTicketId(), now);
        for (SignalIncidentEntity open : incidents.listOpenByFingerprint(entity.getBusinessLineCode(), entity.getEnvironmentCode(), entity.getFingerprint())) {
            if (SignalSupport.CATEGORY_NOISE.equals(category)) {
                incidents.dismiss(open.getId(), operator, "字典标为噪声", now);
            } else if (SignalSupport.CATEGORY_KNOWN_ISSUE.equals(category) && Boolean.TRUE.equals(open.getPendingDispatch())
                    && open.getCurrentBatchId() == null) {
                incidents.updatePending(open.getId(), false, 0, null, now);
            }
        }
        record(operator, "CATEGORIZE", "SIGNAL_FINGERPRINT", id, entity,
                Map.of("category", category, "handlingNote", String.valueOf(request.handlingNote())));
        return dictionary.findById(id);
    }

    // ---- 归并特例 ----

    public List<SignalMergeRuleEntity> rules() {
        return rules.list();
    }

    @Transactional
    public SignalMergeRuleEntity createRule(SignalModels.SignalMergeRuleRequest request, String operator) {
        SignalMergeRuleEntity entity = new SignalMergeRuleEntity();
        LocalDateTime now = now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setCreatedBy(operator);
        entity.setOrigin("MANUAL");
        apply(entity, request);
        rules.insert(entity);
        record(operator, "CREATE", "SIGNAL_MERGE_RULE", entity.getId(), null, entity);
        return entity;
    }

    @Transactional
    public SignalMergeRuleEntity updateRule(long id, SignalModels.SignalMergeRuleRequest request, String operator) {
        SignalMergeRuleEntity entity = rules.findById(id);
        if (entity == null) throw new IllegalArgumentException("归并特例不存在: " + id);
        SignalMergeRuleEntity before = copy(entity);
        apply(entity, request);
        entity.setUpdatedAt(now());
        rules.update(entity);
        record(operator, "UPDATE", "SIGNAL_MERGE_RULE", id, before, entity);
        return entity;
    }

    @Transactional
    public void deleteRule(long id, String operator) {
        SignalMergeRuleEntity entity = rules.findById(id);
        if (entity == null) return;
        rules.delete(id);
        record(operator, "DELETE", "SIGNAL_MERGE_RULE", id, entity, null);
    }

    private void apply(SignalMergeRuleEntity entity, SignalModels.SignalMergeRuleRequest request) {
        String type = request.matchType() == null ? "" : request.matchType().strip().toUpperCase(java.util.Locale.ROOT);
        if (!MATCH_TYPES.contains(type)) throw new IllegalArgumentException("匹配类型只能是 LOGGER 或 EXCEPTION");
        entity.setMatchType(type);
        if (request.matchValue() == null || request.matchValue().isBlank()) throw new IllegalArgumentException("匹配值不能为空");
        entity.setMatchValue(SignalSupport.abbreviate(request.matchValue().strip(), 255));
        String replacements = request.extraReplacements() == null || request.extraReplacements().isBlank() ? null : request.extraReplacements().strip();
        if (replacements != null) {
            try {
                String[][] parsed = json.readValue(replacements, String[][].class);
                for (String[] pair : parsed) {
                    if (pair.length != 2) throw new IllegalArgumentException("追加替换的每一项都要是 [正则, 替换] 两个元素");
                    try {
                        java.util.regex.Pattern.compile(pair[0]);
                    } catch (RuntimeException ex) {
                        throw new IllegalArgumentException("正则无效：" + pair[0]);
                    }
                }
            } catch (tools.jackson.core.JacksonException ex) {
                throw new IllegalArgumentException("追加替换必须是 [[正则, 替换], ...] 形式的 JSON");
            }
        }
        entity.setExtraReplacements(SignalSupport.abbreviate(replacements, 2000));
        entity.setFixedTemplate(request.fixedTemplate() == null || request.fixedTemplate().isBlank() ? null
                : SignalSupport.abbreviate(request.fixedTemplate().strip(), 500));
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setRemark(request.remark() == null || request.remark().isBlank() ? null : SignalSupport.abbreviate(request.remark().strip(), 500));
    }

    // ---- 转换 ----

    private SignalModels.SignalBatchResponse toResponse(SignalBatchEntity entity) {
        List<SignalIncidentEntity> members = incidents.listByBatch(entity.getId());
        Map<Long, SignalBatchItemEntity> items = new java.util.HashMap<>();
        for (SignalBatchItemEntity item : batches.listItems(entity.getId())) items.put(item.getIncidentId(), item);
        return new SignalModels.SignalBatchResponse(entity.getId(), entity.getBusinessLineCode(), entity.getEnvironmentCode(), entity.getAgentId(),
                agentName(entity.getAgentId()), entity.getConversationId(), entity.getSourceRef(), entity.getIncidentCount(), entity.getStatus(),
                Boolean.TRUE.equals(entity.getHasHardSignal()), entity.getCreatedAt(), entity.getStartedAt(), entity.getEndedAt(), entity.getRunId(),
                entity.getReportId(), entity.getFallbackNotifiedAt(), entity.getFallbackReason(), entity.getResultSummary(), entity.getFailureReason(),
                members.stream().map(incident -> new SignalModels.SignalBatchResponse.SignalBatchItem(items.get(incident.getId()).getId(),
                        incident.getId(), items.get(incident.getId()).getPosition(), items.get(incident.getId()).getFindingKey(), incident.getFingerprint(),
                        incident.getServiceName(), incident.getStatus(), incident.getVerificationResult(), incident.getVerificationSummary(), incident.getPhase())).toList());
    }

    private String agentName(String agentId) {
        AgentDefinitionEntity agent = agentId == null ? null : agents.findAgent(agentId);
        return agent == null ? null : agent.name();
    }

    static SignalModels.SignalIncidentResponse toResponse(SignalIncidentEntity e) {
        return new SignalModels.SignalIncidentResponse(e.getId(), e instanceof SignalEventView event ? event.summary() : null,
                e.getSignalType(), e.getSourceCode(), e.getMonitorType(), e.getObjectKey(),
                e.getFingerprint(), e.getBusinessLineCode(), e.getEnvironmentCode(), e.getServiceName(), e.getStatus(), e.getReason(),
                e.getFirstSeenAt(), e.getLastSeenAt(), e.getSignalCount(), e.getPeakPerMinute(), e.getRepresentativeSignalId(),
                e.getRepresentativeMessage(), e.getExceptionClass(), e.getAppFrame(), e.getLoggerName(), e.getMessageTemplate(),
                e.getPreviousIncidentId(), e.getRelatedTicketId(), e.getCurrentBatchId(), e.getLastBatchId(), e.getLastDispatchedAt(),
                e.getNextDispatchAt(), e.getPendingDispatch(), e.getDispatchCount(), e.getDirectNotifiedAt(), e.getVerificationResult(),
                e.getVerificationSummary(), e.getVerifiedAt(), e.getDismissedBy(), e.getDismissedAt(), e.getDismissReason(), e.getCreatedAt(),
                e.getPhase(), e.getRecurrenceCount(), e.getSpikeCount(), e.getSpikedAt(), e.getFellAt(), e.getStoppedAt(), e.getStoppedBy(),
                e.getStopReason(), e.getDisposition());
    }

    private static SignalModels.SignalRow toRow(SignalRowEntity row) {
        return new SignalModels.SignalRow(row.getId(), row.getSourceType(), row.getServiceName(), row.getTitle(), row.getMessage(), row.getErrorType(),
                row.getEventCategory(), row.getOccurredAt(), row.getCreatedAt(), row.getTraceId(), row.getRequestId());
    }

    private SignalIncidentEntity requireIncident(long id) {
        SignalIncidentEntity entity = incidents.findById(id);
        if (entity == null) throw new IllegalArgumentException("事件不存在: " + id);
        return entity;
    }

    private void record(String operator, String action, String type, Long id, Object before, Object after) {
        audit.operation(operator, PERMISSION, action, type, String.valueOf(id), write(before), write(after), "SUCCESS", null, null);
    }

    private String write(Object value) {
        try {
            return value == null ? null : json.writeValueAsString(value);
        } catch (tools.jackson.core.JacksonException ex) {
            return String.valueOf(value);
        }
    }

    private static SignalMergeRuleEntity copy(SignalMergeRuleEntity source) {
        SignalMergeRuleEntity target = new SignalMergeRuleEntity();
        target.setId(source.getId());
        target.setMatchType(source.getMatchType());
        target.setMatchValue(source.getMatchValue());
        target.setExtraReplacements(source.getExtraReplacements());
        target.setFixedTemplate(source.getFixedTemplate());
        target.setEnabled(source.getEnabled());
        target.setOrigin(source.getOrigin());
        target.setRemark(source.getRemark());
        target.setCreatedBy(source.getCreatedBy());
        target.setCreatedAt(source.getCreatedAt());
        target.setUpdatedAt(source.getUpdatedAt());
        return target;
    }

    private static String describe(String action) {
        return "MERGE".equalsIgnoreCase(action) ? "这两个是同一个问题" : "这个事件里混了两个问题";
    }

    private static int size(int pageSize) {
        return pageSize <= 0 ? 20 : Math.min(pageSize, MAX_PAGE_SIZE);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
