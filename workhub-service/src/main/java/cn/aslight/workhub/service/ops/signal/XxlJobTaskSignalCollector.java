package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.OpsMonitorMapper;
import cn.aslight.workhub.dao.ops.signal.SignalCursorMapper;
import cn.aslight.workhub.model.ops.OpsMonitorEntity;
import cn.aslight.workhub.service.ops.FunctionCallService;
import cn.aslight.workhub.service.ops.OpsMonitorSchemaInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * xxl-job 任务失败采集（REQ-c7c6b289，Design 2.2、3.2）：把 xxl-job 库里每条失败的执行日志写成一行日志类信号，
 * 归并任务再按「系统 × 任务 × 异常」归成事件。三件事：
 * <ul>
 *   <li>{@link #collect()}：新失败。由 OPS_XXL_JOB_SIGNAL_COLLECT 每 60 秒调用，按日志 ID 水位增量读，每条监测配置一个水位。</li>
 *   <li>{@link #ingestStuck}：卡死。由「XXL-JOB失败巡检」每 30 分钟调用，按时间窗口另查——卡死的日志刚写入时还是“执行中”，按 ID 增量读不到。</li>
 *   <li>{@link #ingestSilent}：静默任务（启用中但调度停摆，该跑没跑）。与卡死同一处调用；它没有执行日志，每轮按任务各写一行，
     *   不再静默后没有新行，事件按停止时间自然转已停止。</li>
 *   <li>采集通道不可用：某个库查不了时，除了日志和审计，还按同样的节奏写一行“采集通道不可用”的信号（noteChannelUnavailable），
 *       让通道失明这件事自己出现在事件里。</li>
 * </ul>
 * 都经统一入口 {@link SignalIngestService} 写入，重复由唯一键挡住。某个库失败只影响它自己的水位，下一轮重读；
 * 连续失败时日志与审计只在开头和之后每隔若干轮记一次（{@link #FAILURE_REPEAT_ROUNDS}）。
 * 任务失败不直通通报：日志类事件本来就不走硬信号。
 */
@Service
public class XxlJobTaskSignalCollector {
    private static final Logger log = LoggerFactory.getLogger(XxlJobTaskSignalCollector.class);

    static final String MONITOR_TYPE = "XXL_JOB";
    /** 每条监测配置一个水位（按监测配置的 ID）：两条配置指向同一个库时各读各的，不会越过对方要读的任务。 */
    static final String CURSOR_PREFIX = "XXL_JOB_TASK_LOG:M";
    /** 单轮单库最多处理的失败日志行数，超出部分留给下一轮。 */
    static final int MAX_ROWS = 5000;
    /** 卡死回看的小时数：超过阈值这么久以内的日志每轮都会再查到，重复由唯一键挡住。 */
    static final int STUCK_LOOKBACK_HOURS = 6;
    /** 与整库统计同一口径：启用的任务下一次触发时间落后这么多分钟以上算静默。 */
    static final int SILENT_GRACE_MINUTES = 10;
    /** 静默任务超过这个数多半是调度器本身异常：只写一条整库事件，不逐个任务出事件，免得一次停摆变成几十上百个核实任务。 */
    static final int SILENT_AGGREGATE_ABOVE = 20;
    static final String AGGREGATE_TITLE = "整库任务";
    static final int DEFAULT_STALE_THRESHOLD_MINUTES = 120;
    /**
     * 某个库连续失败时，日志和失败审计隔多少轮再记一次。一轮一分钟，所以通道长时间不通时大约十分钟记一条：
     * 每轮都记的话，SSH 隧道一断就是每分钟一批日志和审计行，而操作审计没有清理任务。
     */
    static final int FAILURE_REPEAT_ROUNDS = 10;
    private static final DateTimeFormatter SQL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ROUND_KEY = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    /** xxl-job 把执行失败写成“任务执行异常：java.lang.XxxException: 消息”。前缀里没有英文字母时才断行，免得把普通消息里的类名也切开。 */
    private static final Pattern PREFIXED_EXCEPTION = Pattern.compile("^([^\\n:：A-Za-z]*[：:])\\s*((?:[a-z][A-Za-z0-9_]*\\.)+[A-Z][A-Za-z0-9_]*)");
    private static final Pattern DATABASE_NAME = Pattern.compile("[A-Za-z0-9_]+");
    private static final Pattern EXECUTOR_NAME = Pattern.compile("[A-Za-z0-9_.-]+");

    private final OpsMonitorMapper monitors;
    private final OpsMonitorSchemaInitializer schemaInitializer;
    private final FunctionCallService functionCall;
    private final SignalSourceService sources;
    private final SignalIngestService ingest;
    private final SignalCursorMapper cursors;
    private final SignalNotifier notifier;
    private final Clock clock;
    /** 每条监测配置连续失败的轮数（键是监测配置的 ID）；读成一轮就清掉，监测配置删掉后也不再留。 */
    private final Map<String, Integer> failureStreaks = new ConcurrentHashMap<>();

    @Autowired
    public XxlJobTaskSignalCollector(OpsMonitorMapper monitors, OpsMonitorSchemaInitializer schemaInitializer, FunctionCallService functionCall,
                                     SignalSourceService sources, SignalIngestService ingest, SignalCursorMapper cursors,
                                     SignalNotifier notifier) {
        this(monitors, schemaInitializer, functionCall, sources, ingest, cursors, notifier, Clock.systemDefaultZone());
    }

    XxlJobTaskSignalCollector(OpsMonitorMapper monitors, OpsMonitorSchemaInitializer schemaInitializer, FunctionCallService functionCall,
                              SignalSourceService sources, SignalIngestService ingest, SignalCursorMapper cursors, SignalNotifier notifier,
                              Clock clock) {
        this.monitors = monitors;
        this.schemaInitializer = schemaInitializer;
        this.functionCall = functionCall;
        this.sources = sources;
        this.ingest = ingest;
        this.cursors = cursors;
        this.notifier = notifier;
        this.clock = clock;
    }

    /** 一轮新失败采集的事实：处理的监测配置数、读到的失败日志行数、写入数、被唯一键挡住的重复数、校验不通过的行数。 */
    public record Scan(int monitors, int rows, int written, int duplicates, int rejected) {
    }

    private enum Outcome { ACCEPTED, DUPLICATE, REJECTED }

    /** 来源停用后统一入口拒绝写入。这时不能推进水位，否则停用期间的失败会丢。 */
    static final class SourceUnavailable extends RuntimeException {
        SourceUnavailable(String message) {
            super(message);
        }
    }

    /** 新失败的增量采集：由 OPS_XXL_JOB_SIGNAL_COLLECT 每 60 秒调用一次。 */
    public Scan collect() {
        if (!enabled()) return new Scan(0, 0, 0, 0, 0); // 来源停用：整轮跳过，水位不动
        schemaInitializer.ensureInitialized();
        List<OpsMonitorEntity> list = monitors.findAll(MONITOR_TYPE, null, null, null, true, null, null);
        failureStreaks.keySet().removeIf(id -> list.stream().noneMatch(monitor -> id.equals(String.valueOf(monitor.getId()))));
        int rows = 0;
        int written = 0;
        int duplicates = 0;
        int rejected = 0;
        int failed = 0;
        for (OpsMonitorEntity monitor : list) {
            try {
                int[] result = collect(monitor);
                failureStreaks.remove(String.valueOf(monitor.getId()));
                rows += result[0];
                written += result[1];
                duplicates += result[2];
                rejected += result[3];
            } catch (SourceUnavailable ex) {
                // 采到一半来源被停用：从这条起都不读，已读的那条水位不动
                log.info("XXL-JOB task signal source was disabled during the scan, the rest is skipped. monitorId={}", monitor.getId());
                break;
            } catch (RuntimeException ex) {
                // 某个库失败只影响它：水位不动，下一轮重读；已写入的行由唯一键挡住重复
                failed++;
                noteFailure(monitor, ex);
            }
        }
        if (rows > 0) {
            log.info("XXL-JOB task signal scan: monitors={}, rows={}, written={}, duplicates={}, rejected={}, failedMonitors={}",
                    list.size(), rows, written, duplicates, rejected, failed);
        }
        // 一个库都没读成：多半是目标或模板出了问题，向上抛，让任务框架记为失败
        if (!list.isEmpty() && failed == list.size()) {
            throw new IllegalStateException("全部 " + list.size() + " 条 XXL-JOB 监测的任务失败采集都失败，本轮没有读到任何数据");
        }
        return new Scan(list.size(), rows, written, duplicates, rejected);
    }

    /**
     * 记一次采集失败：刚开始失败的那一轮记告警日志和审计，之后连续失败期间每隔 {@link #FAILURE_REPEAT_ROUNDS} 轮再记一次，
     * 带上已经连续失败了多少轮；读成一轮就从头算。不记的轮次什么都不留，所以日志里两条告警之间可能隔着 {@link #FAILURE_REPEAT_ROUNDS} 轮。
     */
    private void noteFailure(OpsMonitorEntity monitor, RuntimeException ex) {
        int streak = failureStreaks.merge(String.valueOf(monitor.getId()), 1, Integer::sum);
        if (streak != 1 && streak % FAILURE_REPEAT_ROUNDS != 0) return;
        String reason = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        if (streak == 1) {
            log.warn("XXL-JOB task signal collection failed. monitorId={}, database={}, errorType={}, reason={}", monitor.getId(),
                    monitor.getXxlJobDatabaseName(), ex.getClass().getSimpleName(), ex.getMessage());
        } else {
            log.warn("XXL-JOB task signal collection is still failing. monitorId={}, database={}, consecutiveRounds={}, errorType={}, reason={}",
                    monitor.getId(), monitor.getXxlJobDatabaseName(), streak, ex.getClass().getSimpleName(), ex.getMessage());
            reason = "连续 " + streak + " 轮失败：" + reason;
        }
        notifier.auditFailure("SIGNAL_XXL_TASK_COLLECT_FAILED", "OPS_MONITOR", String.valueOf(monitor.getId()), reason);
        noteChannelUnavailable(monitor, ex);
    }

    /**
     * 采集通道不可用的事件：和日志、审计同一个节奏写一行信号。标题固定、消息是失败原因；归并后是一条事件，不按库拆也不按原因拆
     * （{@link SignalSupport#fingerprintMessage}），原因留在事件的代表性消息里。同一轮里同一条原因只留第一行，后面的由唯一键挡住。
     * 通道恢复后没有新行，事件按停止时间转已停止。
     * 这一行写不进去只记日志：它不能反过来影响正在处理的采集失败。
     */
    private void noteChannelUnavailable(OpsMonitorEntity monitor, RuntimeException ex) {
        String message = ex.getMessage() == null || ex.getMessage().isBlank() ? ex.getClass().getSimpleName() : ex.getMessage();
        try {
            write(new SignalIngestService.LogInput(SignalSupport.XXL_JOB_TASK, channelEventId(message), SignalSupport.XXL_TASK_CHANNEL_LINE,
                    monitor.getEnvironmentCode(), SignalSupport.XXL_TASK_CHANNEL_SERVICE, null, SignalSupport.XXL_TASK_CHANNEL_TITLE, message, "ERROR",
                    SignalSupport.EVENT_CATEGORY_XXL_JOB_FAILURE, ex.getClass().getSimpleName(), null, null, null, localNow()));
        } catch (RuntimeException channelEx) {
            log.warn("XXL-JOB task signal channel event was not written. monitorId={}, errorType={}, reason={}", monitor.getId(),
                    channelEx.getClass().getSimpleName(), channelEx.getMessage());
        }
    }

    /** 通道信号的源内唯一 ID：记录时的分钟加原因的摘要。同一轮里同一条原因的几条监测配置共用一个，只留第一行。 */
    private String channelEventId(String message) {
        return "channel:" + localNow().format(ROUND_KEY) + ":" + SignalSupport.sha256(message).substring(0, 16);
    }

    private boolean enabled() {
        return sources.enabledLogCodes().contains(SignalSupport.XXL_JOB_TASK);
    }

    /** @return {读到的行数, 写入数, 重复数, 校验不通过数} */
    private int[] collect(OpsMonitorEntity monitor) {
        String name = cursorName(monitor);
        Long cursor = cursors.find(name);
        long maxId = maxLogId(monitor);
        if (cursor == null) {
            initialize(monitor, name, maxId);
            return new int[]{0, 0, 0, 0};
        }
        String database = monitor.getXxlJobDatabaseName();
        List<Map<String, Object>> rows = query(monitor, "OPS_XXL_TASK_SIGNAL_PAGE", FunctionCallService.params(
                "databaseName", database(database),
                "afterId", String.valueOf(cursor),
                "maxId", String.valueOf(maxId),
                "executorFilter", executorFilter(monitor.getExecutorAppName()),
                "limit", String.valueOf(MAX_ROWS)));
        int written = 0;
        int duplicates = 0;
        int rejected = 0;
        for (Map<String, Object> row : rows) {
            SignalIngestService.LogInput input = failure(monitor, row);
            Outcome outcome = input == null ? Outcome.REJECTED : write(input);
            if (outcome == Outcome.ACCEPTED) written++;
            else if (outcome == Outcome.DUPLICATE) duplicates++;
            else rejected++;
        }
        // 读到上限时只推进到最后一行，其余留给下一轮；否则推进到本轮开始时的最大 ID，之后写入的留给下一轮
        Long lastRead = rows.size() >= MAX_ROWS ? number(value(rows.getLast(), "logId")) : null;
        long upper = lastRead == null ? maxId : lastRead;
        if (cursors.advance(name, cursor, upper, utcNow()) != 1) {
            // 别的执行器先推进了：本轮放弃，下一轮按新水位重读，重复的行由唯一键挡住
            log.info("XXL-JOB task signal cursor was advanced by another executor, this round is dropped. monitorId={}", monitor.getId());
        }
        return new int[]{rows.size(), written, duplicates, rejected};
    }

    /** 第一次运行：以当前最大日志 ID 为基线，历史失败不回填。别的执行器先建了水位就按它的读。 */
    private void initialize(OpsMonitorEntity monitor, String name, long maxId) {
        try {
            cursors.insert(name, maxId, utcNow());
            notifier.audit("SIGNAL_XXL_TASK_CURSOR_INIT", "OPS_MONITOR", String.valueOf(monitor.getId()),
                    Map.of("database", String.valueOf(monitor.getXxlJobDatabaseName()), "lastId", maxId));
        } catch (DuplicateKeyException ignored) {
            // 别的执行器已经建了水位，下一轮按它读
        }
    }

    private long maxLogId(OpsMonitorEntity monitor) {
        List<Map<String, Object>> rows = query(monitor, "OPS_XXL_TASK_SIGNAL_MAX_ID",
                FunctionCallService.params("databaseName", database(monitor.getXxlJobDatabaseName())));
        Long maxId = rows.isEmpty() ? null : number(value(rows.getFirst(), "maxLogId"));
        return maxId == null ? 0L : maxId;
    }

    /**
     * 卡死：触发成功、超过监测配置的卡死阈值（默认 120 分钟）仍没有执行结果的日志，按任务写一行。
     * 由「XXL-JOB失败巡检」每 30 分钟对每条监测配置调用一次。
     *
     * @return 新写入的行数（重复的不算）。
     */
    public int ingestStuck(OpsMonitorEntity monitor) {
        if (!enabled()) return 0;
        Integer configured = monitor.getStaleThresholdMinutes();
        int minutes = configured == null || configured < 1 ? DEFAULT_STALE_THRESHOLD_MINUTES : configured;
        LocalDateTime staleCutoff = localNow().minusMinutes(minutes);
        List<Map<String, Object>> rows = query(monitor, "OPS_XXL_TASK_STUCK_PAGE", FunctionCallService.params(
                "databaseName", database(monitor.getXxlJobDatabaseName()),
                "staleCutoff", SQL_TIME.format(staleCutoff),
                "fromCutoff", SQL_TIME.format(staleCutoff.minusHours(STUCK_LOOKBACK_HOURS)),
                "executorFilter", executorFilter(monitor.getExecutorAppName()),
                "limit", String.valueOf(MAX_ROWS)));
        int written = 0;
        for (Map<String, Object> row : rows) {
            Long logId = number(value(row, "logId"));
            if (logId == null) continue;
            LocalDateTime triggerTime = time(value(row, "triggerTime"));
            // 消息里不写具体的触发时间：模板里的时间会被换成占位符，读起来反而不清楚；时间在 occurred_at 里
            if (write(new SignalIngestService.LogInput(SignalSupport.XXL_JOB_TASK,
                    sourceEventId(monitor, logId + ":stuck"), monitor.getBusinessLineCode(), monitor.getEnvironmentCode(),
                    service(monitor, row), null, taskTitle(row),
                    "卡死（回调丢失）：任务触发成功后超过 " + minutes + " 分钟仍没有执行结果", "ERROR",
                    SignalSupport.EVENT_CATEGORY_XXL_JOB_FAILURE, "STUCK", null, null, null,
                    triggerTime == null ? staleCutoff : triggerTime.plusMinutes(minutes))) == Outcome.ACCEPTED) {
                written++;
            }
        }
        return written;
    }

    /**
     * 静默任务：启用中但调度停摆（该跑没跑）。它没有执行日志，所以每轮巡检按任务各写一行（来源内唯一 ID 带本轮的时间键），
     * 事件靠这些行保持活跃并累计次数；不再静默后没有新行，事件按停止时间自然转已停止，不需要另外记恢复。
     * 超过 {@link #SILENT_AGGREGATE_ABOVE} 个时多半是调度器本身异常，只写一条整库事件。
     *
     * @return 新写入的行数（重复的不算）。
     */
    public int ingestSilent(OpsMonitorEntity monitor) {
        if (!enabled()) return 0;
        LocalDateTime now = localNow();
        List<Map<String, Object>> rows = query(monitor, "OPS_XXL_TASK_SILENT_PAGE", FunctionCallService.params(
                "databaseName", database(monitor.getXxlJobDatabaseName()),
                "silentGraceCutoff", SQL_TIME.format(now.minusMinutes(SILENT_GRACE_MINUTES)),
                "executorFilter", executorFilter(monitor.getExecutorAppName()),
                "limit", String.valueOf(SILENT_AGGREGATE_ABOVE + 1)));
        String round = now.format(ROUND_KEY);
        if (rows.size() > SILENT_AGGREGATE_ABOVE) {
            return write(silentInput(monitor, "jobs:s" + round, monitor.getMonitorKey(), AGGREGATE_TITLE, now,
                    "调度停摆（该跑没跑）：这个 xxl-job 库里有超过 " + SILENT_AGGREGATE_ABOVE
                            + " 个启用的任务没有按时触发，多半是调度器本身异常")) == Outcome.ACCEPTED ? 1 : 0;
        }
        int written = 0;
        for (Map<String, Object> row : rows) {
            LocalDateTime nextTrigger = time(value(row, "triggerNextTime"));
            String message = nextTrigger == null
                    ? "调度停摆（该跑没跑）：任务已启用，但没有下一次触发时间"
                    : "调度停摆（该跑没跑）：任务已启用，但下一次触发时间已过去 "
                            + Math.max(1, java.time.Duration.between(nextTrigger, now).toMinutes()) + " 分钟";
            if (write(silentInput(monitor, "job" + number(value(row, "jobId")) + ":s" + round, service(monitor, row), taskTitle(row),
                    nextTrigger == null ? now : nextTrigger.plusMinutes(SILENT_GRACE_MINUTES), message)) == Outcome.ACCEPTED) {
                written++;
            }
        }
        return written;
    }

    private SignalIngestService.LogInput silentInput(OpsMonitorEntity monitor, String suffix, String service, String title,
                                                      LocalDateTime occurredAt, String message) {
        return new SignalIngestService.LogInput(SignalSupport.XXL_JOB_TASK, sourceEventId(monitor, suffix),
                monitor.getBusinessLineCode(), monitor.getEnvironmentCode(), service, null, title, message, "ERROR",
                SignalSupport.EVENT_CATEGORY_XXL_JOB_FAILURE, "SILENT", null, null, null, occurredAt);
    }

    /**
     * 一条新失败的执行日志映射成信号行（Design 3.2）。回执里没有日志 ID 时返回 null，这一行按校验不通过处理。
     */
    private SignalIngestService.LogInput failure(OpsMonitorEntity monitor, Map<String, Object> row) {
        Long logId = number(value(row, "logId"));
        if (logId == null) {
            log.warn("XXL-JOB task signal row has no log id and is skipped. database={}, row={}",
                    monitor.getXxlJobDatabaseName(), row);
            return null;
        }
        Integer triggerCode = integer(value(row, "triggerCode"));
        Integer handleCode = integer(value(row, "handleCode"));
        LocalDateTime triggerTime = time(value(row, "triggerTime"));
        LocalDateTime handleTime = time(value(row, "handleTime"));
        boolean triggerFailed = triggerCode == null || triggerCode != 200;
        String message;
        String stack = null;
        LocalDateTime occurredAt;
        if (triggerFailed) {
            String detail = blankToNull(value(row, "triggerMsg"));
            message = "调度失败：" + (detail == null ? "调度码 " + triggerCode : detail);
            occurredAt = triggerTime;
        } else {
            String handleMsg = blankToNull(value(row, "handleMsg"));
            message = handleMsg == null ? "执行失败（代码 " + handleCode + "）" : splitExceptionLine(handleMsg);
            stack = handleMsg == null ? null : message;
            occurredAt = handleTime != null ? handleTime : triggerTime;
        }
        return new SignalIngestService.LogInput(SignalSupport.XXL_JOB_TASK, sourceEventId(monitor, logId.toString()),
                monitor.getBusinessLineCode(), monitor.getEnvironmentCode(), service(monitor, row), null, taskTitle(row), message, "ERROR",
                SignalSupport.EVENT_CATEGORY_XXL_JOB_FAILURE, null, stack, null, null,
                occurredAt == null ? localNow() : occurredAt);
    }

    private Outcome write(SignalIngestService.LogInput input) {
        try {
            return ingest.ingestLog(input).outcome() == SignalIngestService.Outcome.ACCEPTED ? Outcome.ACCEPTED : Outcome.DUPLICATE;
        } catch (IllegalArgumentException ex) {
            if (ex.getMessage() != null && ex.getMessage().startsWith("信号源")) throw new SourceUnavailable(ex.getMessage());
            // 单行数据不合口径（缺必填项等）：记下来跳过它，不让一行挡住后面的水位；计数由统一入口记
            log.warn("XXL-JOB task signal row was rejected. sourceEventId={}, reason={}", input.sourceEventId(), ex.getMessage());
            return Outcome.REJECTED;
        }
    }

    /**
     * xxl-job 把执行失败写成“任务执行异常：java.lang.XxxException: 消息”，异常类和堆栈在同一行开始。指纹解析只认从行首开始的
     * 异常类，所以在第一个异常类前断行，让它独占一行。首行本来就以异常类开头、或者没有异常类的消息原样返回。
     */
    static String splitExceptionLine(String message) {
        Matcher matcher = PREFIXED_EXCEPTION.matcher(message);
        return matcher.find() ? matcher.group(1) + "\n" + message.substring(matcher.end(1)).stripLeading() : message;
    }

    // ---- 查询与取值 ----

    private List<Map<String, Object>> query(OpsMonitorEntity monitor, String code, Map<String, String> params) {
        String sql = functionCall.render(code, params);
        List<List<Map<String, Object>>> results = functionCall.executeStatements(monitor.getBusinessLineCode(),
                monitor.getEnvironmentCode(), List.of(FunctionCallService.Statement.of(code, sql)));
        return results.isEmpty() || results.getFirst() == null ? List.of() : results.getFirst();
    }

    private static String cursorName(OpsMonitorEntity monitor) {
        return CURSOR_PREFIX + monitor.getId();
    }

    private static String sourceEventId(OpsMonitorEntity monitor, String suffix) {
        return monitor.getXxlJobDatabaseName() + ":" + suffix;
    }

    private static String taskTitle(Map<String, Object> row) {
        return SignalSupport.taskTitle(number(value(row, "jobId")), text(value(row, "jobDesc")));
    }

    /** 服务名是执行器的 app 名（系统）；关联不到执行器组时退到监测对象，保证这一行写得进去。 */
    private static String service(OpsMonitorEntity monitor, Map<String, Object> row) {
        String executor = blankToNull(value(row, "executorAppName"));
        return executor == null ? monitor.getMonitorKey() : executor;
    }

    /** 与 XxlJobMonitorCollector 同一规则：库名只允许字母、数字和下划线。 */
    private static String database(String name) {
        String normalized = name == null ? "" : name.strip();
        if (normalized.isEmpty()) throw new IllegalArgumentException("XXL-JOB 数据库名不能为空");
        if (!DATABASE_NAME.matcher(normalized).matches()) throw new IllegalArgumentException("XXL-JOB 数据库名只允许字母、数字和下划线");
        return "`" + normalized + "`";
    }

    /** 监测配置填了执行器条件时只取该执行器的任务；片段由白名单拼成，值为空串时模板原样成立。 */
    static String executorFilter(String executorAppName) {
        if (executorAppName == null || executorAppName.isBlank()) return "";
        List<String> names = Arrays.stream(executorAppName.split(",")).map(String::strip).filter(item -> !item.isEmpty()).distinct().toList();
        for (String name : names) {
            if (!EXECUTOR_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("XXL-JOB 执行器只允许字母、数字、下划线、中划线和点号");
            }
        }
        return "AND g.app_name IN (" + names.stream().map(name -> "'" + name + "'").collect(Collectors.joining(",")) + ")";
    }

    /** 字段名不分大小写地取值；回执里没有这个字段时返回 null，这一行随后按校验不通过处理。 */
    private static Object value(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) return entry.getValue();
        }
        return null;
    }

    private static Long number(Object value) {
        if (value instanceof Number number) return number.longValue();
        try {
            return value == null || String.valueOf(value).isBlank() ? null : new BigDecimal(String.valueOf(value).strip()).longValueExact();
        } catch (ArithmeticException | NumberFormatException ex) {
            return null;
        }
    }

    private static Integer integer(Object value) {
        Long parsed = number(value);
        return parsed == null || parsed > Integer.MAX_VALUE || parsed < Integer.MIN_VALUE ? null : parsed.intValue();
    }

    /** 库端本地时间；解析不了返回 null，由调用方兜底。 */
    private static LocalDateTime time(Object value) {
        if (value == null || String.valueOf(value).isBlank()) return null;
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toLocalDateTime();
        if (value instanceof LocalDateTime time) return time;
        if (value instanceof java.util.Date date) return LocalDateTime.ofInstant(date.toInstant(), ZoneOffset.systemDefault());
        try {
            return LocalDateTime.parse(String.valueOf(value).strip().replace(' ', 'T'));
        } catch (java.time.DateTimeException ex) {
            return null;
        }
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String blankToNull(Object value) {
        String text = text(value);
        return text == null || text.isBlank() ? null : text;
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /** xxl-job 库里的时间都是库端本地时间，和采集它的这台机器同口径：按本机时区换算，不看时钟对象自带的时区。 */
    private LocalDateTime localNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault());
    }
}
