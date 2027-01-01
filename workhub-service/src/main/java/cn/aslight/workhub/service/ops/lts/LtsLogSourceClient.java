package cn.aslight.workhub.service.ops.lts;

import cn.aslight.workhub.model.ops.BusinessLogQueryEvidence.Activity;
import cn.aslight.workhub.model.ops.ElkSystemAlertLog;
import cn.aslight.workhub.model.ops.SystemAlertLogSourceType;
import cn.aslight.workhub.model.ops.SystemAlertScopeEntity;
import cn.aslight.workhub.service.ops.LogQueryReceipt;
import cn.aslight.workhub.service.ops.LogSearchPort;
import cn.aslight.workhub.service.ops.SystemAlertLogSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 华为云 LTS 的日志来源（REQ-ac608c0d）。通过「查询日志」接口读取，同时满足采集（{@link SystemAlertLogSource}）
 * 和检索（{@link LogSearchPort}）两类调用。
 *
 * <p>LTS 与 ES 的三点不同决定了这里的做法：一次请求只能查一个日志流，过滤条件是一个字段一个值，
 * 所以请求按「日志流 × 服务 × 级别」拆开再合并；翻页没有快照，靠上一页最后一条的序列号往回读；
 * 没有分组统计，条数靠逐个条件去数。
 */
@Component
public class LtsLogSourceClient implements SystemAlertLogSource, LogSearchPort {

    private static final Logger log = LoggerFactory.getLogger(LtsLogSourceClient.class);

    private static final Pattern TARGET_PATTERN = Pattern.compile("([A-Za-z0-9-]{1,64})/([A-Za-z0-9-]{1,64})");
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final String CONTENT_TYPE = "application/json;charset=utf8";
    private static final String QUERY_PATH = "/v2/%s/groups/%s/streams/%s/content/query";
    /** 检索一次调用允许的最大请求数（每个「日志流 × 服务 × 级别」一个请求）。 */
    static final int MAX_SEARCH_REQUESTS = 200;
    /** 聚类视图逐格精确计数的预算：超过就不给总数，按样本计数。 */
    static final int MAX_COUNT_CELLS = 64;
    /** 服务活动回执逐服务请求的上限，与 ES 路径一致。 */
    private static final int MAX_ACTIVITY_SERVICES = 100;
    private static final int MAX_SERVICE_BUCKETS = 50;
    static final String ISSUE_COUNT_MISMATCH = "COUNT_MISMATCH";
    static final String ISSUE_FILTER_MISMATCH = "FILTER_MISMATCH";
    static final String ISSUE_PAGING_STALLED = "PAGING_STALLED";
    static final String ISSUE_COUNT_CHECK_FAILED = "COUNT_CHECK_FAILED";
    static final String ISSUE_ACTIVITY_FAILED = "SERVICE_ACTIVITY_QUERY_FAILED";
    static final String ISSUE_ACTIVITY_LIMIT = "SERVICE_ACTIVITY_LIMIT_EXCEEDED";

    private final LtsAlertRuntimeConfigService configService;
    private final ObjectMapper objectMapper;
    private final HttpClient fixedHttpClient;
    private final Map<Integer, HttpClient> httpClients = new ConcurrentHashMap<>();
    private final LtsLogContentParser parser;

    @Autowired
    public LtsLogSourceClient(LtsAlertRuntimeConfigService configService) {
        this(configService, new ObjectMapper());
    }

    LtsLogSourceClient(LtsAlertRuntimeConfigService configService, ObjectMapper objectMapper) {
        this(configService, objectMapper, null);
    }

    LtsLogSourceClient(LtsAlertRuntimeConfigService configService, ObjectMapper objectMapper, HttpClient httpClient) {
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.fixedHttpClient = httpClient;
        this.parser = new LtsLogContentParser(objectMapper);
    }

    // ---------------------------------------------------------------- 采集

    @Override
    public String sourceType() {
        return SystemAlertLogSourceType.LTS.name();
    }

    @Override
    public Runtime runtime(SystemAlertScopeEntity scope) {
        LtsAlertRuntimeConfig config = configService.current();
        validateConfiguration(config);
        return new Runtime(config.enabled(), config.lookbackMinutes(), config.requestTimeoutSeconds(), targetBinding(config));
    }

    @Override
    public SyncResult readErrors(String indexPattern, List<String> serviceNames, String environmentCode, Instant fromInclusive,
                                 java.util.function.Consumer<ElkSystemAlertLog> consumer) {
        throw new IllegalStateException("LTS来源只支持分页读取");
    }

