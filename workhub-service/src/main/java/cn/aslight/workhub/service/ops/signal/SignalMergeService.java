package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.ops.signal.MonitorStatusTransitionMapper;
import cn.aslight.workhub.dao.ops.signal.SignalCursorMapper;
import cn.aslight.workhub.dao.ops.signal.SignalFingerprintMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ops.signal.SignalMergeRuleMapper;
import cn.aslight.workhub.dao.ops.signal.SignalRowMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.ops.SystemAlertEventCategory;
import cn.aslight.workhub.model.ops.SystemAlertLogSourceType;
import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalMergeRuleEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.model.ops.signal.SignalRowEntity;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.ops.PatrolAlertRouting;
import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.service.ops.signal.SignalFingerprint.Input;
import cn.aslight.workhub.service.ops.signal.SignalFingerprint.MergeRule;
import cn.aslight.workhub.service.ops.signal.SignalFingerprint.Parts;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 平台持续监控（REQ-8537152e，Design §2.6、§2.7）：按水位读取新信号行，计算指纹并写回，维护指纹字典，
 * 把信号行归入事件，并对事件做分流判定。这就是需求发起人所说的“保活”：平台的后台服务一直盯着各业务线的事件，
 * 不依赖任何数字员工在线。
 *
 * <p>每轮扫描是一个事务：任何一步失败整体回滚，水位不动，下一轮重试；重复执行不改变结果。
 * 归并与触发只认两种信号形态（日志类、状态类），不认具体来源；来源停用的行只让水位越过。ELK 采集里归入「慢 SQL」的行
 * 算独立的来源 {@link SignalSourceService#ELK_SLOW_SQL}，默认停用，慢 SQL 因此只留在系统预警（v1.9）。信号配置只控制“派不派人”：
 * 没启用的业务线照常计算指纹、累积字典与事件，只是不标记待派。
 *
 * <p>分流情形固定、参数可配（不做规则引擎）。多个情形同时命中时的优先级：
 * 硬信号 &gt; 量激增 &gt; 复现 &gt; 已有未关闭工单 &gt; 新指纹 &gt; 慢性错误 &gt; 其他已知。噪声在字典里就被丢弃。
 */
@Service
public class SignalMergeService {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolDecisionService decisions;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolGradingSettings grading;

    private boolean managed(SignalIncidentEntity incident) {
        return grading != null && grading.managed(incident.getBusinessLineCode(), incident.getEnvironmentCode());
    }
    private static final Logger log = LoggerFactory.getLogger(SignalMergeService.class);
    static final String STATE_ERROR = "ERROR";
    static final String NOTICE_SEVERITY = "P1";
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyyMMddHH");

    private final SignalRowMapper rows;
    private final MonitorStatusTransitionMapper transitions;
    private final SignalFingerprintMapper dictionary;
    private final SignalMergeRuleMapper rules;
    private final SignalIncidentMapper incidents;
    private final SignalCursorMapper cursors;
    private final IterationTicketMapper tickets;
    private final SignalSourceService sources;
    private final SignalConfigService configs;
    private final SignalDefaults defaults;
    private final SignalNotifier notifier;
    private final AgentOrgRelationMapper relations;
    private final ObjectMapper json;
    private final SignalLifecycleService lifecycle;
    private final Clock clock;
    private final TransactionTemplate tx;

    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    @Autowired
    public SignalMergeService(SignalRowMapper rows, MonitorStatusTransitionMapper transitions, SignalFingerprintMapper dictionary,
                              SignalMergeRuleMapper rules, SignalIncidentMapper incidents, SignalCursorMapper cursors,
                              IterationTicketMapper tickets, SignalSourceService sources, SignalConfigService configs,
                              SignalDefaults defaults, SignalNotifier notifier, AgentOrgRelationMapper relations,
                              PlatformTransactionManager transactionManager, ObjectMapper json, SignalLifecycleService lifecycle) {
        this(rows, transitions, dictionary, rules, incidents, cursors, tickets, sources, configs, defaults, notifier, relations,
                transactionManager, json, lifecycle, Clock.systemUTC());
    }

    SignalMergeService(SignalRowMapper rows, MonitorStatusTransitionMapper transitions, SignalFingerprintMapper dictionary,
                       SignalMergeRuleMapper rules, SignalIncidentMapper incidents, SignalCursorMapper cursors,
                       IterationTicketMapper tickets, SignalSourceService sources, SignalConfigService configs,
                       SignalDefaults defaults, SignalNotifier notifier, AgentOrgRelationMapper relations,
                       PlatformTransactionManager transactionManager, ObjectMapper json, SignalLifecycleService lifecycle, Clock clock) {
        this.lifecycle = lifecycle;
        this.rows = rows;
        this.transitions = transitions;
        this.dictionary = dictionary;
        this.rules = rules;
        this.incidents = incidents;
        this.cursors = cursors;
        this.tickets = tickets;
        this.sources = sources;
        this.configs = configs;
        this.defaults = defaults;
        this.notifier = notifier;
        this.relations = relations;
        this.json = json;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /** 一轮扫描的事实：处理的信号行数、翻转流水数、新建的事件数。 */
    public record Scan(int rows, int transitions, int created) {
    }

    /** 一轮扫描：读增量、算指纹、归入事件、分流，最后把停了的事件转为已停止。 */
    public Scan ingest() {
        Context context = new Context(configs.resolveEnabled(), now());
        return tx.execute(status -> {
            int rowCount = ingestRows(context);
            int transitionCount = ingestTransitions(context);
            refreshSpikes(context);
            stopStale(context.now);
            return new Scan(rowCount, transitionCount, context.created);
        });
    }

    /** 一轮扫描内的缓存与配置快照。 */
    private final class Context {
        final Map<String, SignalConfigService.Resolved> enabled;
        final LocalDateTime now;
        final Map<String, SignalFingerprintEntity> dictionaryCache = new HashMap<>();
        /** 这个范围有没有能接收批次的巡检员工：一轮扫描里按范围算一次。 */
        final Map<String, Boolean> served = new HashMap<>();
        final Set<String> unknownFingerprints = new HashSet<>();
        List<MergeRule> mergeRules;
        Set<String> explodingServices;
        final Map<String, String> taskFingerprints = new HashMap<>();
        final Set<Long> activityChecked = new HashSet<>();
        int created;

        Context(Map<String, SignalConfigService.Resolved> enabled, LocalDateTime now) {
            this.enabled = enabled;
            this.now = now;
        }

        SignalModels.SignalParams params(String line, String environment) {
            SignalConfigService.Resolved resolved = enabled.get(SignalConfigService.keyOf(line, environment));
            return resolved == null ? defaults.params() : resolved.params();
        }

        /**
         * 事件要不要进入待派：业务线启用了，而且此刻有能接收批次的巡检员工。启用了但没有员工的业务线（比如全部业务线共用一份配置、
         * 这条线还没有自己的巡检员工）与没启用一样只记事件、不派人，硬信号照常直通通报。
         */
        boolean dispatchable(String line, String environment) {
            String key = SignalConfigService.keyOf(line, environment);
            SignalConfigService.Resolved resolved = enabled.get(key);
            if (resolved == null) return false;
            return served.computeIfAbsent(key, k -> SignalDispatchService.resolveAgent(configs, relations, resolved, line, environment) != null);
        }

        SignalConfigService.Resolved resolved(String line, String environment) {
            return enabled.get(SignalConfigService.keyOf(line, environment));
        }

        List<MergeRule> mergeRules() {
            if (mergeRules == null) {
                mergeRules = rules.listEnabled().stream().map(rule -> toMergeRule(rule, json)).toList();
            }
            return mergeRules;
        }
    }

    // ---- 日志类信号 ----

    /**
     * 信号行归属的来源（Design §13.2）：ELK 采集里归入「慢 SQL」的行算独立的来源 {@link SignalSourceService#ELK_SLOW_SQL}，
     * 是否参与巡检由它自己的启用开关决定；其余行沿用行上的来源编码。只认类别不认 logger，类别由系统预警的过滤规则决定。
     */
    static String sourceOf(SignalRowEntity row) {
        String source = row.getSourceType() == null ? "" : row.getSourceType();
        // 事件行上的来源是读取日志的地方，自 REQ-ac608c0d 起可以是 ELK 或华为云 LTS，两者都归到已登记的信号来源 ELK：
        // 归并只处理已启用的日志类来源编码，对不上的行会被直接跳过。
        if (SignalSourceService.ELK.equals(source) || SystemAlertLogSourceType.LTS.name().equals(source)) {
            return SystemAlertEventCategory.SLOW_SQL.name().equalsIgnoreCase(row.getEventCategory())
                    ? SignalSourceService.ELK_SLOW_SQL : SignalSourceService.ELK;
        }
        return source;
    }

    private int ingestRows(Context context) {
        Long cursor = cursors.find(SignalSupport.CURSOR_ROWS);
        if (cursor == null) return initializeRowCursor(context.now);
        Set<String> logSources = sources.enabledLogCodes();
        List<SignalRowEntity> batch = rows.findAfter(cursor, rows.findMaxId(), defaults.scanMaxRows());
        if (batch.isEmpty()) return 0;

        SignalFingerprint fingerprint = new SignalFingerprint(List.of());
        Set<String> exploding = explodingServices(context);
        // 同一个指纹的行一起处理：键 = 业务线|环境|指纹
        Map<String, List<SignalRowEntity>> groups = new LinkedHashMap<>();
        Map<String, SignalFingerprintEntity> templates = new HashMap<>();
        for (SignalRowEntity row : batch) {
            String source = sourceOf(row);
            if (!logSources.contains(source)) continue; // 来源已停用：不算指纹，只让水位越过它
            String line = row.getBusinessLineCode();
            String environment = row.getEnvironmentCode() == null ? "" : row.getEnvironmentCode();
            String service = row.getServiceName() == null ? "" : row.getServiceName();
            Input input = new Input(service, environment, row.getErrorType(), row.getStackTrace(),
                    SignalSupport.fingerprintMessage(source, row.getTitle(), row.getMessage()), row.getTitle(),
                    SignalSupport.subjectOf(source, row.getTitle()));
            Parts parts = fingerprint.parts(input, context.mergeRules());
            String hash = fingerprint.of(parts);
            String subject = SignalSupport.taskSubject(row);
            if (subject != null) {
                // 调度失败、卡死和静默各只有一种恢复依据，详情文案变化不应把同一任务拆成多个事件。
                String template = subject.endsWith(":EXECUTION") ? parts.messageTemplate() : null;
                String stable = fingerprint.of(new Parts(service, environment, parts.topException(), parts.rootCause(), parts.appFrame(),
                        null, template, parts.fromStack(), subject));
                String legacy = hash;
                hash = context.taskFingerprints.computeIfAbsent(dictionaryKey(line, environment, service, stable),
                        ignored -> taskFingerprint(context, line, environment, service, subject, stable, legacy));
                input = new Input(service, environment, input.errorType(), input.stackTrace(), input.message(), input.logger(), subject);
            }
            boolean degraded = false;
            if (exploding.contains(service) && !known(context, line, environment, service, hash)) {
                // 基数超限：这个服务的新指纹降级为只按异常与应用帧归并，并提示需要调规则
                hash = fingerprint.degraded(input);
                degraded = true;
            }
            String key = line + "\u0001" + environment + "\u0001" + hash;
            String groupFingerprint = hash;
            boolean groupDegraded = degraded;
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
            templates.computeIfAbsent(key, k -> newFingerprint(line, environment, service, groupFingerprint, SignalSupport.LOG, parts, groupDegraded, row, context.now));
        }

        for (Map.Entry<String, List<SignalRowEntity>> entry : groups.entrySet()) {
            List<SignalRowEntity> group = entry.getValue();
            var template = templates.get(entry.getKey());
            var open = incidents.lockOpen(template.getBusinessLineCode(), template.getEnvironmentCode(), template.getFingerprint());
            // 分开处理一页内的旧补采与新异常。新一轮也继承上一次的恢复边界。
            if (open != null && open.getRecoveredThrough() != null) {
                var late = group.stream().filter(row -> !observedAt(row, context.now).isAfter(open.getRecoveredThrough()))
                        .map(SignalRowEntity::getId).toList();
                if (!late.isEmpty()) {
                    Long prior = SignalSupport.STOPPED.equals(open.getStatus()) ? open.getId() : open.getPreviousIncidentId();
                    rows.updateMergeResult(late, template.getFingerprint(), prior);
                    group.removeIf(row -> !observedAt(row, context.now).isAfter(open.getRecoveredThrough()));
                    if (group.isEmpty()) continue;
                }
            }
            // 日志表的 created_at 是平台收到信号的本地时间。按这次事件取值，不能沿用历史指纹的首见时间。
            LocalDateTime firstSeen = group.stream().map(SignalRowEntity::getCreatedAt).filter(Objects::nonNull)
                    .map(time -> time.atZone(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime())
                    .filter(time -> !time.isAfter(context.now)).min(LocalDateTime::compareTo).orElse(context.now);
            var representative = group.stream().max(java.util.Comparator
                    .comparing((SignalRowEntity row) -> observedAt(row, context.now)).thenComparing(SignalRowEntity::getId)).orElseThrow();
            SignalIncidentEntity incident = absorb(context, template, open, group.size(), minuteCounts(group),
                    representative, firstSeen);
            List<Long> ids = group.stream().map(SignalRowEntity::getId).toList();
            rows.updateMergeResult(ids, templates.get(entry.getKey()).getFingerprint(), incident == null ? null : incident.getId());
        }
        if (cursors.advance(SignalSupport.CURSOR_ROWS, cursor, batch.getLast().getId(), context.now) != 1) {
            throw new IllegalStateException("信号水位已被别的执行器推进，本轮放弃");
        }
        return batch.size();
    }

    /** 升级时沿用已登记的旧指纹和工单，代表行必须证明它属于同一调度库、任务与故障类型。 */
    private String taskFingerprint(Context context, String line, String environment, String service,
                                   String subject, String stable, String legacy) {
        if (findDictionary(context, line, environment, service, stable) != null) return stable;
        var old = findDictionary(context, line, environment, service, legacy);
        if (old == null || old.getLastIncidentId() == null) return stable;
        var event = incidents.findById(old.getLastIncidentId());
        if (event == null || event.getRepresentativeSignalId() == null) return stable;
        return subject.equals(SignalSupport.taskSubject(rows.findById(event.getRepresentativeSignalId()))) ? legacy : stable;
    }

    /** 原始日志和调度库使用库端本地时间，事件时间使用 UTC。 */
    static LocalDateTime observedAt(SignalRowEntity row, LocalDateTime fallback) {
        var time = row.getOccurredAt() == null ? row.getCreatedAt() : row.getOccurredAt();
        return time == null ? fallback : time.atZone(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    /** 第一次运行：以当前最大 ID 为基线，历史行不回填（Design §3）。 */
    private int initializeRowCursor(LocalDateTime now) {
        long maxId = rows.findMaxId();
        try {
            cursors.insert(SignalSupport.CURSOR_ROWS, maxId, now);
            notifier.audit("SIGNAL_CURSOR_INIT", "SIGNAL_CURSOR", SignalSupport.CURSOR_ROWS, Map.of("lastId", maxId));
        } catch (DuplicateKeyException ignored) {
            // 别的执行器已经建了水位，下一轮按它读
        }
        return 0;
    }

    /**
     * 把一批同指纹的信号并入字典与事件，并做分流。
     *
     * @return 事件；指纹被标为噪声时返回 null（丢弃，不建事件）
     */
    private SignalIncidentEntity absorb(Context context, SignalFingerprintEntity template, SignalIncidentEntity open,
                                        long count, Map<String, Long> minutes,
                                        SignalRowEntity representative, LocalDateTime firstSeen) {
        String line = template.getBusinessLineCode();
        String environment = template.getEnvironmentCode();
        String fingerprint = template.getFingerprint();
        SignalFingerprintEntity dict = findDictionary(context, line, environment, template.getServiceName(), fingerprint);
        if (dict != null && SignalSupport.CATEGORY_NOISE.equals(dict.getCategory())) {
            if (count > 0) {
                dictionary.accumulate(dict.getId(), count, context.now, dict.getSeenDays(), toJson(days(dict, count, context.now)),
                        dict.getLastIncidentId() == null ? 0L : dict.getLastIncidentId(), context.now);
            }
            return null;
        }
        LocalDateTime observed = observedAt(representative, context.now);
        SignalIncidentEntity incident;
        if (open != null && SignalSupport.ACTIVE.equals(open.getStatus())) {
            String window = SignalSupport.mergeCounts(open.getWindowCounts(), minutes, SignalSupport::minuteOf, SignalSupport.MINUTE_COUNT_RETENTION);
            int peak = peak(open, SignalSupport.parseCounts(window));
            boolean latest = open.getLastObservedAt() == null || !observed.isBefore(open.getLastObservedAt());
            incidents.accumulate(open.getId(), count, context.now, observed, peak, window, latest ? representative.getId() : null,
                    latest ? SignalSupport.abbreviate(representative.getMessage(), 2000) : null, context.now);
            if (latest) {
                open.setLastObservedAt(observed);
                open.setRepresentativeSignalId(representative.getId());
                open.setRepresentativeMessage(SignalSupport.abbreviate(representative.getMessage(), 2000));
            }
            open.setSignalCount(open.getSignalCount() + count);
            open.setPeakPerMinute(peak);
            open.setWindowCounts(window);
            open.setLastSeenAt(context.now);
            incident = open;
        } else {
            // 没有未结束事件，或者上一个已停止：旧事件让出位置，新事件另建并关联它
            if (open != null) incidents.release(open.getId());
            incident = newLogIncident(context, template, representative, open, count, minutes, firstSeen);
        }
        if (dict == null) {
            dict = insertDictionary(context, template, count, incident);
        } else {
            Map<String, Long> days = days(dict, count, context.now);
            int seenDays = dict.getSeenDays() + (hasDay(dict, context.now) ? 0 : 1);
            dictionary.accumulate(dict.getId(), count, context.now, seenDays, toJson(days), incident.getId(), context.now);
            dict.setLastIncidentId(incident.getId());
        }
        boolean spike = evaluateActivity(context, incident);
        decide(context, incident, dict, spike, false);
        if (managed(incident) && !SignalSupport.REASON_NONE.equals(incident.getReason())
                && !SignalSupport.REASON_STEADY.equals(incident.getReason())) {
            decisions.signal(incident, "signal:" + incident.getId() + ":" + representative.getId(), false,
                    context.now.toInstant(java.time.ZoneOffset.UTC));
        }
        return incident;
    }

    private SignalIncidentEntity newLogIncident(Context context, SignalFingerprintEntity template, SignalRowEntity representative,
                                                SignalIncidentEntity previous, long count, Map<String, Long> minutes, LocalDateTime firstSeen) {
        SignalIncidentEntity incident = new SignalIncidentEntity();
        incident.setSignalType(SignalSupport.LOG);
        incident.setSourceCode(representative.getSourceType());
        incident.setFingerprint(template.getFingerprint());
        incident.setBusinessLineCode(template.getBusinessLineCode());
        incident.setEnvironmentCode(template.getEnvironmentCode());
        incident.setServiceName(template.getServiceName());
        incident.setStatus(SignalSupport.ACTIVE);
        incident.setReason(SignalSupport.REASON_NONE);
        incident.setActiveKey(0L);
        incident.setFirstSeenAt(firstSeen);
        incident.setLastObservedAt(observedAt(representative, context.now));
        incident.setLastSeenAt(context.now);
        incident.setSignalCount(count);
        int peak = 1;
        for (long value : minutes.values()) peak = (int) Math.max(peak, value);
        incident.setPeakPerMinute(peak);
        incident.setWindowCounts(SignalSupport.toJson(minutes));
        incident.setRepresentativeSignalId(representative.getId());
        incident.setRepresentativeMessage(SignalSupport.abbreviate(representative.getMessage(), 2000));
        incident.setExceptionClass(template.getExceptionClass());
        incident.setAppFrame(template.getAppFrame());
        incident.setLoggerName(template.getLoggerName());
        incident.setMessageTemplate(template.getMessageTemplate());
        // 前序事件：同范围同指纹最近的一个（调用方传来的 open 为空时，上一个是已让出位置的更早事件）
        if (previous == null) {
            List<SignalIncidentEntity> related = incidents.listRelated(template.getBusinessLineCode(), template.getEnvironmentCode(),
                    template.getFingerprint(), Long.MAX_VALUE, 1);
            previous = related.isEmpty() ? null : related.getFirst();
        }
        linkPrevious(incident, previous);
        incident.setPendingDispatch(false);
        incident.setDispatchCount(0);
        incident.setCreatedAt(context.now);
        incident.setUpdatedAt(context.now);
        incidents.insert(incident);
        context.created++;
        notifier.audit("SIGNAL_INCIDENT_CREATE", "SIGNAL_INCIDENT", String.valueOf(incident.getId()), Map.of(
                "fingerprint", template.getFingerprint(), "line", template.getBusinessLineCode(), "environment", template.getEnvironmentCode(),
                "service", template.getServiceName(), "previousIncidentId", previous == null ? "" : String.valueOf(previous.getId())));
        return incident;
    }

    private static void linkPrevious(SignalIncidentEntity incident, SignalIncidentEntity previous) {
        if (previous == null) return;
        incident.setPreviousIncidentId(previous.getId());
        if (SignalSupport.CATEGORY_NOISE.equals(previous.getDisposition()) || !SignalSupport.STOPPED.equals(previous.getStatus())) return;
        incident.setRecurrenceCount(previous.getRecurrenceCount() + 1);
        incident.setRecoveredThrough(previous.getRecoveredThrough());
    }

    /** 每轮即使没有新信号也检查激增回落，避免停留在已经过期的峰值。 */
    private void refreshSpikes(Context context) {
        for (Long id : incidents.spiking()) {
            if (context.activityChecked.contains(id)) continue;
            var event = incidents.lockById(id);
            if (event != null && SignalSupport.ACTIVE.equals(event.getStatus())) evaluateActivity(context, event);
        }
    }

    /** 只在跨过阈值时产生一次激增。低位计时被反弹打断，回落一直保持到下一次激增或停止。 */
    private boolean evaluateActivity(Context context, SignalIncidentEntity event) {
        context.activityChecked.add(event.getId());
        var params = context.params(event.getBusinessLineCode(), event.getEnvironmentCode());
        var counts = SignalSupport.parseCounts(event.getWindowCounts());
        var end = localNow().withSecond(0).withNano(0);
        long total = windowTotal(counts, end, params.spikeWindowMinutes());
        boolean spiking = SignalSupport.REASON_SPIKE.equals(event.getActivity());
        boolean entered = !spiking && total > params.spikeThreshold() && event.getSignalCount() > 1;
        if (entered) {
            event.setActivity(SignalSupport.REASON_SPIKE);
            event.setSpikeCount(event.getSpikeCount() + 1);
            event.setSpikedAt(context.now);
            event.setBelowSince(null);
        } else if (!spiking) {
            return false;
        } else if (total > params.spikeThreshold() / 2) {
            if (event.getBelowSince() == null) return false;
            event.setBelowSince(null);
        } else {
            // 即使跨过多次调度，也能用最近的分钟桶核验低位是否连续。中途超过半阈值就重新计时。
            var low = lowSince(counts, end, total, params, context.now, event);
            if (!context.now.isBefore(low.plusMinutes(5))) {
                event.setActivity("FALLING");
                event.setFellAt(context.now);
                event.setBelowSince(null);
            } else if (!low.equals(event.getBelowSince())) {
                event.setBelowSince(low);
            } else {
                return false;
            }
        }
        event.setUpdatedAt(context.now);
        incidents.updateActivity(event);
        if (entered || "FALLING".equals(event.getActivity())) {
            notifier.audit("SIGNAL_" + event.getActivity(), "SIGNAL_INCIDENT", event.getId().toString(),
                    Map.of("total", total, "threshold", params.spikeThreshold(), "windowMinutes", params.spikeWindowMinutes()));
        }
        return entered;
    }

    /** 分流判定：事件阶段与派发原因独立。复现不再等待安静期。 */
    private void decide(Context context, SignalIncidentEntity incident, SignalFingerprintEntity dict, boolean spike, boolean hardSignal) {
        String line = incident.getBusinessLineCode();
        String environment = incident.getEnvironmentCode();
        SignalModels.SignalParams params = context.params(line, environment);
        IterationTicketEntity ticket = tickets.findActivePatrol(line, environment, incident.getFingerprint());
        boolean recurrent = incident.getRecurrenceCount() > 0 && incident.getDispatchCount() == 0;
        boolean awaitingSpike = Boolean.TRUE.equals(incident.getPendingDispatch()) && SignalSupport.REASON_SPIKE.equals(incident.getReason());
        String reason;
        boolean dispatch = false;
        if (hardSignal) {
            reason = SignalSupport.REASON_HARD_SIGNAL;
            dispatch = true;
        } else if (spike || awaitingSpike) {
            reason = SignalSupport.REASON_SPIKE;
            dispatch = true;
        } else if (recurrent) {
            reason = SignalSupport.REASON_RECURRENT;
            dispatch = true;
        } else if (ticket != null) {
            reason = SignalSupport.REASON_KNOWN;
        } else if (isNew(dict, params, context.now)) {
            reason = SignalSupport.REASON_NEW;
            dispatch = true;
        } else if (isChronic(dict, params, context.now)) {
            reason = SignalSupport.REASON_STEADY;
        } else if (SignalSupport.CATEGORY_KNOWN_ISSUE.equals(dict.getCategory())) {
            reason = SignalSupport.REASON_KNOWN;
        } else {
            reason = SignalSupport.REASON_NONE;
        }
        boolean inBatch = incident.getCurrentBatchId() != null;
        if (!Objects.equals(reason, incident.getReason()) && !inBatch) {
            incidents.updateReason(incident.getId(), reason, context.now);
            incident.setReason(reason);
        }
        if (inBatch) {
            // 在未结束批次里的事件由批次收口决定去向
        } else if (SignalSupport.RESULT_UNVERIFIED.equals(incident.getVerificationResult())
                && (incident.getDispatchCount() >= defaults.maxDispatchPerIncident() || incident.getNextDispatchAt() != null)) {
            // 待核实即使已有工单也保留重派间隔。耗尽次数后保持人工待办。
        } else if (dispatch && context.dispatchable(line, environment)) {
            if (!Boolean.TRUE.equals(incident.getPendingDispatch())) {
                incidents.updatePending(incident.getId(), true, 1, hardSignal ? context.now : null, context.now);
                incident.setPendingDispatch(true);
                incident.setPendingSince(context.now);
            }
        } else if (Boolean.TRUE.equals(incident.getPendingDispatch())
                && (incident.getNextDispatchAt() == null || ticket != null)) {
            // 这轮判定不需要派人（慢性、已有工单、业务线没启用或没有可用的巡检员工）：撤掉待派标记。
            // 批次收口留下的重派等待带着重派时间，不在这里撤：核实过的未解决事件只要还在发生，每来一条新信号都会走到这里，
            // 撤了它就再也不会被派人；已有工单的除外，那种由工单跟踪
            incidents.updatePending(incident.getId(), false, 0, null, context.now);
            incident.setPendingDispatch(false);
            incident.setPendingSince(null);
        }
        if (ticket != null) linkTicket(context, incident, dict, ticket);
    }

    /** 新指纹：首次出现在窗口之内，而且这个指纹还没有被核实过（核实过就不再是新问题）。 */
    static boolean isNew(SignalFingerprintEntity dict, SignalModels.SignalParams params, LocalDateTime now) {
        if (dict.getFirstSeenAt() == null || dict.getFirstSeenAt().plusHours(params.newWindowHours()).isBefore(now)) return false;
        return dict.getVerifiedCount() == null || dict.getVerifiedCount() == 0;
    }

    /** 慢性错误：最近 chronicDays 天每天都出现，而且各天次数里最多的是最少的不超过 chronicStableRatio%。 */
    static boolean isChronic(Map<String, Long> dayCounts, int chronicDays, int stableRatio, LocalDate today) {
        long min = Long.MAX_VALUE;
        long max = 0;
        for (int offset = 1; offset <= chronicDays; offset++) {
            Long count = dayCounts.get(today.minusDays(offset).toString());
            if (count == null || count <= 0) return false;
            min = Math.min(min, count);
            max = Math.max(max, count);
        }
        return min > 0 && max * 100L <= min * stableRatio;
    }

    private boolean isChronic(SignalFingerprintEntity dict, SignalModels.SignalParams params, LocalDateTime now) {
        if (dict.getFirstSeenAt() == null || dict.getFirstSeenAt().plusDays(params.chronicDays()).isAfter(now)) return false;
        return isChronic(SignalSupport.parseCounts(dict.getRecentDayCounts()), params.chronicDays(), params.chronicStableRatio(), now.toLocalDate());
    }

    /** 已有未关闭工单：事件与字典都挂上工单，字典归为已知问题；只累加工单的发生次数，不派人。 */
    private void linkTicket(Context context, SignalIncidentEntity incident, SignalFingerprintEntity dict, IterationTicketEntity ticket) {
        if (!Objects.equals(incident.getRelatedTicketId(), ticket.getId())) {
            incidents.updateTicket(incident.getId(), ticket.getId(), context.now);
            incident.setRelatedTicketId(ticket.getId());
        }
        if (!SignalSupport.CATEGORY_KNOWN_ISSUE.equals(dict.getCategory()) || !Objects.equals(dict.getRelatedTicketId(), ticket.getId())) {
            dictionary.updateCategory(dict.getId(), SignalSupport.CATEGORY_KNOWN_ISSUE, dict.getHandlingNote(), ticket.getId(), context.now);
            dict.setCategory(SignalSupport.CATEGORY_KNOWN_ISSUE);
            dict.setRelatedTicketId(ticket.getId());
        }
        if (!managed(incident) && ticket.getAssessmentId() == null) tickets.bumpSignalOccurrence(ticket.getId(), context.now);
    }

    // ---- 状态类信号 ----

    private int ingestTransitions(Context context) {
        Long cursor = cursors.find(SignalSupport.CURSOR_TRANSITIONS);
        if (cursor == null) {
            try {
                cursors.insert(SignalSupport.CURSOR_TRANSITIONS, 0L, context.now);
            } catch (DuplicateKeyException ignored) {
                // 别的执行器已经建了水位
            }
            return 0;
        }
        Set<String> stateSources = sources.enabledStateCodes();
        // 已处理的翻转可能在下一次采集才得到确认。先消费它，再处理后续翻转，保留恢复后立即复现的顺序。
        for (var sample : transitions.awaitingConfirmation()) {
            if (transitions.markConfirmed(sample.getId(), context.now) != 1 || !stateSources.contains(sample.getMonitorType())) continue;
            var event = incidents.lockById(sample.getIncidentId());
            if (event != null && SignalSupport.ACTIVE.equals(event.getStatus())) confirmState(context, event, sample);
        }
        List<MonitorStatusTransitionEntity> batch = transitions.findUnprocessedAfter(cursor, 500);
        if (batch.isEmpty()) return 0;
        long lastId = cursor;
        for (MonitorStatusTransitionEntity transition : batch) {
            lastId = transition.getId();
            boolean processable = transition.getMonitorType() != null && stateSources.contains(transition.getMonitorType());
            SignalIncidentEntity incident = processable ? applyTransition(context, transition) : null;
            transitions.markProcessed(transition.getId(), context.now, incident == null ? null : incident.getId());
            if (transition.getConfirmedAt() != null && transitions.markConfirmed(transition.getId(), context.now) == 1
                    && incident != null && SignalSupport.ACTIVE.equals(incident.getStatus())) {
                confirmState(context, incident, transition);
            }
        }
        if (cursors.advance(SignalSupport.CURSOR_TRANSITIONS, cursor, lastId, context.now) != 1) {
            throw new IllegalStateException("翻转流水水位已被别的执行器推进，本轮放弃");
        }
        return batch.size();
    }

    private static final Set<String> NORMAL_STATES = Set.of("OK", "UP", "NORMAL", "HEALTHY", "SUCCESS");

    private void confirmState(Context context, SignalIncidentEntity event, MonitorStatusTransitionEntity sample) {
        if (STATE_ERROR.equals(sample.getToStatus())) {
            // 第二次仍异常，进入活跃，无须重复发送首次通报。
            incidents.accumulate(event.getId(), 1, context.now, sample.getConfirmedAt(), event.getPeakPerMinute(),
                    event.getWindowCounts(), null, null, context.now);
        } else if (NORMAL_STATES.contains(sample.getToStatus())) {
            normalSample(context, event, sample, sample.getConfirmedAt());
        }
    }

    private void normalSample(Context context, SignalIncidentEntity event, MonitorStatusTransitionEntity sample, LocalDateTime at) {
        if (event.getLastObservedAt() != null && !at.isAfter(event.getLastObservedAt())) return;
        if (incidents.recordNormal(event.getId(), at) != 1) return;
        if (event.getNormalCount() == 0) {
            event.setNormalCount(1);
        } else if (lifecycle.recovered(event, "同一监测对象连续两次检查正常", context.now, at)) {
            event.setStatus(SignalSupport.STOPPED);
            if (!managed(event) && event.getDirectNotifiedAt() != null) recover(context, event, sample);
        }
    }

    /** 翻转为 ERROR 时建事件，明确正常连续两次才能停止。缺测或检查失败打断计数。 */
    private SignalIncidentEntity applyTransition(Context context, MonitorStatusTransitionEntity transition) {
        String line = transition.getBusinessLineCode();
        String environment = transition.getEnvironmentCode() == null ? "" : transition.getEnvironmentCode();
        String fingerprint = SignalSupport.stateFingerprint(transition.getMonitorType(), transition.getObjectKey());
        SignalIncidentEntity open = incidents.lockOpen(line, environment, fingerprint);
        if (open != null && open.getRecoveredThrough() != null
                && !transition.getOccurredAt().isAfter(open.getRecoveredThrough())) return null;
        if (!STATE_ERROR.equals(transition.getToStatus())) {
            if (open == null || !SignalSupport.ACTIVE.equals(open.getStatus())) return null;
            if (NORMAL_STATES.contains(transition.getToStatus())) {
                normalSample(context, open, transition, transition.getOccurredAt());
            } else {
                incidents.normalCount(open.getId(), 0);
                return null;
            }
            return open;
        }
        SignalFingerprintEntity dict = dictionary.find(line, environment, transition.getObjectKey(), fingerprint);
        if (dict != null && SignalSupport.CATEGORY_NOISE.equals(dict.getCategory())) return null;
        SignalIncidentEntity incident;
        if (open != null && SignalSupport.ACTIVE.equals(open.getStatus())) {
            incidents.accumulate(open.getId(), 1, context.now, transition.getOccurredAt(), open.getPeakPerMinute(), open.getWindowCounts(), null,
                    SignalSupport.abbreviate(transition.getMessage(), 2000), context.now);
            incident = open;
            incident.setLastSeenAt(context.now);
            incident.setSignalCount(incident.getSignalCount() + 1);
        } else {
            if (open != null) incidents.release(open.getId());
            incident = newStateIncident(context, transition, fingerprint, open);
        }
        if (dict == null) {
            dict = newFingerprint(line, environment, transition.getObjectKey(), fingerprint, SignalSupport.STATE, null, false, null, context.now);
            dict = insertDictionary(context, dict, 1, incident);
        } else {
            Map<String, Long> days = days(dict, 1, context.now);
            dictionary.accumulate(dict.getId(), 1, context.now, dict.getSeenDays(), toJson(days), incident.getId(), context.now);
        }
        boolean hard = context.params(line, environment).hardSignalTypes().contains(transition.getMonitorType());
        decide(context, incident, dict, false, hard);
        if (managed(incident)) {
            var policy = context.resolved(line, environment);
            decisions.signal(incident, "transition:" + transition.getId(), hard && policy != null && policy.directNotifyEnabled(),
                    context.now.toInstant(java.time.ZoneOffset.UTC));
        } else if (hard && incident.getDirectNotifiedAt() == null && context.resolved(line, environment) != null) {
            directNotify(context, incident, transition);
        }
        return incident;
    }

    private SignalIncidentEntity newStateIncident(Context context, MonitorStatusTransitionEntity transition, String fingerprint,
                                                  SignalIncidentEntity previous) {
        SignalIncidentEntity incident = new SignalIncidentEntity();
        incident.setSignalType(SignalSupport.STATE);
        incident.setSourceCode(transition.getMonitorType());
        incident.setMonitorType(transition.getMonitorType());
        incident.setObjectKey(transition.getObjectKey());
        incident.setFingerprint(fingerprint);
        incident.setBusinessLineCode(transition.getBusinessLineCode());
        incident.setEnvironmentCode(transition.getEnvironmentCode() == null ? "" : transition.getEnvironmentCode());
        incident.setServiceName(transition.getObjectKey());
        incident.setStatus(SignalSupport.ACTIVE);
        incident.setReason(SignalSupport.REASON_NONE);
        incident.setActiveKey(0L);
        incident.setLastObservedAt(transition.getOccurredAt());
        LocalDateTime received = transition.getCreatedAt();
        incident.setFirstSeenAt(received == null || received.isAfter(context.now) ? context.now : received);
        incident.setLastSeenAt(context.now);
        incident.setSignalCount(1L);
        incident.setPeakPerMinute(1);
        incident.setWindowCounts(SignalSupport.toJson(Map.of(SignalSupport.minuteKey(localNow()), 1L)));
        incident.setRepresentativeMessage(SignalSupport.abbreviate(transition.getMessage(), 2000));
        if (previous == null) {
            List<SignalIncidentEntity> related = incidents.listRelated(incident.getBusinessLineCode(), incident.getEnvironmentCode(),
                    fingerprint, Long.MAX_VALUE, 1);
            previous = related.isEmpty() ? null : related.getFirst();
        }
        linkPrevious(incident, previous);
        incident.setPendingDispatch(false);
        incident.setDispatchCount(0);
        incident.setCreatedAt(context.now);
        incident.setUpdatedAt(context.now);
        incidents.insert(incident);
        context.created++;
        notifier.audit("SIGNAL_INCIDENT_CREATE", "SIGNAL_INCIDENT", String.valueOf(incident.getId()), Map.of("fingerprint", fingerprint,
                "line", incident.getBusinessLineCode(), "environment", incident.getEnvironmentCode(), "signalType", SignalSupport.STATE,
                "monitorType", transition.getMonitorType(), "objectKey", transition.getObjectKey(),
                "previousIncidentId", previous == null ? "" : String.valueOf(previous.getId())));
        return incident;
    }

    /** 硬信号直通：立即通报值班人，同时进入攒批查根因。直通开关按业务线配置。 */
    private void directNotify(Context context, SignalIncidentEntity incident, MonitorStatusTransitionEntity transition) {
        if (!context.resolved(incident.getBusinessLineCode(), incident.getEnvironmentCode()).directNotifyEnabled()) return;
        String title = "[巡检通报][待核实]【" + NOTICE_SEVERITY + "】" + incident.getMonitorType() + " 状态翻转为 ERROR";
        String content = "监测对象：" + incident.getObjectKey() + "\n业务线：" + businessLineNames.label(incident.getBusinessLineCode())
                + "  环境：" + incident.getEnvironmentCode() + "\n翻转时间：" + transition.getOccurredAt() + "（UTC）\n"
                + "上一次状态：" + (transition.getFromStatus() == null ? "无" : transition.getFromStatus()) + "\n"
                + "监测信息：" + Objects.requireNonNullElse(SignalSupport.blankToNull(transition.getMessage()), "无")
                + "\n请核实影响范围及根因。";
        PatrolAlertRouting.Result result = notifier.notice(title, content, incident.getBusinessLineCode(), incident.getEnvironmentCode(),
                NOTICE_SEVERITY, "INCIDENT:" + incident.getId() + ":HARD");
        if (result.sent()) incidents.markDirectNotified(incident.getId(), context.now);
        notifier.audit("SIGNAL_HARD_NOTIFY", "SIGNAL_INCIDENT", String.valueOf(incident.getId()), Map.of("monitorType", incident.getMonitorType(),
                "objectKey", incident.getObjectKey(), "sent", result.sent(), "inboxRecipients", result.inboxRecipients(), "wecom", result.wecom()));
    }

    private void recover(Context context, SignalIncidentEntity incident, MonitorStatusTransitionEntity transition) {
        if (context.resolved(incident.getBusinessLineCode(), incident.getEnvironmentCode()) == null
                || !context.resolved(incident.getBusinessLineCode(), incident.getEnvironmentCode()).directNotifyEnabled()) return;
        String title = "[监测状态]【" + NOTICE_SEVERITY + "】" + incident.getMonitorType() + " 状态恢复正常";
        String content = "监测对象：" + incident.getObjectKey() + "\n业务线：" + businessLineNames.label(incident.getBusinessLineCode())
                + "  环境：" + incident.getEnvironmentCode() + "\n当前状态：" + transition.getToStatus()
                + "\n翻转时间：" + transition.getOccurredAt() + "（UTC）\n连续两次检查正常，事件已停止。";
        PatrolAlertRouting.Result result = notifier.notice(title, content, incident.getBusinessLineCode(), incident.getEnvironmentCode(),
                NOTICE_SEVERITY, "INCIDENT:" + incident.getId() + ":RECOVERED");
        notifier.audit("SIGNAL_RECOVER_NOTIFY", "SIGNAL_INCIDENT", String.valueOf(incident.getId()), Map.of("monitorType", incident.getMonitorType(),
                "objectKey", incident.getObjectKey(), "sent", result.sent(), "inboxRecipients", result.inboxRecipients(), "wecom", result.wecom()));
    }

    // ---- 事件停止与基数监控 ----

    /**
     * 连续一段时间没有新信号的活跃事件转为已停止：有信号配置的范围按配置里的停止时间（配置行可以是全部业务线或全部环境，
     * 按 SignalConfigService 展开到具体范围），其余范围按全局默认。回来的问题（见 {@link SignalSupport#cameBack}）
     * 至少按「复发停止时间」算，不再切成一段一段。
     */
    private void stopStale(LocalDateTime now) {
        Map<String, SignalConfigService.Resolved> configured = configs.resolveConfigured();
        int earliest = configured.values().stream().mapToInt(resolved -> resolved.params().stopMinutes()).min().orElse(defaults.stopMinutes());
        for (SignalIncidentEntity incident : incidents.listStale(now.minusMinutes(Math.min(earliest, defaults.stopMinutes())))) {
            SignalConfigService.Resolved resolved = configured.get(SignalConfigService.keyOf(incident.getBusinessLineCode(),
                    incident.getEnvironmentCode()));
            int minutes = quietMinutes(incident, resolved == null ? defaults.stopMinutes() : resolved.params().stopMinutes());
            incidents.stopIfQuiet(incident.getId(), now.minusMinutes(minutes), now);
        }
    }

    /** 事件安静多久算停止：回来的问题至少按「复发停止时间」算，其余按这个范围的停止时间。 */
    private int quietMinutes(SignalIncidentEntity incident, int stopMinutes) {
        SignalIncidentEntity previous = incident.getPreviousIncidentId() == null ? null : incidents.findById(incident.getPreviousIncidentId());
        return SignalSupport.cameBack(incident, previous, defaults.recurringStopMinutes())
                ? Math.max(stopMinutes, defaults.recurringStopMinutes()) : stopMinutes;
    }

    /** 10 分钟内新出现的指纹数超过上限的服务；每个服务每小时只提示一次。 */
    private Set<String> explodingServices(Context context) {
        if (context.explodingServices != null) return context.explodingServices;
        Set<String> exploding = dictionary.highCardinalityServices(context.now.minusMinutes(defaults.spikeWindowMinutes()), defaults.cardinalityLimit())
                .stream().map(SignalFingerprintMapper.ServiceCardinality::serviceName).collect(Collectors.toSet());
        for (String service : exploding) {
            if (notifier.platformOwner("[巡检]指纹基数超限：" + service,
                    "服务 " + service + " 在最近 " + defaults.spikeWindowMinutes() + " 分钟内新出现了超过 " + defaults.cardinalityLimit()
                            + " 个指纹，说明对它的日志格式替换不够。新指纹已降级为只按异常与应用帧归并，请在「归并特例」里为它追加替换规则。",
                    "SIGNAL_CARDINALITY:" + service + ":" + context.now.format(HOUR))) {
                notifier.audit("SIGNAL_DEGRADED", "SIGNAL_SERVICE", service,
                        Map.of("limit", defaults.cardinalityLimit(), "windowMinutes", defaults.spikeWindowMinutes()));
            }
        }
        context.explodingServices = exploding;
        return exploding;
    }

    // ---- 小工具 ----

    private boolean known(Context context, String line, String environment, String service, String fingerprint) {
        String key = dictionaryKey(line, environment, service, fingerprint);
        if (context.dictionaryCache.containsKey(key)) return true;
        if (context.unknownFingerprints.contains(key)) return false;
        boolean found = dictionary.find(line, environment, service, fingerprint) != null;
        if (!found) context.unknownFingerprints.add(key);
        return found;
    }

    private SignalFingerprintEntity findDictionary(Context context, String line, String environment, String service, String fingerprint) {
        String key = dictionaryKey(line, environment, service, fingerprint);
        if (context.dictionaryCache.containsKey(key)) return context.dictionaryCache.get(key);
        SignalFingerprintEntity entity = dictionary.find(line, environment, service, fingerprint);
        if (entity != null) context.dictionaryCache.put(key, entity);
        return entity;
    }

    private SignalFingerprintEntity insertDictionary(Context context, SignalFingerprintEntity template, long count, SignalIncidentEntity incident) {
        template.setFirstSeenAt(context.now);
        template.setLastSeenAt(context.now);
        template.setTotalCount(count);
        template.setSeenDays(1);
        template.setRecentDayCounts(SignalSupport.toJson(Map.of(SignalSupport.dayKey(context.now), count)));
        template.setLastIncidentId(incident == null ? null : incident.getId());
        template.setCreatedAt(context.now);
        template.setUpdatedAt(context.now);
        dictionary.insert(template);
        context.dictionaryCache.put(dictionaryKey(template.getBusinessLineCode(), template.getEnvironmentCode(), template.getServiceName(),
                template.getFingerprint()), template);
        return template;
    }

    private static SignalFingerprintEntity newFingerprint(String line, String environment, String service, String fingerprint, String signalType,
                                                          Parts parts, boolean degraded, SignalRowEntity row, LocalDateTime now) {
        SignalFingerprintEntity entity = new SignalFingerprintEntity();
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        entity.setServiceName(service);
        entity.setFingerprint(fingerprint);
        entity.setSignalType(signalType);
        entity.setCategory(SignalSupport.CATEGORY_UNKNOWN);
        entity.setDegraded(degraded);
        if (parts != null) {
            // 三个字段按列宽截断：一个超长的值写不进列就会让整轮归并回滚，所有业务线的信号一起停住
            entity.setExceptionClass(SignalSupport.abbreviate(parts.fromStack() ? parts.rootCause() : null, 255));
            entity.setAppFrame(SignalSupport.abbreviate(parts.appFrame(), 500));
            // 按任务归并的来源把任务写在 logger 位，字典与事件都带着它，页面与核实任务上看得出是哪个任务（REQ-c7c6b289）
            entity.setLoggerName(SignalSupport.abbreviate(parts.subject() != null ? parts.subject() : parts.logger(), 255));
            entity.setMessageTemplate(degraded ? null : parts.messageTemplate());
        }
        entity.setRepresentativeMessage(row == null || row.getMessage() == null ? null : SignalSupport.abbreviate(row.getMessage(), 2000));
        entity.setTotalCount(1L);
        entity.setSeenDays(1);
        entity.setVerifiedCount(0);
        entity.setFirstSeenAt(now);
        entity.setLastSeenAt(now);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    private static String dictionaryKey(String line, String environment, String service, String fingerprint) {
        return line + "\u0001" + environment + "\u0001" + service + "\u0001" + fingerprint;
    }

    /** 这批信号按入库时间（库端本地时间）分到每分钟。 */
    private static Map<String, Long> minuteCounts(List<SignalRowEntity> group) {
        Map<String, Long> counts = new LinkedHashMap<>();
        LocalDateTime fallback = LocalDateTime.now();
        for (SignalRowEntity row : group) {
            counts.merge(SignalSupport.minuteKey(row.getCreatedAt() == null ? fallback : row.getCreatedAt()), 1L, Long::sum);
        }
        return counts;
    }

    private static int peak(SignalIncidentEntity incident, Map<String, Long> additions) {
        int peak = Math.max(incident.getPeakPerMinute() == null ? 1 : incident.getPeakPerMinute(), 1);
        for (long value : additions.values()) peak = (int) Math.max(peak, value);
        return peak;
    }

    /** 激增窗口内的次数：事件的每分钟计数表已经并入本轮新增，这里只统计窗口之内。 */
    private static long windowTotal(Map<String, Long> counts, LocalDateTime end, int window) {
        LocalDateTime cutoff = end.minusMinutes(window);
        long total = 0;
        for (Map.Entry<String, Long> entry : counts.entrySet()) {
            LocalDateTime minute = SignalSupport.minuteOf(entry.getKey());
            if (minute != null && minute.isAfter(cutoff) && !minute.isAfter(end)) total += entry.getValue();
        }
        return total;
    }

    private static LocalDateTime lowSince(Map<String, Long> counts, LocalDateTime end, long total,
                                          SignalModels.SignalParams params, LocalDateTime now, SignalIncidentEntity event) {
        if (params.spikeWindowMinutes() > SignalSupport.MINUTE_COUNT_RETENTION - 5) {
            return event.getBelowSince() == null ? now : event.getBelowSince();
        }
        LocalDateTime start = now.withSecond(0).withNano(0);
        for (int i = 0; i < 5; i++) {
            var boundary = end.minusMinutes(i);
            total -= counts.getOrDefault(SignalSupport.minuteKey(boundary), 0L);
            total += counts.getOrDefault(SignalSupport.minuteKey(boundary.minusMinutes(params.spikeWindowMinutes())), 0L);
            if (total > params.spikeThreshold() / 2) break;
            start = start.minusMinutes(1);
        }
        return event.getSpikedAt() != null && start.isBefore(event.getSpikedAt()) ? event.getSpikedAt() : start;
    }

    /** 每日次数：并入本轮的计数，保留最近几天。 */
    private Map<String, Long> days(SignalFingerprintEntity dict, long count, LocalDateTime now) {
        Map<String, Long> days = SignalSupport.parseCounts(dict.getRecentDayCounts());
        days.merge(SignalSupport.dayKey(now), count, Long::sum);
        LocalDate cutoff = now.toLocalDate().minusDays(SignalSupport.DAY_COUNT_RETENTION);
        days.keySet().removeIf(day -> LocalDate.parse(day).isBefore(cutoff));
        return days;
    }

    private static boolean hasDay(SignalFingerprintEntity dict, LocalDateTime now) {
        return SignalSupport.parseCounts(dict.getRecentDayCounts()).containsKey(SignalSupport.dayKey(now));
    }

    private static String toJson(Map<String, Long> counts) {
        return SignalSupport.toJson(counts);
    }

    static MergeRule toMergeRule(SignalMergeRuleEntity entity, ObjectMapper json) {
        List<String[]> replacements = new ArrayList<>();
        if (entity.getExtraReplacements() != null && !entity.getExtraReplacements().isBlank()) {
            try {
                replacements = List.of(json.readValue(entity.getExtraReplacements(), String[][].class));
            } catch (Exception ex) {
                log.warn("Merge rule {} has invalid extraReplacements, ignored. reason={}", entity.getId(), ex.getMessage());
            }
        }
        return new MergeRule(entity.getMatchType(), entity.getMatchValue(), replacements, entity.getFixedTemplate());
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /** 库端本地时间：信号行的 created_at 是采集时的本地时间，窗口统计与它同口径。 */
    private LocalDateTime localNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault());
    }
}
