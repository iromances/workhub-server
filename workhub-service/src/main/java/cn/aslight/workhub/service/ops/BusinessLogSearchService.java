package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.security.SensitiveDataMasker;
import cn.aslight.workhub.model.ops.BusinessLogCluster;
import cn.aslight.workhub.model.ops.BusinessLogClusterResponse;
import cn.aslight.workhub.model.ops.BusinessLogSearchRequest;
import cn.aslight.workhub.model.ops.BusinessLogServiceLevelCount;
import cn.aslight.workhub.model.ops.BusinessLogQueryEvidence;
import cn.aslight.workhub.model.ops.BusinessLogSearchResponse;
import cn.aslight.workhub.model.ops.ElkSystemAlertLog;
import cn.aslight.workhub.model.ops.SystemAlertLogSourceType;
import cn.aslight.workhub.model.ops.SystemAlertScopeResponse;
import cn.aslight.workhub.model.ops.SystemAlertWatchMode;
import cn.aslight.workhub.service.ops.signal.SignalFingerprint;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class BusinessLogSearchService {

    private static final Set<String> ALLOWED_LEVELS = Set.of("DEBUG", "INFO", "WARN", "ERROR");
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_RESPONSE_CHARACTERS = 200_000;
    private static final String RAW_VIEW = "raw";
    private static final String CLUSTERED_VIEW = "clustered";
    private static final int DEFAULT_SAMPLE_LIMIT = 300;
    private static final int MAX_SAMPLE_LIMIT = 1_000;
    private static final int MAX_CLUSTERS = 30;
    private static final int CLUSTER_RESPONSE_CHARACTERS = 60_000;
    private static final int SAMPLES_PER_CLUSTER = 2;
    private static final int TRACE_IDS_PER_CLUSTER = 20;
    private static final int SAMPLE_STACK_LINES = 30;
    private static final Pattern SECRET_VALUE_PATTERN = Pattern.compile(
            "(?i)(password|passwd|pwd|token|access[-_]?token|api[-_]?key|secret|private[-_]?key|authorization|密码|密钥|令牌)(\\s*[:=]\\s*)((?:bearer|basic)\\s+[^,;\\s&}]+|[^,;\\s&}]+)");
    private static final Pattern ACCOUNT_VALUE_PATTERN = Pattern.compile(
            "(?i)(bank[-_]?account|account[-_]?(?:no|number)|card[-_]?(?:no|number)|银行账号|银行卡号|账号)(\\s*[:=]\\s*)([0-9]{8,30})");
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "(?<!\\d)(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}(?!\\d)");

    private final SystemAlertScopeService scopeService;
    /** 各来源的检索实现，按范围的来源类型选（REQ-ac608c0d）。 */
    private final List<LogSearchPort> ports;
    private final Clock clock;
    private final SensitiveDataMasker sensitiveDataMasker;
    private final McpAuditLogger auditLogger;

    @Autowired
    public BusinessLogSearchService(SystemAlertScopeService scopeService, List<LogSearchPort> ports) {
        this(scopeService, ports, Clock.systemUTC(), new SensitiveDataMasker(),
                McpAuditLogger.defaultLogger(new ObjectMapper()));
    }

    /** 只接 ES 客户端的旧入口：保留给既有的测试和只需要 ELK 的调用方。 */
    BusinessLogSearchService(SystemAlertScopeService scopeService,
                             ElasticsearchSystemAlertClient elasticsearchClient,
                             Clock clock,
                             SensitiveDataMasker sensitiveDataMasker,
                             McpAuditLogger auditLogger) {
        this(scopeService, List.of(new ElasticsearchLogSearchAdapter(elasticsearchClient)), clock, sensitiveDataMasker, auditLogger);
    }

    BusinessLogSearchService(SystemAlertScopeService scopeService, List<LogSearchPort> ports, Clock clock,
                             SensitiveDataMasker sensitiveDataMasker, McpAuditLogger auditLogger) {
        this.scopeService = scopeService;
        this.ports = List.copyOf(ports);
        this.clock = clock;
        this.sensitiveDataMasker = sensitiveDataMasker;
        this.auditLogger = auditLogger;
    }

    /** 该来源没有实现时抛异常，不回退到别的来源。 */
    private LogSearchPort port(SystemAlertScopeResponse scope) {
        String wanted = scope.source().name();
        for (LogSearchPort port : ports) {
            if (wanted.equals(port.sourceType())) {
                return port;
            }
        }
        throw new IllegalStateException("日志来源未安装：" + wanted);
    }

    public BusinessLogSearchResponse search(BusinessLogSearchRequest request) {
        Prepared prepared = prepare(request);
        if (CLUSTERED_VIEW.equals(prepared.view())) {
            throw new IllegalArgumentException("聚类视图请通过 searchClustered 查询");
        }
        long startedAt = System.nanoTime();
        LogSearchPort port = port(prepared.scope());
        LogSearchPort.SearchResult result;
        try {
            result = port.searchLogs(
                    prepared.scope().targetExpression(), prepared.services(), prepared.environmentCode(),
                    prepared.levels(), prepared.from(), prepared.to(), prepared.phrase(), prepared.traceId(),
                    prepared.requestId(), prepared.limit());
        } catch (RuntimeException ex) {
            auditLogger.record(Map.ofEntries(
                    Map.entry("tool", "search_business_logs"),
                    Map.entry("businessLineCode", prepared.businessLineCode()),
                    Map.entry("environmentCode", prepared.environmentCode()),
                    Map.entry("services", prepared.services()),
                    Map.entry("levels", prepared.levels()),
                    Map.entry("from", prepared.from().toString()),
                    Map.entry("to", prepared.to().toString()),
                    Map.entry("limit", prepared.limit()),
                    Map.entry("result", "FAILED"),
                    Map.entry("failureType", ex.getClass().getSimpleName()),
                    Map.entry("durationMs", elapsedMillis(startedAt)),
                    Map.entry("hasPhrase", prepared.phrase() != null),
                    Map.entry("hasTraceId", prepared.traceId() != null),
                    Map.entry("hasRequestId", prepared.requestId() != null)
            ));
            throw ex;
        }
        MaskResult masked = maskAndBound(result.items());
        boolean truncated = result.truncated() || masked.truncated();
        auditLogger.record(Map.ofEntries(
                Map.entry("tool", "search_business_logs"),
                Map.entry("businessLineCode", prepared.businessLineCode()),
                Map.entry("environmentCode", prepared.environmentCode()),
                Map.entry("services", prepared.services()),
                Map.entry("levels", prepared.levels()),
                Map.entry("from", prepared.from().toString()),
                Map.entry("to", prepared.to().toString()),
                Map.entry("limit", prepared.limit()),
                Map.entry("returned", masked.items().size()),
                Map.entry("truncated", truncated),
                Map.entry("result", "SUCCESS"),
                Map.entry("durationMs", elapsedMillis(startedAt)),
                Map.entry("hasPhrase", prepared.phrase() != null),
                Map.entry("hasTraceId", prepared.traceId() != null),
                Map.entry("hasRequestId", prepared.requestId() != null)
        ));
        BusinessLogQueryEvidence evidence = null;
        if (result.receipt() != null) {
            var receipt = result.receipt();
            var definition = new BusinessLogQueryEvidence.Definition(prepared.scope().id(), prepared.businessLineCode(),
                    prepared.environmentCode(), prepared.scope().watchMode(), List.copyOf(prepared.scope().targetList()),
                    prepared.services(), prepared.levels(), digest(prepared.phrase()), digest(prepared.traceId()),
                    digest(prepared.requestId()), prepared.limit());
            evidence = new BusinessLogQueryEvidence(1, java.util.UUID.randomUUID().toString(), definition,
                    AccountingExecutionEvidenceService.hash(new tools.jackson.databind.ObjectMapper().writeValueAsString(definition)),
                    receipt.targetBindingHash(), receipt.snapshotHash(), receipt.startedAt(), receipt.finishedAt(),
                    prepared.from(), prepared.to(), !truncated, receipt.activities());
        }
        return new BusinessLogSearchResponse(
                prepared.businessLineCode(), prepared.environmentCode(), prepared.scope().targetList(),
                prepared.services(), prepared.levels(), prepared.from(), prepared.to(), prepared.limit(),
                masked.items().size(), truncated, true, masked.items(), evidence, prepared.scope().sourceType());
    }

    /**
     * 聚类视图（REQ-a365eca5）：先聚合出精确总数和每个“服务加级别”的条数，再取一批样本按消息模板归并。
     * 样本覆盖了全部命中时各类条数精确；否则只是样本内的条数，如实标注。聚合被拒绝时没有总数。
     */
    public BusinessLogClusterResponse searchClustered(BusinessLogSearchRequest request) {
        Prepared prepared = prepare(request);
        if (!CLUSTERED_VIEW.equals(prepared.view())) {
            throw new IllegalArgumentException("只有 view=clustered 时返回聚类视图");
        }
        long startedAt = System.nanoTime();
        String targetExpression = prepared.scope().targetExpression();
        LogSearchPort port = port(prepared.scope());
        LogSearchPort.CountSummary summary = null;
        String note = null;
        List<ElkSystemAlertLog> samples = List.of();
        List<BusinessLogServiceLevelCount> byServiceLevel = List.of();
        List<BusinessLogCluster> clusters = List.of();
        boolean truncated = false;
        String outcome = "SUCCESS";
        try {
            try {
                summary = port.countLogs(targetExpression, prepared.services(), prepared.environmentCode(),
                        prepared.levels(), prepared.from(), prepared.to(), prepared.phrase(), prepared.traceId(),
                        prepared.requestId(), prepared.errorType());
            } catch (LogSearchPort.CountUnavailableException ex) {
                note = "日志库拒绝了条数聚合，没有总数；下面的条数只是返回样本内的条数";
            }
            int wanted = prepared.sampleLimit();
            if (summary != null) {
                wanted = (int) Math.min(wanted, summary.totalHits());
            }
            if (wanted > 0) {
                samples = port.fetchLogSamples(targetExpression, prepared.services(), prepared.environmentCode(),
                        prepared.levels(), prepared.from(), prepared.to(), prepared.phrase(), prepared.traceId(),
                        prepared.requestId(), prepared.errorType(), wanted).items();
            }
            ClusterResult clustered = cluster(samples);
            clusters = clustered.clusters();
            truncated = clustered.truncated();
            if (summary != null) {
                byServiceLevel = summary.byServiceLevel().stream()
                        .map(item -> new BusinessLogServiceLevelCount(item.service(), item.level(), item.count())).toList();
            }
        } catch (RuntimeException ex) {
            outcome = "FAILED";
            auditClustered(prepared, null, null, samples.size(), clusters.size(), truncated, startedAt, ex);
            throw ex;
        }
        boolean exact = summary != null && samples.size() >= summary.totalHits();
        String countKind = exact ? "EXACT" : "SAMPLE";
        auditClustered(prepared, summary == null ? null : summary.totalHits(), countKind, samples.size(), clusters.size(),
                truncated, startedAt, null);
        Double coverage = summary == null || summary.totalHits() == 0 ? null : (double) samples.size() / summary.totalHits();
        return new BusinessLogClusterResponse(
                prepared.businessLineCode(), prepared.environmentCode(), prepared.services(), prepared.levels(),
                prepared.from(), prepared.to(), true, CLUSTERED_VIEW, summary == null ? null : summary.totalHits(),
                countKind, samples.size(), coverage, byServiceLevel, clusters, clusters.size(), truncated, note);
    }

    /** 两个视图共用的入参校验，顺序与文案和原来一致。 */
    private Prepared prepare(BusinessLogSearchRequest request) {
        String businessLineCode = requireText(request.businessLineCode(), "业务线不能为空");
        String environmentCode = requireText(request.environmentCode(), "环境不能为空").toUpperCase(Locale.ROOT);
        SystemAlertScopeResponse scope = resolveScope(businessLineCode, environmentCode);
        List<String> services = resolveServices(scope, request.serviceNames()).stream().sorted().toList();
        List<String> levels = normalizeLevels(request.levels()).stream().sorted().toList();
        int limit = request.limit() == null ? DEFAULT_LIMIT : request.limit();
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("日志返回条数允许范围为1-" + MAX_LIMIT);
        }

        Instant now = clock.instant();
        Instant to = parseInstant(request.to(), now, "结束时间");
        Instant from = parseInstant(request.from(), to.minus(Duration.ofMinutes(15)), "开始时间");
        validateTimeRange(from, to, now, levels);
        String phrase = optionalText(request.phrase(), 500, "检索短语最多500个字符");
        String traceId = optionalText(request.traceId(), 256, "Trace ID最多256个字符");
        String requestId = optionalText(request.requestId(), 256, "请求ID最多256个字符");
        String view = request.view() == null || request.view().isBlank()
                ? RAW_VIEW : request.view().trim().toLowerCase(Locale.ROOT);
        if (!RAW_VIEW.equals(view) && !CLUSTERED_VIEW.equals(view)) {
            throw new IllegalArgumentException("view 只支持 raw 或 clustered：" + request.view());
        }
        String errorType = optionalText(request.errorType(), 255, "异常类型最多255个字符");
        int sampleLimit = request.sampleLimit() == null ? DEFAULT_SAMPLE_LIMIT : request.sampleLimit();
        if (sampleLimit < 1 || sampleLimit > MAX_SAMPLE_LIMIT) {
            throw new IllegalArgumentException("样本条数允许范围为1-" + MAX_SAMPLE_LIMIT);
        }
        if (!CLUSTERED_VIEW.equals(view) && (errorType != null || request.sampleLimit() != null)) {
            throw new IllegalArgumentException("errorType 和 sampleLimit 只在 view=clustered 时可用");
        }
        return new Prepared(businessLineCode, environmentCode, scope, services, levels, limit, from, to, phrase,
                traceId, requestId, view, errorType, sampleLimit);
    }

    private void auditClustered(Prepared prepared, Long totalHits, String countKind, int sampleSize, int clusterCount,
                                boolean truncated, long startedAt, RuntimeException failure) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("tool", "search_business_logs");
        fields.put("view", CLUSTERED_VIEW);
        fields.put("businessLineCode", prepared.businessLineCode());
        fields.put("environmentCode", prepared.environmentCode());
        fields.put("services", prepared.services());
        fields.put("levels", prepared.levels());
        fields.put("from", prepared.from().toString());
        fields.put("to", prepared.to().toString());
        fields.put("sampleLimit", prepared.sampleLimit());
        fields.put("totalHits", totalHits);
        fields.put("countKind", countKind);
        fields.put("sampleSize", sampleSize);
        fields.put("returned", clusterCount);
        fields.put("truncated", truncated);
        fields.put("result", failure == null ? "SUCCESS" : "FAILED");
        if (failure != null) {
            fields.put("failureType", failure.getClass().getSimpleName());
        }
        fields.put("durationMs", elapsedMillis(startedAt));
        fields.put("hasPhrase", prepared.phrase() != null);
        fields.put("hasTraceId", prepared.traceId() != null);
        fields.put("hasRequestId", prepared.requestId() != null);
        fields.put("hasErrorType", prepared.errorType() != null);
        auditLogger.record(fields);
    }

    private record Prepared(String businessLineCode, String environmentCode, SystemAlertScopeResponse scope,
                            List<String> services, List<String> levels, int limit, Instant from, Instant to,
                            String phrase, String traceId, String requestId, String view, String errorType,
                            int sampleLimit) {
    }

    private record ClusterKey(String service, String level, String messageTemplate) {
    }

    private record ClusterResult(List<BusinessLogCluster> clusters, boolean truncated) {
    }

    /** 一类的累计：条数、首末时间、样例和 traceId，都只来自样本。 */
    private static final class ClusterAccumulator {
        private String errorType;
        private int count;
        private Instant firstAt;
        private Instant lastAt;
        private final List<ElkSystemAlertLog> samples = new ArrayList<>(SAMPLES_PER_CLUSTER);
        private final Set<String> traceIds = new LinkedHashSet<>();

        private void add(ElkSystemAlertLog item) {
            count++;
            firstAt = firstAt == null || item.occurredAt().isBefore(firstAt) ? item.occurredAt() : firstAt;
            lastAt = lastAt == null || item.occurredAt().isAfter(lastAt) ? item.occurredAt() : lastAt;
            if (errorType == null && item.errorType() != null && !item.errorType().isBlank()) {
                errorType = item.errorType();
            }
            if (samples.size() < SAMPLES_PER_CLUSTER) {
                samples.add(item);
            }
            if (item.traceId() != null && !item.traceId().isBlank() && traceIds.size() < TRACE_IDS_PER_CLUSTER) {
                traceIds.add(item.traceId());
            }
        }
    }

    /** 样本按时间倒序进来；类按样本内条数降序，条数相同时保持首次出现的先后。 */
    private ClusterResult cluster(List<ElkSystemAlertLog> samples) {
        Map<ClusterKey, ClusterAccumulator> groups = new LinkedHashMap<>();
        for (ElkSystemAlertLog item : samples) {
            groups.computeIfAbsent(new ClusterKey(item.serviceName(), item.level(),
                    SignalFingerprint.messageTemplateOf(item.message())), ignored -> new ClusterAccumulator()).add(item);
        }
        List<Map.Entry<ClusterKey, ClusterAccumulator>> ordered = new ArrayList<>(groups.entrySet());
        ordered.sort(Map.Entry.comparingByValue(Comparator.comparingInt((ClusterAccumulator acc) -> -acc.count)));
        List<BusinessLogCluster> clusters = new ArrayList<>();
        int characters = 0;
        boolean truncated = ordered.size() > MAX_CLUSTERS;
        for (Map.Entry<ClusterKey, ClusterAccumulator> entry : ordered) {
            if (clusters.size() == MAX_CLUSTERS) {
                break;
            }
            ClusterAccumulator acc = entry.getValue();
            List<ElkSystemAlertLog> maskedSamples = acc.samples.stream().map(this::maskedSample).toList();
            List<String> traceIds = acc.traceIds.stream().map(this::mask)
                    .map(value -> truncate(value, 128)).toList();
            int size = textLength(entry.getKey().messageTemplate()) + textLength(acc.errorType)
                    + maskedSamples.stream().mapToInt(this::itemCharacters).sum()
                    + traceIds.stream().mapToInt(this::textLength).sum();
            if (!clusters.isEmpty() && characters + size > CLUSTER_RESPONSE_CHARACTERS) {
                truncated = true;
                break;
            }
            characters += size;
            clusters.add(new BusinessLogCluster(entry.getKey().service(), entry.getKey().level(), acc.errorType,
                    entry.getKey().messageTemplate(), acc.count, acc.firstAt, acc.lastAt, maskedSamples, traceIds));
        }
        return new ClusterResult(List.copyOf(clusters), truncated);
    }

    /** 样例与默认视图走同一套脱敏和字段截断，堆栈先只留前若干行。 */
    private ElkSystemAlertLog maskedSample(ElkSystemAlertLog item) {
        return new ElkSystemAlertLog(
                item.sourceEventId(),
                truncate(mask(item.serviceName()), 255),
                truncate(mask(item.level()), 32),
                truncate(mask(item.title()), 500),
                truncate(mask(item.message()), 4_000),
                truncate(mask(item.errorType()), 255),
                truncate(mask(firstLines(item.stackTrace(), SAMPLE_STACK_LINES)), 12_000),
                truncate(mask(item.traceId()), 128),
                truncate(mask(item.requestId()), 128),
                item.occurredAt());
    }

    private static String firstLines(String text, int lines) {
        if (text == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("[^\\r\\n]*(\\r?\\n|$)").matcher(text);
        StringBuilder kept = new StringBuilder();
        for (int line = 0; line < lines && matcher.find(); line++) {
            kept.append(matcher.group());
        }
        return kept.isEmpty() ? text : kept.toString();
    }

    private int itemCharacters(ElkSystemAlertLog item) {
        return textLength(item.serviceName()) + textLength(item.level()) + textLength(item.title())
                + textLength(item.message()) + textLength(item.errorType()) + textLength(item.stackTrace())
                + textLength(item.traceId()) + textLength(item.requestId());
    }

    private SystemAlertScopeResponse resolveScope(String businessLineCode, String environmentCode) {
        List<SystemAlertScopeResponse> scopes = scopeService.list(businessLineCode, environmentCode, true);
        if (scopes.isEmpty()) {
            throw new IllegalArgumentException("当前业务线环境未配置启用的日志范围："
                    + businessLineCode + "." + environmentCode);
        }
        if (scopes.size() > 1) {
            throw new IllegalArgumentException("当前业务线环境存在多个日志范围，无法安全查询");
        }
        SystemAlertScopeResponse scope = scopes.getFirst();
        if (!businessLineCode.equals(scope.businessLineCode()) || !environmentCode.equals(scope.environmentCode()) || !Boolean.TRUE.equals(scope.enabled()))
            throw new IllegalArgumentException("日志范围已变化或停用，请重新核对授权范围");
        // ELK 靠索引模式找日志，LTS 靠日志流；各自缺了读取目标都不能查（REQ-ac608c0d）。
        if (scope.source() == SystemAlertLogSourceType.LTS && (scope.logStreams() == null || scope.logStreams().isEmpty())) {
            throw new IllegalArgumentException("当前业务线环境的LTS来源没有配置日志流");
        }
        if (scope.source() == SystemAlertLogSourceType.ELK && (scope.indexPatterns() == null || scope.indexPatterns().isEmpty())) {
            throw new IllegalArgumentException("当前业务线环境未配置ELK索引范围");
        }
        return scope;
    }

    private List<String> resolveServices(SystemAlertScopeResponse scope, List<String> requested) {
        List<String> normalizedRequested = normalizeValues(requested);
        if (!SystemAlertWatchMode.SELECTED.name().equals(scope.watchMode())) {
            return normalizedRequested;
        }
        List<String> allowed = scope.services().stream()
                .filter(item -> Boolean.TRUE.equals(item.enabled()))
                .map(item -> item.serviceName().trim())
                .toList();
        if (allowed.isEmpty()) throw new IllegalArgumentException("指定服务模式下没有启用服务，不能扩大为全部服务查询");
        if (normalizedRequested.isEmpty()) {
            return allowed;
        }
        List<String> denied = normalizedRequested.stream()
                .filter(value -> allowed.stream().noneMatch(item -> item.equalsIgnoreCase(value)))
                .toList();
        if (!denied.isEmpty()) {
            throw new IllegalArgumentException("请求的服务不在业务线日志关注范围：" + String.join(",", denied));
        }
        return normalizedRequested;
    }

    private List<String> normalizeLevels(List<String> requested) {
        List<String> values = requested == null || requested.isEmpty()
                ? List.of("ERROR", "WARN") : requested;
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            String level = requireText(value, "日志级别不能为空").toUpperCase(Locale.ROOT);
            if (!ALLOWED_LEVELS.contains(level)) {
                throw new IllegalArgumentException("不支持的日志级别：" + value);
            }
            normalized.add(level);
        }
        return List.copyOf(normalized);
    }

    private List<String> normalizeValues(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        values.forEach(value -> normalized.add(requireText(value, "服务名不能为空")));
        return List.copyOf(normalized);
    }

    private void validateTimeRange(Instant from, Instant to, Instant now, List<String> levels) {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("开始时间必须早于结束时间");
        }
        if (to.isAfter(now.plus(Duration.ofMinutes(1)))) {
            throw new IllegalArgumentException("结束时间不能晚于当前时间");
        }
        Duration maxRange = levels.stream().anyMatch(level -> "INFO".equals(level) || "DEBUG".equals(level))
                ? Duration.ofHours(24) : Duration.ofDays(7);
        if (Duration.between(from, to).compareTo(maxRange) > 0) {
            throw new IllegalArgumentException("当前日志级别查询时间跨度最多" +
                    (maxRange.toHours() == 24 ? "24小时" : "7天"));
        }
    }

    private Instant parseInstant(String value, Instant fallback, String fieldName) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            TemporalAccessor parsed = DateTimeFormatter.ISO_DATE_TIME.parse(value.trim());
            return Instant.from(parsed);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(fieldName + "必须是带时区的ISO-8601时间", ex);
        }
    }

    private MaskResult maskAndBound(List<ElkSystemAlertLog> source) {
        List<ElkSystemAlertLog> items = new ArrayList<>();
        int characters = 0;
        boolean truncated = false;
        for (ElkSystemAlertLog item : source) {
            truncated |= textLength(item.serviceName()) > 255 || textLength(item.level()) > 32 || textLength(item.title()) > 500
                    || textLength(item.message()) > 4000 || textLength(item.errorType()) > 255 || textLength(item.stackTrace()) > 12000
                    || textLength(item.traceId()) > 128 || textLength(item.requestId()) > 128;
            ElkSystemAlertLog masked = new ElkSystemAlertLog(
                    item.sourceEventId(),
                    truncate(mask(item.serviceName()), 255),
                    truncate(mask(item.level()), 32),
                    truncate(mask(item.title()), 500),
                    truncate(mask(item.message()), 4_000),
                    truncate(mask(item.errorType()), 255),
                    truncate(mask(item.stackTrace()), 12_000),
                    truncate(mask(item.traceId()), 128),
                    truncate(mask(item.requestId()), 128),
                    item.occurredAt());
            int itemCharacters = textLength(masked.serviceName()) + textLength(masked.level())
                    + textLength(masked.title()) + textLength(masked.message())
                    + textLength(masked.errorType()) + textLength(masked.stackTrace())
                    + textLength(masked.traceId()) + textLength(masked.requestId());
            if (characters + itemCharacters > MAX_RESPONSE_CHARACTERS) {
                return new MaskResult(List.copyOf(items), true);
            }
            characters += itemCharacters;
            items.add(masked);
        }
        return new MaskResult(List.copyOf(items), truncated);
    }

    private String digest(String value) { return value == null ? null : AccountingExecutionEvidenceService.hash(value); }

    private String mask(String value) {
        if (value == null) {
            return null;
        }
        String masked = sensitiveDataMasker.maskText(value);
        masked = replaceValue(masked, SECRET_VALUE_PATTERN, "******");
        masked = replaceAccount(masked);
        Matcher matcher = IPV4_PATTERN.matcher(masked);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String ip = matcher.group();
            matcher.appendReplacement(output, Matcher.quoteReplacement(
                    ip.substring(0, ip.lastIndexOf('.') + 1) + "***"));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    private String replaceValue(String value, Pattern pattern, String replacementValue) {
        Matcher matcher = pattern.matcher(value);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(output, Matcher.quoteReplacement(
                    matcher.group(1) + matcher.group(2) + replacementValue));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    private String replaceAccount(String value) {
        Matcher matcher = ACCOUNT_VALUE_PATTERN.matcher(value);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String account = matcher.group(3);
            String masked = "*".repeat(Math.min(12, account.length() - 4))
                    + account.substring(account.length() - 4);
            matcher.appendReplacement(output, Matcher.quoteReplacement(
                    matcher.group(1) + matcher.group(2) + masked));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    private String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private String optionalText(String value, int maxLength, String message) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.length() > maxLength) {
            throw new IllegalArgumentException(message);
        }
        return normalized;
    }

    private String truncate(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private int textLength(String value) {
        return value == null ? 0 : value.length();
    }

    private long elapsedMillis(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
    }

    private record MaskResult(List<ElkSystemAlertLog> items, boolean truncated) {
    }
}