    /**
     * 一次调用只推进一个读取序列的一页（Design 3.6）。读取序列是「日志流」或「日志流 × 服务」，全部序列读完才算窗口读完。
     * 窗口读完时做条数核对和服务活动回执，对不上、查不到的都写进回执的问题标记，由存储层计成证据缺项。
     */
    @Override
    public ErrorPage readErrorPage(String targetExpression, List<String> services, String environment, Instant from, Instant to,
                                   Position position) {
        LtsAlertRuntimeConfig config = usable();
        if (from == null || to == null || !from.isBefore(to)) throw new IllegalArgumentException("采集区间无效");
        String binding = targetBinding(config);
        if (position != null && !binding.equals(position.targetHash()))
            throw new RestartRequired("LTS目标已变化，重新扫描原区间");
        List<Target> targets = parseTargets(targetExpression);
        List<String> selected = services == null ? List.of() : services;
        List<Sequence> expected = initialSequences(targets, selected);
        List<Sequence> sequences = position == null ? expected : readCursor(position.cursorJson());
        requireSameSequences(sequences, expected);
        int index = -1;
        for (int i = 0; i < sequences.size(); i++) {
            if (!sequences.get(i).done()) {
                index = i;
                break;
            }
        }
        if (index < 0) throw new IllegalStateException("LTS续读位置已读完");
        Sequence current = sequences.get(index);
        Target target = parseTarget(current.target());
        Instant startedAt = Instant.now();
        Set<String> issues = new LinkedHashSet<>();
        int limit = Math.min(config.pageSize(), config.maxEventsPerRun());
        Page page = query(config, target, labels(config, current.service(), config.errorLevel()), null, null, null,
                from, to, current.lineNum() == null ? "init" : "backwards", current.lineNum(), limit, false);
        List<JsonNode> rows = new ArrayList<>(page.logs());
        // 完成与否按 LTS 实际返回的条数判断，要在去掉重复的那一条之前算。
        boolean sequenceComplete = page.logs().size() < limit;
        // 区间含首尾：带着游标往回翻时，游标所在的那条可能被再返回一次，去掉它，存储层靠唯一键兜底。
        if (current.lineNum() != null && !rows.isEmpty() && current.lineNum().equals(lineNumOf(rows.getFirst()))) {
            rows.removeFirst();
        }
        List<ElkSystemAlertLog> events = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        boolean truncated = false;
        // 全部服务模式下没有服务清单，窗口里出现过哪些服务只能从读到的行里攒（随游标累计，Design 3.8）。
        Map<String, ServiceStat> discovered = new LinkedHashMap<>();
        for (JsonNode row : rows) {
            LtsLogContentParser.Parsed parsed = parser.parse(config, target.streamId(), row);
            if (!seen.add(parsed.event().sourceEventId())) throw new IllegalStateException("LTS分页返回重复日志");
            Instant at = parsed.event().occurredAt();
            if (at.isBefore(from.minusMillis(BOUNDARY_TOLERANCE_MS)) || at.isAfter(to.plusMillis(BOUNDARY_TOLERANCE_MS)))
                throw new IllegalStateException("LTS返回日志超出采集区间");
            // labels 过滤没有生效时不能把范围外的日志交给存储层（存储层会整页拒绝），记成证据缺项。
            if (!matches(parsed.event(), current.service(), config.errorLevel())) {
                issues.add(ISSUE_FILTER_MISMATCH);
                continue;
            }
            events.add(parsed.event());
            truncated |= parsed.truncated();
            String service = parsed.event().serviceName();
            if (current.service() == null && service != null && !service.isBlank()) {
                discovered.merge(service, new ServiceStat(1, at.toEpochMilli(), parsed.event().sourceEventId()), ServiceStat::plus);
            }
        }
        String oldest = rows.isEmpty() ? current.lineNum() : lineNumOf(rows.getLast());
        if (!sequenceComplete && oldest.equals(current.lineNum())) {
            // 游标没有前进：再翻也是同一批，停下并记成证据缺项，不做无效请求。
            sequenceComplete = true;
            issues.add(ISSUE_PAGING_STALLED);
        }
        Map<String, ServiceStat> servicesSeen = new LinkedHashMap<>(current.services() == null ? Map.of() : current.services());
        discovered.forEach((name, stat) -> servicesSeen.merge(name, stat, ServiceStat::plus));
        // 不用 Map.copyOf：它返回的 Map 遍历顺序每次启动都不一样，回执里服务活动的先后会跟着变。这里保持读到的先后顺序。
        sequences.set(index, new Sequence(current.target(), current.service(), oldest, current.read() + rows.size(), sequenceComplete,
                Collections.unmodifiableMap(new LinkedHashMap<>(servicesSeen))));
        boolean complete = sequences.stream().allMatch(Sequence::done);
        List<Activity> activities = List.of();
        if (complete) {
            if (config.reconcileCount()) {
                try {
                    issues.addAll(reconcile(config, sequences, from, to));
                } catch (RuntimeException ex) {
                    // 只记异常类型和已经去掉密钥的说明，原因要能从日志里查到，否则回执里只剩一个标记。
                    log.warn("LTS条数核对没有做成，原因={}", ex.toString());
                    issues.add(ISSUE_COUNT_CHECK_FAILED);
                }
            }
            try {
                // 指定服务模式逐个服务去数（口径同 ES：全部级别的条数）；全部服务模式直接用读到的行攒出来的活动。
                activities = selected.isEmpty() ? activitiesFromRead(sequences) : activity(config, targets, selected, from, to, issues);
            } catch (RuntimeException ex) {
                log.warn("LTS服务活动查询没有做成，原因={}", ex.toString());
                issues.add(ISSUE_ACTIVITY_FAILED);
            }
        }
        Position next = complete ? null : new Position(writeCursor(sequences), binding);
        String issue = issues.isEmpty() ? null : String.join(";", issues);
        return new ErrorPage(List.copyOf(events), next, complete, truncated,
                new LogQueryReceipt(binding, startedAt, Instant.now(), windowHash(from, to, binding), activities, issue));
    }

