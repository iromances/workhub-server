package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.signal.SignalSourceMapper;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.model.ops.signal.SignalSourceEntity;
import cn.aslight.workhub.service.system.SystemAuditService;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

/**
 * 信号源登记（REQ-8537152e，[信号接入契约]）。归并与触发只认两种信号形态（日志类、状态类），不认具体来源；
 * 新来源在这里登记后，经 {@link SignalIngestService} 写入即可复用后面全部环节。
 * ELK 与 xxljob 是平台已有采集器登记的来源，编码固定；其余（MQ、Sentry、服务器维度、各服务运行情况）本期只登记、不实现采集器。
 * ELK 采集里归入「慢 SQL」的日志另算一个来源 {@link #ELK_SLOW_SQL}，默认停用（v1.9）：慢 SQL 只留在系统预警，不参与巡检。
 * 关闭的来源：统一入口拒绝写入，归并任务跳过它已有的信号行。
 */
@Service
public class SignalSourceService {
    public static final String LOG = "LOG";
    public static final String STATE = "STATE";
    static final String SCHEDULED = "SCHEDULED";
    static final String ON_DEMAND = "ON_DEMAND";
    static final String PUSH = "PUSH";
    /** 平台已有采集器写入的错误日志：系统预警的采集任务直接写表，不经统一入口。 */
    public static final String ELK = "ELK";
    /**
     * ELK 采集里归入「慢 SQL」的日志（{@code event_category = SLOW_SQL}）。行上的来源仍是 {@link #ELK}，归并任务按类别把它归到这个来源，
     * 是否参与巡检由它自己的启用开关决定，默认停用。
     */
    public static final String ELK_SLOW_SQL = "ELK_SLOW_SQL";
    /** 平台已有采集器登记的来源，不能删除。XXL_JOB_TASK 是 xxl-job 任务失败的日志类来源（REQ-c7c6b289）。 */
    static final Set<String> BUILT_IN = Set.of(ELK, ELK_SLOW_SQL, "XXL_JOB", SignalSupport.XXL_JOB_TASK);

    private final SignalSourceMapper sources;
    private final SystemAuditService audit;
    private final ObjectMapper json;
    private final ConcurrentHashMap<String, LongAdder> accepted = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> duplicates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> rejected = new ConcurrentHashMap<>();

    public SignalSourceService(SignalSourceMapper sources, SystemAuditService audit, ObjectMapper json) {
        this.sources = sources;
        this.audit = audit;
        this.json = json;
    }

    /** 统一入口自启动以来的计数：每个来源的写入、被唯一键拒绝、校验不通过。 */
    public record Stats(String sourceCode, long accepted, long duplicates, long rejected) {
    }

    public List<SignalSourceEntity> list() {
        return sources.list();
    }

    public SignalSourceEntity get(String code) {
        SignalSourceEntity entity = sources.find(code);
        if (entity == null) throw new IllegalArgumentException("信号源不存在: " + code);
        return entity;
    }

    public List<Stats> stats() {
        return sources.list().stream().map(source -> new Stats(source.getSourceCode(), count(accepted, source.getSourceCode()),
                count(duplicates, source.getSourceCode()), count(rejected, source.getSourceCode()))).toList();
    }

    /** 启用的日志类来源编码；归并任务只处理这些来源的信号行。 */
    public Set<String> enabledLogCodes() {
        return enabledCodes(LOG);
    }

    /** 启用的状态类来源编码；归并任务只处理这些监测类型的翻转流水。 */
    public Set<String> enabledStateCodes() {
        return enabledCodes(STATE);
    }

    @Transactional
    public SignalSourceEntity create(String code, SignalModels.SignalSourceRequest request, String operator) {
        String sourceCode = requireCode(code);
        if (BUILT_IN.contains(sourceCode) || sources.find(sourceCode) != null) {
            throw new IllegalArgumentException("信号源已存在: " + sourceCode);
        }
        SignalSourceEntity entity = new SignalSourceEntity();
        entity.setSourceCode(sourceCode);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        apply(entity, request);
        sources.insert(entity);
        record(operator, "CREATE", null, entity); // 新建的记录写进“新值”
        return sources.find(sourceCode);
    }

    @Transactional
    public SignalSourceEntity update(String code, SignalModels.SignalSourceRequest request, String operator) {
        SignalSourceEntity entity = get(code);
        SignalSourceEntity before = copy(entity);
        apply(entity, request);
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        sources.update(entity);
        record(operator, "UPDATE", before, entity);
        return sources.find(code);
    }

    @Transactional
    public void delete(String code, String operator) {
        SignalSourceEntity entity = get(code);
        if (BUILT_IN.contains(entity.getSourceCode())) throw new IllegalArgumentException("平台已有采集器的信号源不能删除，可以停用");
        if (Boolean.TRUE.equals(entity.getEnabled())) throw new IllegalArgumentException("请先停用该信号源再删除");
        sources.delete(code);
        record(operator, "DELETE", entity, null);
    }

