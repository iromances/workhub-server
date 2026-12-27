package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.signal.MonitorStatusTransitionMapper;
import cn.aslight.workhub.dao.ops.signal.SignalRowMapper;
import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import cn.aslight.workhub.model.ops.signal.SignalRowEntity;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Locale;

/**
 * 统一信号接入入口（REQ-8537152e，[信号接入契约]）。采集器调用这里，不直接写表：
 * 日志类写 {@code ops_system_alert_event}（source_type 填来源编码，必须带源内唯一 ID），状态类写翻转流水。
 * ELK 的现有采集任务保持原有写入路径，不经过这里。
 *
 * <p>幂等：同一个源内唯一 ID 重复写入被唯一键拒绝，采集器可以放心重试。
 * 时间：occurredAt 与采集器的口径一致，是事件实际发生的本地时间（与 ELK 采集写入的一致）；新表里的时间都是 UTC。
 */
@Service
public class SignalIngestService {
    public enum Outcome { ACCEPTED, DUPLICATE }

    /** 一次写入的结果；被拒绝时 id 为空并带原因（抛参数异常），重复时 reason 为 DUPLICATE。 */
    public record Result(Outcome outcome, Long id, String reason) {
    }

    /**
     * 日志类信号。必填：来源编码、源内唯一 ID、业务线、环境、服务名、标题或消息、发生时间；其余可选。
     * 超过列宽的内容会被截断。
     */
    public record LogInput(String sourceCode, String sourceEventId, String businessLineCode, String environmentCode,
                           String serviceName, String subsystemName, String title, String message, String logLevel,
                           String eventCategory, String errorType, String stackTrace, String traceId, String requestId,
                           LocalDateTime occurredAt) {
    }

    /** 状态类信号的一次翻转。必填：来源编码、监测类型、对象键、业务线、环境、新状态；原状态由平台按上一次翻转补上。 */
    public record TransitionInput(String sourceCode, String monitorType, Long monitorId, String objectKey,
                                  String businessLineCode, String environmentCode, String toStatus, String message,
                                  LocalDateTime occurredAt) {
    }

    private final SignalRowMapper rows;
    private final MonitorStatusTransitionMapper transitions;
    private final SignalSourceService sources;

    public SignalIngestService(SignalRowMapper rows, MonitorStatusTransitionMapper transitions, SignalSourceService sources) {
        this.rows = rows;
        this.transitions = transitions;
        this.sources = sources;
    }

    @Transactional
    public Result ingestLog(LogInput input) {
        String code = sources.requireWritable(input.sourceCode(), SignalSourceService.LOG).getSourceCode();
        try {
            validateScope(input.businessLineCode(), input.environmentCode());
            require(input.sourceEventId(), "源内唯一 ID");
            require(input.serviceName(), "服务名");
            if (isBlank(input.title()) && isBlank(input.message())) throw new IllegalArgumentException("标题与消息不能都为空");
            require(input.occurredAt(), "发生时间");
            SignalRowEntity row = new SignalRowEntity();
            row.setBusinessLineCode(abbreviate(input.businessLineCode().strip(), 128));
            row.setEnvironmentCode(abbreviate(input.environmentCode().strip().toUpperCase(Locale.ROOT), 64));
            row.setServiceName(abbreviate(input.serviceName().strip(), 128));
            row.setSubsystemName(abbreviateOrNull(input.subsystemName(), 128));
            row.setTitle(abbreviateOrNull(input.title(), 255));
            row.setMessage(abbreviateOrNull(input.message(), 8000));
            row.setLogLevel(isBlank(input.logLevel()) ? "ERROR" : abbreviate(input.logLevel().strip().toUpperCase(Locale.ROOT), 32));
            row.setEventCategory(isBlank(input.eventCategory()) ? "SYSTEM_ERROR" : abbreviate(input.eventCategory().strip().toUpperCase(Locale.ROOT), 32));
            row.setErrorType(abbreviateOrNull(input.errorType(), 255));
            row.setStackTrace(abbreviateOrNull(input.stackTrace(), 100000));
            row.setTraceId(abbreviateOrNull(input.traceId(), 128));
            row.setRequestId(abbreviateOrNull(input.requestId(), 128));
            row.setOccurredAt(input.occurredAt());
            row.setSourceType(code);
            row.setSourceEventId(abbreviate(input.sourceEventId().strip(), 64));
            // created_at 与 ELK 采集的口径一致：库端本地时间的当前时间
            row.setCreatedAt(LocalDateTime.now());
            rows.insert(row);
            sources.countAccepted(code);
            return new Result(Outcome.ACCEPTED, row.getId(), null);
        } catch (DuplicateKeyException ex) {
            sources.countDuplicate(code);
            return new Result(Outcome.DUPLICATE, null, "源内唯一 ID 重复，已忽略");
        } catch (IllegalArgumentException ex) {
            sources.countRejected(code);
            throw ex;
        }
    }