    /** 来源绑定：去掉 AK、SK 之后的配置摘要。密钥换了不会让旧回执核对失败。 */
    String targetBinding(LtsAlertRuntimeConfig config) {
        return sha256(write(config.withoutSecrets()));
    }

    /** 窗口摘要：说明这一页绑定的是哪个区间和哪套读取目标。它不是数据快照，LTS 没有快照（Design 3.7）。 */
    private static String windowHash(Instant from, Instant to, String binding) {
        return sha256("lts-window|" + from + "|" + to + "|" + binding);
    }

    /** 窗口读完后的条数核对：每个序列问 LTS 这个区间一共多少条，与游标里累计的已读条数比较。 */
    private List<String> reconcile(LtsAlertRuntimeConfig config, List<Sequence> sequences, Instant from, Instant to) {
        return run(config, sequences, sequence -> {
            long total = query(config, parseTarget(sequence.target()), labels(config, sequence.service(), config.errorLevel()),
                    null, null, null, from, to, "init", null, 1, true).count();
            if (total == sequence.read()) return null;
            return ISSUE_COUNT_MISMATCH + " " + sequence.target() + (sequence.service() == null ? "" : "(" + sequence.service() + ")")
                    + " 应读" + total + " 实读" + sequence.read();
        }).stream().filter(Objects::nonNull).toList();
    }

    /**
     * 指定服务模式的服务活动回执：每个服务在窗口内的日志条数（全部级别）和最新一条，口径同 ES。
     * 全部服务模式不走这里，见 {@link #activitiesFromRead}。
     */
    private List<Activity> activity(LtsAlertRuntimeConfig config, List<Target> targets, List<String> services, Instant from,
                                    Instant to, Set<String> issues) {
        if (services.isEmpty()) {
            issues.add(ISSUE_ACTIVITY_FAILED);
            return List.of();
        }
        if (services.size() > MAX_ACTIVITY_SERVICES) {
            issues.add(ISSUE_ACTIVITY_LIMIT);
            return List.of();
        }
        List<Cell> serviceCells = new ArrayList<>();
        for (String service : services) {
            for (Target target : targets) serviceCells.add(new Cell(target, service, null));
        }
        List<Observed> observed = run(config, serviceCells, cell -> {
            Page page = query(config, cell.target(), labels(config, cell.service(), null), null, null, null, from, to, "init", null, 1, true);
            JsonNode first = page.logs().isEmpty() ? null : page.logs().getFirst();
            if (first == null) return new Observed(cell.service(), page.count(), null, null);
            String lineNum = lineNumOf(first);
            Instant latestAt = LtsLogContentParser.eventTime(lineNum);
            if (latestAt.isBefore(from) || latestAt.isAfter(to)) throw new IllegalStateException("LTS活动时间超出查询区间");
            return new Observed(cell.service(), page.count(), latestAt,
                    LtsLogContentParser.sourceEventId(cell.target().streamId(), lineNum));
        });
        List<Activity> activities = new ArrayList<>();
        for (String service : services) {
            List<Observed> items = observed.stream().filter(item -> item.service().equals(service)).toList();
            long count = items.stream().mapToLong(Observed::count).sum();
            Instant latestAt = null;
            String latestEventId = null;
            for (Observed item : items) {
                if (item.latestAt() != null && (latestAt == null || item.latestAt().isAfter(latestAt))) {
                    latestAt = item.latestAt();
                    latestEventId = item.latestEventId();
                }
            }
            activities.add(new Activity(service, count, latestAt, latestEventId));
        }
        return List.copyOf(activities);
    }

