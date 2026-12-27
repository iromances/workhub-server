package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalRowEntity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * REQ-8537152e 归并与分发共用的常量与小工具：状态与原因的取值、状态类信号的指纹、每日次数 JSON、时间格式。
 * 约定：信号、翻转流水、事件、批次各表的时间都是 UTC；ops_system_alert_event 的 occurred_at、created_at 是采集时的本地时间。
 */
final class SignalSupport {
    static final String LOG = "LOG";
    static final String STATE = "STATE";

    static final String ACTIVE = "ACTIVE";
    static final String STOPPED = "STOPPED";
    static final String CLOSED = "CLOSED";

    static final String REASON_NEW = "NEW";
    static final String REASON_SPIKE = "SPIKE";
    static final String REASON_RECURRENT = "RECURRENT";
    static final String REASON_HARD_SIGNAL = "HARD_SIGNAL";
    static final String REASON_STEADY = "STEADY";
    static final String REASON_KNOWN = "KNOWN";
    static final String REASON_NONE = "NONE";

    static final String CATEGORY_UNKNOWN = "UNKNOWN";
    static final String CATEGORY_NOISE = "NOISE";
    static final String CATEGORY_KNOWN_ISSUE = "KNOWN_ISSUE";

    static final String BATCH_QUEUED = "QUEUED";
    static final String BATCH_RUNNING = "RUNNING";
    static final String BATCH_REPORTED = "REPORTED";
    static final String BATCH_FAILED = "FAILED";
    static final String BATCH_CANCELLED = "CANCELLED";

    static final String RESULT_RESOLVED = "RESOLVED";
    static final String RESULT_UNRESOLVED = "UNRESOLVED";
    static final String RESULT_UNVERIFIED = "UNVERIFIED";

    static final String CURSOR_ROWS = "SIGNAL_ROW";
    static final String CURSOR_TRANSITIONS = "MONITOR_TRANSITION";

    /** xxl-job 任务失败的日志类来源（REQ-c7c6b289）：信号行的标题是任务，归并时按任务分开。 */
    static final String XXL_JOB_TASK = "XXL_JOB_TASK";
    /** xxl-job 任务失败信号行的事件分类。系统预警页固定只查另外两个分类，这些行只从信号事件详情的原始信号里看。 */
    static final String EVENT_CATEGORY_XXL_JOB_FAILURE = "XXL_JOB_FAILURE";
    /** 标题要进指纹的日志类来源：这些来源的信号按标题（任务）分开归并，其余来源的标题不进指纹。 */
    static final Pattern JOB_TITLE = Pattern.compile("^job#([0-9]+)(?:\\s|$)");
    private static final Set<String> SUBJECT_SOURCES = Set.of(XXL_JOB_TASK);
    /**
     * 采集通道不可用的事件：平台自己查不了 xxl-job 库时也要出事件，否则任务失败的监测“失明”了也没人知道。
     * 标题固定、消息是失败原因；归并后是一条事件，不按库拆，也不按失败原因拆（需求发起人 2026-12-27 看过运行结果后选定）。
     * 事件列只显示这一句，具体的失败原因在详情的代表性日志与原始信号里。
     */
    static final String XXL_TASK_CHANNEL_TITLE = "采集通道不可用";
    /** 采集通道事件的服务名：它不属于任何业务系统。 */
    static final String XXL_TASK_CHANNEL_SERVICE = "xxljob-collect";
    /** 采集通道是平台自己的事，事件记在工作台名下，不记到受影响的业务线上。 */
    static final String XXL_TASK_CHANNEL_LINE = "BL000000";

    /** 后台任务写审计时的操作人：现有调用方都是用户名，没有系统行为者的先例，这里统一定一个常量。 */
    static final String SYSTEM_ACTOR = "system";

    /** 每日次数保留的天数：慢性判定最多用到 30 天，超出部分丢弃，JSON 始终装得下 1000 个字符。 */
    static final int DAY_COUNT_RETENTION = 31;
    /** 每分钟次数保留的分钟数：激增窗口可配，留足 24 小时。 */
    static final int MINUTE_COUNT_RETENTION = 1440;

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private SignalSupport() {
    }

    static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    /** 分钟桶的键（库端本地时间）。 */
    static String minuteKey(LocalDateTime localTime) {
        return localTime.format(MINUTE);
    }

    /** 分钟桶键解析回时间；无法解析返回 null。 */
    static LocalDateTime minuteOf(String key) {
        return LocalDateTime.parse(key, MINUTE);
    }

    /** UTC 时间的日期键。 */
    static String dayKey(LocalDateTime utcTime) {
        return utcTime.format(DAY);
    }

    /** 状态类信号的指纹：监测类型加对象键，由采集端保证对象键稳定、不随部署变化。 */
    static String stateFingerprint(String monitorType, String objectKey) {
        return sha256("STATE\u0001" + monitorType + "\u0001" + objectKey);
    }

    /**
     * 这一行信号的“任务”成分：来源在按任务归并的清单里时取标题，其余为空；空白标题按没有处理。
     * 只有这里给值，所以其余来源的拼接串与以前逐字相同，指纹不变。
     */
    static String subjectOf(String source, String title) {
        if (source == null || title == null || title.isBlank() || !SUBJECT_SOURCES.contains(source)) return null;
        return title.strip();
    }