    @Transactional
    public Result recordTransition(TransitionInput input) {
        var entity = sources.requireWritable(input.sourceCode(), SignalSourceService.STATE);
        String code = entity.getSourceCode();
        try {
            validateScope(input.businessLineCode(), input.environmentCode());
            require(input.monitorType(), "监测类型");
            require(input.objectKey(), "对象键");
            require(input.toStatus(), "新状态");
            String toStatus = input.toStatus().strip().toUpperCase(Locale.ROOT);
            if ("SERVICE".equals(code)) {
                // 区分目标明确不可用与采集器未能完成检查。未知、超时和缺测都不能当作健康。
                toStatus = switch (toStatus) {
                    case "DOWN", "UNAVAILABLE" -> "ERROR";
                    case "AVAILABLE" -> "UP";
                    default -> toStatus;
                };
            }
            LocalDateTime occurredAt = input.occurredAt() == null ? LocalDateTime.now(java.time.ZoneOffset.UTC) : input.occurredAt();
            occurredAt = occurredAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            // 相同状态保留第二次检查的时间，不重复写翻转行。
            MonitorStatusTransitionEntity latest = transitions.findLatest(
                    abbreviate(input.businessLineCode().strip(), 32), abbreviate(input.environmentCode().strip().toUpperCase(Locale.ROOT), 64),
                    abbreviate(input.monitorType().strip(), 32), abbreviate(input.objectKey().strip(), 200));
            if (latest != null && latest.getOccurredAt() != null && occurredAt.isBefore(
                    latest.getConfirmedAt() == null ? latest.getOccurredAt() : latest.getConfirmedAt())) {
                sources.countDuplicate(code);
                return new Result(Outcome.DUPLICATE, latest.getId(), "早于当前状态的历史翻转，已忽略");
            }
            if (latest != null && toStatus.equals(latest.getToStatus())) {
                if (latest.getConfirmedAt() == null && !MonitorStatusService.CHECK_FAILED.equals(toStatus)) {
                    transitions.confirm(latest.getId(), occurredAt);
                }
                sources.countDuplicate(code);
                return new Result(Outcome.DUPLICATE, latest.getId(), "状态没有变化，不写翻转流水");
            }
            MonitorStatusTransitionEntity row = new MonitorStatusTransitionEntity();
            row.setMonitorType(abbreviate(input.monitorType().strip(), 32));
            row.setMonitorId(input.monitorId());
            row.setObjectKey(abbreviate(input.objectKey().strip(), 200));
            row.setBusinessLineCode(abbreviate(input.businessLineCode().strip(), 32));
            row.setEnvironmentCode(abbreviate(input.environmentCode().strip().toUpperCase(Locale.ROOT), 64));
            row.setFromStatus(latest == null ? null : latest.getToStatus());
            row.setToStatus(toStatus);
            row.setMessage(abbreviateOrNull(input.message(), 1000));
            row.setOccurredAt(occurredAt);
            row.setCreatedAt(LocalDateTime.now(java.time.ZoneOffset.UTC));
            transitions.insert(row);
            sources.countAccepted(code);
            return new Result(Outcome.ACCEPTED, row.getId(), null);
        } catch (IllegalArgumentException ex) {
            sources.countRejected(code);
            throw ex;
        }
    }

    /** 映射不到业务线或环境的信号不入库；计数由调用方的 catch 统一记，这里不重复记。 */
    private static void validateScope(String businessLineCode, String environmentCode) {
        require(businessLineCode, "业务线");
        require(environmentCode, "环境");
    }

    private static void require(Object value, String label) {
        if (value == null || isBlank(value.toString())) throw new IllegalArgumentException(label + "不能为空，信号不入库");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String abbreviateOrNull(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String stripped = value.strip();
        return stripped.length() <= max ? stripped : stripped.substring(0, max);
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

}