    /**
     * 全部服务模式的服务活动：窗口里每个服务读到了多少条错误日志、最新一条是哪条。LTS 没有分组统计，列不出
     * 「只打了普通日志、没出错」的服务，所以这里的条数是错误日志的条数，不是 ES 那种全部级别的条数。
     */
    private static List<Activity> activitiesFromRead(List<Sequence> sequences) {
        Map<String, ServiceStat> totals = new LinkedHashMap<>();
        for (Sequence sequence : sequences) {
            if (sequence.services() == null) continue;
            sequence.services().forEach((name, stat) -> totals.merge(name, stat, ServiceStat::plus));
        }
        return totals.entrySet().stream()
                .map(entry -> new Activity(entry.getKey(), entry.getValue().count(),
                        Instant.ofEpochMilli(entry.getValue().latestEpochMilli()), entry.getValue().latestEventId()))
                .toList();
    }

    // ---------------------------------------------------------------- 检索

    @Override
    public SearchResult searchLogs(String targetExpression, List<String> serviceNames, String environmentCode,
                                   List<String> levels, Instant from, Instant to, String phrase, String traceId,
                                   String requestId, int limit) {
        LtsAlertRuntimeConfig config = usable();
        List<Target> targets = parseTargets(targetExpression);
        requireField(config.traceIdField(), traceId, "Trace ID");
        requireField(config.requestIdField(), requestId, "请求ID");
        List<String> services = serviceNames == null ? List.of() : serviceNames;
        Instant startedAt = Instant.now();
        List<Cell> cells = cells(targets, services, levels);
        requireWithin(cells.size(), MAX_SEARCH_REQUESTS);
        // 各格并行取数时会从多个线程写问题标记，集合要线程安全。
        Set<String> issues = Collections.synchronizedSet(new LinkedHashSet<>());
        List<ElkSystemAlertLog> merged = merge(run(config, cells,
                cell -> fetch(config, cell, from, to, phrase, traceId, requestId, null, limit + 1, issues).events()));
        boolean truncated = merged.size() > limit;
        List<Activity> activities = List.of();
        if (!services.isEmpty() && services.size() <= MAX_ACTIVITY_SERVICES) {
            try {
                activities = activity(config, targets, services, from, to, issues);
            } catch (RuntimeException ex) {
                log.warn("LTS服务活动查询没有做成，原因={}", ex.toString());
                issues.add(ISSUE_ACTIVITY_FAILED);
            }
        }
        String binding = targetBinding(config);
        return new SearchResult(truncated ? List.copyOf(merged.subList(0, limit)) : merged, truncated,
                new LogQueryReceipt(binding, startedAt, Instant.now(), windowHash(from, to, binding), activities,
                        issues.isEmpty() ? null : String.join(";", issues)));
    }

    @Override
    public CountSummary countLogs(String targetExpression, List<String> serviceNames, String environmentCode,
                                  List<String> levels, Instant from, Instant to, String phrase, String traceId,
                                  String requestId, String errorType) throws CountUnavailableException {
        LtsAlertRuntimeConfig config = usable();
        List<Target> targets = parseTargets(targetExpression);
        requireField(config.traceIdField(), traceId, "Trace ID");
        requireField(config.requestIdField(), requestId, "请求ID");
        requireField(config.errorTypeField(), errorType, "异常类型");
        List<String> services = serviceNames == null ? List.of() : serviceNames;
        List<Cell> cells = cells(targets, services, levels);
        // 「全部服务」模式没有服务清单，逐格计数分不出每个服务多少条；格数超过预算时请求太多。两种情况都不给精确总数。
        if (services.isEmpty() || cells.size() > MAX_COUNT_CELLS) {
            throw new CountUnavailableException("LTS 范围的服务或级别较多，未做精确计数", null);
        }
        try {
            List<Counted> counted = run(config, cells, cell -> new Counted(cell,
                    search(config, cell.target(), labels(config, cell.service(), cell.level()), phrase, traceId, requestId, errorType,
                            from, to, 1, true).count()));
            Map<ServiceLevel, Long> byServiceLevel = new LinkedHashMap<>();
            long total = 0;
            for (Counted item : counted) {
                total += item.count();
                byServiceLevel.merge(new ServiceLevel(item.cell().service(), item.cell().level()), item.count(), Long::sum);
            }
            List<ServiceLevelCount> byService = byServiceLevel.entrySet().stream()
                    .map(entry -> new ServiceLevelCount(entry.getKey().service(), entry.getKey().level(), entry.getValue()))
                    .toList();
            return new CountSummary(total, byService, services.size() > MAX_SERVICE_BUCKETS);
        } catch (CountUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new CountUnavailableException("LTS日志条数统计失败：" + ex.getMessage(), ex);
        }
    }