    /** 任务编号只在调度库内唯一。标题中的描述可变，只用于展示，不参与新版任务身份。 */
    static String taskSubject(SignalRowEntity row) {
        if (row == null || !XXL_JOB_TASK.equals(row.getSourceType()) || row.getTitle() == null || row.getSourceEventId() == null) return null;
        int separator = row.getSourceEventId().indexOf(':');
        if (separator <= 0 || isChannelSignal(XXL_JOB_TASK, row.getTitle())) return null;
        String db = row.getSourceEventId().substring(0, separator);
        if (XxlJobTaskSignalCollector.AGGREGATE_TITLE.equals(row.getTitle())) return db + ":pool";
        var task = JOB_TITLE.matcher(row.getTitle());
        if (!task.find()) return null;
        String kind = row.getErrorType();
        if (kind == null) kind = row.getMessage() != null && row.getMessage().startsWith("调度失败：") ? "TRIGGER_FAILED" : "EXECUTION";
        return db + ":job#" + task.group(1) + ":" + kind;
    }

    /**
     * xxl-job 任务的标题：{@code job#任务ID 任务描述}。任务 ID 在一个 xxl-job 库里稳定，描述改了不影响归类；
     * 带上它，同一执行器下描述相同的两个任务也不会混在一起。事件上显示原始标题。
     */
    static String taskTitle(Object jobId, String jobDesc) {
        String id = jobId == null ? "" : jobId.toString().strip();
        String desc = jobDesc == null ? "" : jobDesc.strip();
        return desc.isEmpty() ? "job#" + id : "job#" + id + " " + desc;
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /** 这一行信号是不是 xxl-job 采集通道不可用（而不是某个业务任务失败）：来源是任务失败，标题是固定的那一句。 */
    static boolean isChannelSignal(String source, String title) {
        return XXL_JOB_TASK.equals(source) && XXL_TASK_CHANNEL_TITLE.equals(title);
    }

    /** 这个事件是不是 xxl-job 采集通道不可用（而不是某个业务任务失败）。 */
    static boolean isTaskChannelIncident(SignalIncidentEntity incident) {
        return incident != null && isChannelSignal(incident.getSourceCode(), incident.getLoggerName());
    }

    /**
     * 参与指纹与消息模板的消息：采集通道不可用的信号换成标题本身，所以不管什么原因都归进同一条事件；
     * 消息模板与任务位相同，事件列就只显示「采集通道不可用」（页面对相同的描述不重复），原因仍在信号行上，
     * 归并时写进事件的代表性消息。其余来源原样返回。
     */
    static String fingerprintMessage(String source, String title, String message) {
        return isChannelSignal(source, title) ? XXL_TASK_CHANNEL_TITLE : message;
    }

    /** 把一批新的计数并入 JSON 计数表，只保留最新一个键之前 retention 个分钟内的键。 */
    static String mergeCounts(String json, Map<String, Long> additions, java.util.function.Function<String, LocalDateTime> keyTime, int retention) {
        Map<String, Long> counts = parseCounts(json);
        additions.forEach((key, value) -> counts.merge(key, value, Long::sum));
        LocalDateTime newest = null;
        for (String key : counts.keySet()) {
            LocalDateTime time = keyTime.apply(key);
            if (time != null && (newest == null || time.isAfter(newest))) newest = time;
        }
        if (newest != null) {
            LocalDateTime cutoff = newest.minusMinutes(retention);
            counts.keySet().removeIf(key -> {
                LocalDateTime time = keyTime.apply(key);
                return time != null && time.isBefore(cutoff);
            });
        }
        return toJson(counts);
    }

    /** 简单的 JSON 对象读写：键都是数字串或日期串，值都是整数。 */
    static Map<String, Long> parseCounts(String json) {
        Map<String, Long> counts = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return counts;
        String body = json.strip();
        if (body.startsWith("{")) body = body.substring(1);
        if (body.endsWith("}")) body = body.substring(0, body.length() - 1);
        for (String pair : body.split(",")) {
            int colon = pair.indexOf(':');
            if (colon <= 0) continue;
            String key = pair.substring(0, colon).strip().replace("\"", "");
            String value = pair.substring(colon + 1).strip();
            if (key.isEmpty() || value.isEmpty()) continue;
            try {
                counts.put(key, Long.parseLong(value));
            } catch (NumberFormatException ignored) {
                // 坏掉的键直接丢掉，不让一行计数拖垮整轮归并
            }
        }
        return counts;
    }

    static String toJson(Map<String, Long> counts) {
        StringBuilder text = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Long> entry : counts.entrySet()) {
            if (!first) text.append(',');
            first = false;
            text.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
        }
        return text.append('}').toString();
    }

    static String abbreviate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }

    static String blankToNull(String value) {
        if (value == null) return null;
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * 这个事件段是不是「回来的问题」（v1.14）：日志类，而且上一个事件段在本段开始前不久才结束。回来的问题不再按停止时间切碎，
     * 每一段都按「复发停止时间」判断，一天里后来的出现都累加进同一段。判定只看本段开始时的样子，不随时间变。
     */
    static boolean cameBack(SignalIncidentEntity incident, SignalIncidentEntity previous, int recurringStopMinutes) {
        if (incident == null || previous == null || CATEGORY_NOISE.equals(previous.getDisposition()) || !LOG.equals(incident.getSignalType()) || recurringStopMinutes <= 0) return false;
        if (incident.getFirstSeenAt() == null || previous.getLastSeenAt() == null) return false;
        return !previous.getLastSeenAt().isBefore(incident.getFirstSeenAt().minusMinutes(recurringStopMinutes));
    }
}