    /** 统一入口的准入：来源已登记、已启用、形态一致。不满足时抛出参数异常。 */
    public SignalSourceEntity requireWritable(String sourceCode, String signalType) {
        // 来源编码统一成大写再查：H2 区分大小写而 MySQL 默认排序规则不区分，两边按同一规则走
        String code = upper(sourceCode);
        SignalSourceEntity entity = code.isEmpty() ? null : sources.find(code);
        if (entity == null) throw new IllegalArgumentException("信号源未登记: " + sourceCode);
        if (!Boolean.TRUE.equals(entity.getEnabled())) throw new IllegalArgumentException("信号源已停用: " + sourceCode);
        if (!signalType.equals(entity.getSignalType())) {
            throw new IllegalArgumentException("信号源 " + sourceCode + " 是" + label(entity.getSignalType()) + "，不能写入" + label(signalType));
        }
        return entity;
    }

    private Set<String> enabledCodes(String signalType) {
        return sources.listEnabled().stream().filter(source -> signalType.equals(source.getSignalType()))
                .map(SignalSourceEntity::getSourceCode).collect(Collectors.toUnmodifiableSet());
    }

    private void apply(SignalSourceEntity entity, SignalModels.SignalSourceRequest request) {
        String name = request.sourceName() == null ? "" : request.sourceName().strip();
        if (name.isEmpty() || name.length() > 64) throw new IllegalArgumentException("信号源名称长度须在 1 到 64 之间");
        entity.setSourceName(name);
        String type = upper(request.signalType());
        if (!LOG.equals(type) && !STATE.equals(type)) throw new IllegalArgumentException("信号形态只能是 LOG 或 STATE");
        entity.setSignalType(type);
        String mode = upper(request.collectMode());
        if (!SCHEDULED.equals(mode) && !ON_DEMAND.equals(mode) && !PUSH.equals(mode)) {
            throw new IllegalArgumentException("采集方式只能是 SCHEDULED、ON_DEMAND 或 PUSH");
        }
        entity.setCollectMode(mode);
        if (SCHEDULED.equals(mode) && (request.defaultIntervalSeconds() == null || request.defaultIntervalSeconds() <= 0)) {
            throw new IllegalArgumentException("定时采集的信号源必须填写采集周期（秒）");
        }
        entity.setDefaultIntervalSeconds(request.defaultIntervalSeconds() == null || request.defaultIntervalSeconds() <= 0
                ? null : request.defaultIntervalSeconds());
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setDescription(request.description() == null || request.description().isBlank() ? null : abbreviate(request.description().strip(), 500));
    }

    private void record(String operator, String action, SignalSourceEntity before, SignalSourceEntity after) {
        try {
            audit.operation(operator, "ops:system-alert:manage", action, "SIGNAL_SOURCE",
                    (after == null ? before : after).getSourceCode(), before == null ? null : json.writeValueAsString(before),
                    after == null ? null : json.writeValueAsString(after), "SUCCESS", null, null);
        } catch (tools.jackson.core.JacksonException ex) {
            throw new IllegalStateException("信号源审计序列化失败", ex);
        }
    }

    private static long count(ConcurrentHashMap<String, LongAdder> counters, String code) {
        LongAdder adder = counters.get(code);
        return adder == null ? 0 : adder.sum();
    }

    void countAccepted(String code) { accepted.computeIfAbsent(code, k -> new LongAdder()).increment(); }
    void countDuplicate(String code) { duplicates.computeIfAbsent(code, k -> new LongAdder()).increment(); }
    void countRejected(String code) { rejected.computeIfAbsent(code == null ? "" : code, k -> new LongAdder()).increment(); }

    private static String requireCode(String code) {
        String normalized = upper(code);
        if (normalized.isEmpty() || normalized.length() > 32 || !normalized.matches("[A-Z][A-Z0-9_]*")) {
            throw new IllegalArgumentException("来源编码须是 1 到 32 位的大写字母、数字或下划线，并以字母开头");
        }
        return normalized;
    }

    private static String label(String signalType) {
        return LOG.equals(signalType) ? "日志类" : "状态类";
    }

    private static String upper(String value) {
        return value == null ? "" : value.strip().toUpperCase(java.util.Locale.ROOT);
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static SignalSourceEntity copy(SignalSourceEntity source) {
        SignalSourceEntity target = new SignalSourceEntity();
        target.setSourceCode(source.getSourceCode());
        target.setSourceName(source.getSourceName());
        target.setSignalType(source.getSignalType());
        target.setCollectMode(source.getCollectMode());
        target.setDefaultIntervalSeconds(source.getDefaultIntervalSeconds());
        target.setEnabled(source.getEnabled());
        target.setDescription(source.getDescription());
        target.setCreatedAt(source.getCreatedAt());
        target.setUpdatedAt(source.getUpdatedAt());
        return target;
    }
}