    @Override
    public Samples fetchLogSamples(String targetExpression, List<String> serviceNames, String environmentCode,
                                   List<String> levels, Instant from, Instant to, String phrase, String traceId,
                                   String requestId, String errorType, int size) {
        LtsAlertRuntimeConfig config = usable();
        List<Target> targets = parseTargets(targetExpression);
        requireField(config.traceIdField(), traceId, "Trace ID");
        requireField(config.requestIdField(), requestId, "请求ID");
        requireField(config.errorTypeField(), errorType, "异常类型");
        List<Cell> cells = cells(targets, serviceNames == null ? List.of() : serviceNames, levels);
        requireWithin(cells.size(), MAX_SEARCH_REQUESTS);
        int limit = Math.max(1, size);
        Set<String> issues = Collections.synchronizedSet(new LinkedHashSet<>());
        List<Fetched> fetched = run(config, cells,
                cell -> fetch(config, cell, from, to, phrase, traceId, requestId, errorType, limit, issues));
        boolean truncated = fetched.stream().anyMatch(Fetched::full);
        List<ElkSystemAlertLog> merged = merge(fetched.stream().map(Fetched::events).toList());
        List<ElkSystemAlertLog> items = merged.size() > limit ? merged.subList(0, limit) : merged;
        return new Samples(List.copyOf(items), truncated);
    }

    /** 取一格的日志。解析出的服务、级别与这一格不一致的，说明 labels 过滤没有生效，不返回并记下问题标记。 */
    private Fetched fetch(LtsAlertRuntimeConfig config, Cell cell, Instant from, Instant to, String phrase,
                          String traceId, String requestId, String errorType, int limit, Set<String> issues) {
        Page page = search(config, cell.target(), labels(config, cell.service(), cell.level(), traceId, requestId, errorType),
                phrase, traceId, requestId, errorType, from, to, limit, false);
        List<ElkSystemAlertLog> events = new ArrayList<>();
        for (JsonNode row : page.logs()) {
            LtsLogContentParser.Parsed parsed = parser.parse(config, cell.target().streamId(), row);
            if (!matches(parsed.event(), cell.service(), cell.level())) {
                issues.add(ISSUE_FILTER_MISMATCH);
                continue;
            }
            Instant at = parsed.event().occurredAt();
            if (at.isBefore(from) || at.isAfter(to)) throw new IllegalStateException("LTS返回日志超出查询时间范围");
            events.add(parsed.event());
        }
        // 这一格返回满了说明可能还有没取到的，样本视图据此标 truncated。
        return new Fetched(events, page.logs().size() >= limit);
    }

    /** 各格的结果按时间倒序合并。同一条日志出现在两格里说明过滤条件没有生效，报错而不是返回残缺或重复的结果。 */
    private List<ElkSystemAlertLog> merge(List<List<ElkSystemAlertLog>> lists) {
        List<ElkSystemAlertLog> all = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (List<ElkSystemAlertLog> list : lists) {
            for (ElkSystemAlertLog event : list) {
                if (!seen.add(event.sourceEventId())) throw new IllegalStateException("LTS返回重复日志，过滤条件可能没有生效");
                all.add(event);
            }
        }
        all.sort((first, second) -> {
            int byTime = second.occurredAt().compareTo(first.occurredAt());
            return byTime != 0 ? byTime : first.sourceEventId().compareTo(second.sourceEventId());
        });
        return all;
    }

    // ---------------------------------------------------------------- 读取序列与游标

    record Target(String groupId, String streamId) {
        String id() {
            return groupId + "/" + streamId;
        }
    }

    /**
     * 一个读取序列：全部服务模式下服务名为空；{@code read} 是本窗口内 LTS 实际返回的条数，用来做条数核对；
     * {@code services} 是全部服务模式下从读到的行里攒出的各服务活动（随游标累计）。
     */
    record Sequence(String target, String service, String lineNum, long read, boolean done, Map<String, ServiceStat> services) {
    }

    /** 某个服务在本窗口内读到的条数和最新一条。时间存毫秒，游标按普通 JSON 落库。 */
    record ServiceStat(long count, long latestEpochMilli, String latestEventId) {
        static ServiceStat plus(ServiceStat first, ServiceStat second) {
            ServiceStat later = first.latestEpochMilli() >= second.latestEpochMilli() ? first : second;
            return new ServiceStat(first.count() + second.count(), later.latestEpochMilli(), later.latestEventId());
        }
    }

    private record Cursor(int version, List<Sequence> sequences) {
    }

    private record Cell(Target target, String service, String level) {
    }

    private record Observed(String service, long count, Instant latestAt, String latestEventId) {
    }

    private record Counted(Cell cell, long count) {
    }

    /** 一格取回的结果；{@code full} 表示这一格返回的条数到了请求的上限。 */
    private record Fetched(List<ElkSystemAlertLog> events, boolean full) {
    }

    private record ServiceLevel(String service, String level) {
    }

    private record Page(List<JsonNode> logs, long count) {
    }

    static List<Target> parseTargets(String targetExpression) {
        if (targetExpression == null || targetExpression.isBlank()) {
            throw new IllegalStateException("LTS来源没有配置日志流");
        }
        List<Target> targets = new ArrayList<>();
        for (String item : targetExpression.split(",")) {
            targets.add(parseTarget(item.trim()));
        }
        return List.copyOf(targets);
    }

    private static Target parseTarget(String target) {
        Matcher matcher = TARGET_PATTERN.matcher(target == null ? "" : target);
        if (!matcher.matches()) {
            throw new IllegalStateException("LTS日志流目标非法");
        }
        return new Target(matcher.group(1), matcher.group(2));
    }

    private static List<Sequence> initialSequences(List<Target> targets, List<String> services) {
        List<Sequence> sequences = new ArrayList<>();
        for (Target target : targets) {
            if (services.isEmpty()) {
                sequences.add(new Sequence(target.id(), null, null, 0, false, Map.of()));
            } else {
                for (String service : services) {
                    sequences.add(new Sequence(target.id(), service, null, 0, false, Map.of()));
                }
            }
        }
        if (sequences.size() > SystemAlertLogSourceType.MAX_SEQUENCES_PER_SCOPE) {
            throw new IllegalStateException("LTS读取序列超过上限" + SystemAlertLogSourceType.MAX_SEQUENCES_PER_SCOPE);
        }
        return sequences;
    }

    /** 范围的读取序列变了说明定义已变，存储层会另起窗口；这里不能拿旧游标接着读。 */
    private static void requireSameSequences(List<Sequence> actual, List<Sequence> expected) {
        if (actual.size() != expected.size()) throw new RestartRequired("LTS读取序列已变化，重新扫描原区间");
        for (int i = 0; i < expected.size(); i++) {
            if (!expected.get(i).target().equals(actual.get(i).target())
                    || !Objects.equals(expected.get(i).service(), actual.get(i).service())) {
                throw new RestartRequired("LTS读取序列已变化，重新扫描原区间");
            }
        }
    }

    private List<Sequence> readCursor(String cursorJson) {
        try {
            List<Sequence> sequences = objectMapper.readValue(cursorJson, Cursor.class).sequences();
            if (sequences == null || sequences.isEmpty()) throw new IllegalArgumentException("empty");
            return new ArrayList<>(sequences);
        } catch (Exception ex) {
            throw new IllegalStateException("LTS续读位置无法解析", ex);
        }
    }

    private String writeCursor(List<Sequence> sequences) {
        return write(new Cursor(1, List.copyOf(sequences)));
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("LTS请求或游标无法序列化", ex);
        }
    }

    private List<Cell> cells(List<Target> targets, List<String> services, List<String> levels) {
        if (levels == null || levels.isEmpty()) {
            throw new IllegalArgumentException("日志级别不能为空");
        }
        List<Cell> cells = new ArrayList<>();
        for (Target target : targets) {
            for (String service : services.isEmpty() ? java.util.Collections.<String>singleton(null) : services) {
                for (String level : levels) {
                    cells.add(new Cell(target, service, level));
                }
            }
        }
        return cells;
    }

    private static void requireWithin(int requests, int maximum) {
        if (requests > maximum) {
            throw new IllegalArgumentException("LTS日志范围的服务或级别较多，本次需要" + requests + "个请求，超过上限" + maximum
                    + "；请缩小服务或级别的范围");
        }
    }

    private static void requireField(String field, String value, String label) {
        if (value != null && (field == null || field.isBlank())) {
            throw new IllegalArgumentException("当前LTS配置未提供" + label + "字段");
        }
    }

    private static boolean matches(ElkSystemAlertLog event, String service, String level) {
        return (service == null || service.equals(event.serviceName())) && level.equalsIgnoreCase(event.level());
    }

    private ObjectNode labels(LtsAlertRuntimeConfig config, String service, String level) {
        return labels(config, service, level, null, null, null);
    }

    private ObjectNode labels(LtsAlertRuntimeConfig config, String service, String level, String traceId, String requestId,
                              String errorType) {
        ObjectNode labels = objectMapper.createObjectNode();
        if (service != null) labels.put(config.serviceField(), service);
        if (level != null) labels.put(config.levelField(), level);
        if (traceId != null) labels.put(config.traceIdField(), traceId);
        if (requestId != null) labels.put(config.requestIdField(), requestId);
        if (errorType != null) labels.put(config.errorTypeField(), errorType);
        return labels;
    }

    // ---------------------------------------------------------------- 请求

    private Page query(LtsAlertRuntimeConfig config, Target target, ObjectNode labels, String phrase, String traceId,
                       String requestId, Instant from, Instant to, String searchType, String lineNum, int limit, boolean count) {
        return search(config, target, labels, phrase, traceId, requestId, null, from, to, limit, count, searchType, lineNum);
    }

    private Page search(LtsAlertRuntimeConfig config, Target target, ObjectNode labels, String phrase, String traceId,
                        String requestId, String errorType, Instant from, Instant to, int limit, boolean count) {
        return search(config, target, labels, phrase, traceId, requestId, errorType, from, to, limit, count, "init", null);
    }

    /** 调一次「查询日志」接口。正文与 Design 3.5 的示例一致：时间范围、labels、倒序、翻页方式、条数、是否计数。 */
    private Page search(LtsAlertRuntimeConfig config, Target target, ObjectNode labels, String phrase, String traceId,
                        String requestId, String errorType, Instant from, Instant to, int limit, boolean count,
                        String searchType, String lineNum) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("start_time", Long.toString(from.toEpochMilli()));
        body.put("end_time", Long.toString(to.toEpochMilli()));
        if (labels != null && !labels.isEmpty()) body.set("labels", labels);
        if (phrase != null) body.put("keywords", phrase);
        body.put("is_desc", true);
        body.put("search_type", searchType);
        if (lineNum != null) body.put("line_num", lineNum);
        body.put("limit", limit);
        body.put("is_count", count);
        body.put("highlight", false);
        JsonNode response = post(config, target, body);
        List<JsonNode> rows = new ArrayList<>();
        JsonNode logs = response == null ? null : response.get("logs");
        if (logs != null && logs.isArray()) {
            for (JsonNode row : logs) rows.add(row);
        }
        if (!count) return new Page(List.copyOf(rows), -1);
        JsonNode total = response == null ? null : response.get("count");
        if (total == null || !total.isIntegralNumber() || !total.canConvertToLong() || total.longValue() < 0)
            throw new IllegalStateException("LTS计数缺失或非法");
        return new Page(List.copyOf(rows), total.longValue());
    }

    private JsonNode post(LtsAlertRuntimeConfig config, Target target, ObjectNode body) {
        URI uri = URI.create(config.endpoint() + String.format(QUERY_PATH, config.projectId(), target.groupId(), target.streamId()));
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        HuaweiRequestSigner.Signed signed =
                HuaweiRequestSigner.sign("POST", uri, CONTENT_TYPE, payload, config.ak(), config.sk(), Instant.now());
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(config.requestTimeoutSeconds()))
                .header("Content-Type", CONTENT_TYPE)
                .header("Accept", "application/json")
                .header(HuaweiRequestSigner.DATE_HEADER, signed.date())
                .header("Authorization", signed.authorization())
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        int status;
        String responseBody;
        try {
            HttpResponse<String> response = clientFor(config).send(request, HttpResponse.BodyHandlers.ofString());
            status = response.statusCode();
            responseBody = response.body();
        } catch (IOException ex) {
            throw new IllegalStateException("LTS连接或响应异常", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("LTS查询被中断", ex);
        }
        if (status == 401 || status == 403) {
            throw new IllegalStateException("LTS认证或授权失败");
        }
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("LTS请求失败，HTTP " + status + errorReason(responseBody, config));
        }
        try {
            JsonNode node = objectMapper.readTree(responseBody);
            return node == null ? objectMapper.createObjectNode() : node;
        } catch (Exception ex) {
            throw new IllegalStateException("LTS响应不是有效JSON", ex);
        }
    }

    /** 只带 LTS 的错误码和截断后的说明。响应正文不整体外带：它不该有密钥，但也没有必要原样进日志。 */
    private String errorReason(String body, LtsAlertRuntimeConfig config) {
        try {
            JsonNode error = objectMapper.readTree(body);
            String code = firstText(error, "error_code", "code");
            String message = firstText(error, "error_msg", "message");
            String text = ((code == null ? "" : code) + " " + (message == null ? "" : message)).replaceAll("\\s+", " ").trim();
            // 服务端的说明万一回显了密钥（比如「AK 无效：xxx」），在截断和拼装之前先抹掉。
            text = mask(text, config.sk());
            text = mask(text, config.ak());
            return text.isEmpty() ? "" : "：" + (text.length() > 300 ? text.substring(0, 300) + "…" : text);
        } catch (Exception ex) {
            return "";
        }
    }

    private static String mask(String text, String secret) {
        return secret == null || secret.isBlank() ? text : text.replace(secret, "***");
    }

    private static String firstText(JsonNode node, String... fields) {
        if (node == null) return null;
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual() && !value.asText().isBlank()) return value.asText();
        }
        return null;
    }

    /** 按并发上限逐项执行；任何一项失败整批失败，不返回残缺结果。单项的返回值允许为空（比如「没有问题」），所以用可空列表。 */
    private <T, R> List<R> run(LtsAlertRuntimeConfig config, List<T> items, Function<T, R> action) {
        if (items.isEmpty()) return List.of();
        List<R> results = new ArrayList<>();
        if (items.size() == 1) {
            results.add(action.apply(items.getFirst()));
            return results;
        }
        Semaphore gate = new Semaphore(Math.max(1, config.maxConcurrency()));
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<R>> futures = new ArrayList<>();
            for (T item : items) {
                futures.add(executor.submit(() -> {
                    gate.acquire();
                    try {
                        return action.apply(item);
                    } finally {
                        gate.release();
                    }
                }));
            }
            for (Future<R> future : futures) results.add(future.get());
            return results;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("LTS查询被中断", ex);
        } catch (ExecutionException ex) {
            throw unwrap(ex.getCause());
        }
    }

    private static RuntimeException unwrap(Throwable cause) {
        if (cause instanceof RuntimeException runtimeException) return runtimeException;
        return new IllegalStateException("LTS连接或响应异常", cause);
    }

    private static String lineNumOf(JsonNode row) {
        JsonNode value = row.get("line_num");
        return value == null || value.isNull() ? null : value.asText();
    }

    private HttpClient clientFor(LtsAlertRuntimeConfig config) {
        if (fixedHttpClient != null) {
            return fixedHttpClient;
        }
        return httpClients.computeIfAbsent(config.connectTimeoutSeconds(), seconds ->
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(seconds)).build());
    }

    private LtsAlertRuntimeConfig usable() {
        LtsAlertRuntimeConfig config = configService.current();
        validateConfiguration(config);
        if (!config.enabled()) throw new IllegalStateException("LTS日志来源未启用");
        return config;
    }

    /** https 的要求由配置读取处把关；这里只核对结构，测试可以直接用回环地址构造配置。 */
    private static void validateConfiguration(LtsAlertRuntimeConfig config) {
        URI uri;
        try {
            uri = URI.create(String.valueOf(config.endpoint()));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("LTS地址格式非法");
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalStateException("LTS地址格式非法");
        }
        if (!ID_PATTERN.matcher(defaultText(config.projectId(), "")).matches()) {
            throw new IllegalStateException("LTS项目ID非法");
        }
        if (isBlank(config.ak()) || isBlank(config.sk())) {
            throw new IllegalStateException("LTS认证配置不完整");
        }
        if (config.pageSize() < 1 || config.maxEventsPerRun() < 1 || config.maxConcurrency() < 1 || config.requestTimeoutSeconds() < 1) {
            throw new IllegalStateException("LTS系统配置非法");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String defaultText(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("无法生成LTS绑定摘要", ex);
        }
    }
}
