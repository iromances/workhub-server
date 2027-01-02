package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.NotifyPolicyMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.NotifyPolicyRequest;
import cn.aslight.workhub.model.ops.NotifyPolicyResponse;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * REQ-8537152e 通报策略：按业务线（或「全部业务线」）、环境（或「全部环境」）、级别配置渠道、处置时限与 P0 超时提醒间隔。
 * 查找时沿四档范围从具体到宽泛回退，见 {@link PatrolScopes}。处置目标与 P0 提醒间隔独立。
 */
@Service
public class NotifyPolicyService {
    private static final Set<String> SEVERITIES = Set.of("P0", "P1", "P2", "P3");
    private static final Set<String> CHANNELS = Set.of("INBOX", "WECOM");

    private static final String TARGET = "NOTIFY_POLICY";

    private final NotifyPolicyMapper policies;
    private final BusinessLineMapper businessLines;
    private final Clock clock;
    /** 修改审计：每次增删改记修改人、时间、旧值与新值；单元测试里不接。 */
    @Autowired(required = false)
    private PatrolConfigAudit audit;

    @Autowired
    public NotifyPolicyService(NotifyPolicyMapper policies, BusinessLineMapper businessLines) {
        this(policies, businessLines, Clock.systemUTC());
    }

    NotifyPolicyService(NotifyPolicyMapper policies, BusinessLineMapper businessLines, Clock clock) {
        this.policies = policies;
        this.businessLines = businessLines;
        this.clock = clock;
    }

    public List<NotifyPolicyResponse> list(String businessLineCode) {
        Map<String, String> lineNames = lineNames();
        return policies.list(businessLineCode == null ? null : businessLineCode.trim()).stream()
                .map(entity -> toResponse(entity, lineNames))
                .toList();
    }

    @Transactional
    public NotifyPolicyResponse create(NotifyPolicyRequest request, String operator) {
        String lineCode = requireScopeLine(request.businessLineCode());
        String severity = requireSeverity(request.severity());
        String environmentCode = OncallRosterService.normalizeEnvironment(request.environmentCode());
        String channels = requireChannels(severity, request.channels());
        requireMinutes(request.respondMinutes(), "响应时限");
        requireMinutes(request.resolveMinutes(), "解决时限");
        requireHours(request.suppressHours());
        requireAvailable(null, lineCode, environmentCode, severity);
        LocalDateTime now = now();
        NotifyPolicyEntity entity = new NotifyPolicyEntity();
        entity.setBusinessLineCode(lineCode);
        entity.setEnvironmentCode(environmentCode);
        entity.setSeverity(severity);
        entity.setChannels(channels);
        entity.setRespondMinutes(request.respondMinutes());
        entity.setResolveMinutes(request.resolveMinutes());
        entity.setSuppressHours(request.suppressHours());
        applyTargets(entity, request);
        entity.setCreatedBy(operator);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        policies.insert(entity);
        NotifyPolicyEntity saved = requireEntity(entity.getId());
        record(operator, "CREATE", saved.getId(), null, saved);
        return toResponse(saved, lineNames());
    }

    /**
     * 渠道与时限每次都校验；业务线、环境、级别也可以改。业务线只在改动时校验是否仍启用——策略所在的那条业务线后来停用了，这条策略照常能改。
     * 业务线、环境、级别是唯一键，改成与另一条策略都相同会被拒绝。
     */
    @Transactional
    public NotifyPolicyResponse update(Long id, NotifyPolicyRequest request, String operator) {
        NotifyPolicyEntity entity = requireEntity(id);
        String before = snapshot(entity);
        boolean lineChanged = !entity.getBusinessLineCode().equals(trimToNull(request.businessLineCode()));
        String lineCode = lineChanged ? requireScopeLine(request.businessLineCode()) : entity.getBusinessLineCode();
        String severity = requireSeverity(request.severity());
        String environmentCode = OncallRosterService.normalizeEnvironment(request.environmentCode());
        requireMinutes(request.respondMinutes(), "响应时限");
        requireMinutes(request.resolveMinutes(), "解决时限");
        requireHours(request.suppressHours());
        requireAvailable(id, lineCode, environmentCode, severity);
        entity.setBusinessLineCode(lineCode);
        entity.setEnvironmentCode(environmentCode);
        entity.setSeverity(severity);
        entity.setChannels(requireChannels(severity, request.channels()));
        entity.setRespondMinutes(request.respondMinutes());
        entity.setResolveMinutes(request.resolveMinutes());
        entity.setSuppressHours(request.suppressHours());
        applyTargets(entity, request);
        entity.setUpdatedAt(now());
        if (policies.update(entity) != 1) {
            throw new IllegalArgumentException("通报策略已被删除，请刷新后重试");
        }
        NotifyPolicyEntity saved = requireEntity(id);
        record(operator, "UPDATE", id, before, saved);
        return toResponse(saved, lineNames());
    }

    @Transactional
    public void delete(Long id, String operator) {
        NotifyPolicyEntity entity = requireEntity(id);
        if (policies.delete(id) != 1) {
            throw new IllegalArgumentException("通报策略不存在: " + id);
        }
        record(operator, "DELETE", id, snapshot(entity), null);
    }

    private String snapshot(Object entity) {
        return audit == null ? null : audit.snapshot(entity);
    }

    private void record(String operator, String action, Long id, Object before, Object after) {
        if (audit != null) audit.record(operator, action, TARGET, id, snapshot(before), snapshot(after));
    }

    /**
     * 某业务线在某环境下某个级别实际生效的策略：沿四档范围取第一条命中的（Design §8.1），都没有返回 null。
     * 环境与级别大小写不敏感。
     */
    public NotifyPolicyEntity resolve(String businessLineCode, String environmentCode, String severity) {
        String level = severity == null ? null : severity.trim().toUpperCase(Locale.ROOT);
        if (level == null) return null;
        for (PatrolScopes.Scope scope : PatrolScopes.candidates(businessLineCode, environmentCode)) {
            NotifyPolicyEntity policy = policies.find(scope.line(), scope.environment(), level);
            if (policy != null) return policy;
        }
        return null;
    }

    /** 逗号分隔的渠道串转为列表；存量为空时至少按站内信处理。 */
    public static List<String> channels(NotifyPolicyEntity entity) {
        List<String> parsed = Arrays.stream(entity.getChannels().split(","))
                .map(String::trim).map(channel -> channel.toUpperCase(Locale.ROOT))
                .filter(channel -> !channel.isEmpty()).distinct().toList();
        return parsed.isEmpty() ? List.of("INBOX") : parsed;
    }

    private NotifyPolicyEntity requireEntity(Long id) {
        NotifyPolicyEntity entity = policies.findById(id);
        if (entity == null) throw new IllegalArgumentException("通报策略不存在: " + id);
        return entity;
    }

    private NotifyPolicyResponse toResponse(NotifyPolicyEntity entity, Map<String, String> lineNames) {
        return new NotifyPolicyResponse(entity.getId(), entity.getBusinessLineCode(),
                PatrolScopes.displayName(entity.getBusinessLineCode(), lineNames.get(entity.getBusinessLineCode())),
                entity.getEnvironmentCode(), entity.getSeverity(), channels(entity),
                entity.getRespondMinutes(), entity.getResolveMinutes(), entity.getSuppressHours(),
                entity.getCreatedBy(), entity.getCreatedAt(), entity.getUpdatedAt(),
                entity.getTargetType(), entity.getProgressMinutes(), entity.getCalendarVersion(), entity.getPolicyVersion(),
                entity.getOverdueReminderMinutes());
    }

    /** 配置可以用的业务线编码：「全部业务线」，或一条存在且启用的业务线。 */
    private String requireScopeLine(String code) {
        String normalized = trimToNull(code);
        if (normalized == null) throw new IllegalArgumentException("业务线编码不能为空");
        if (PatrolScopes.isAllLine(normalized)) return normalized;
        return requireEnabledBusinessLine(normalized).getBusinessLineCode();
    }

    /** 唯一键（业务线、环境、级别）已被另一条策略占用时拒绝；id 是正在修改的那条，新增时传 null。 */
    private void requireAvailable(Long id, String lineCode, String environmentCode, String severity) {
        NotifyPolicyEntity taken = policies.find(lineCode, environmentCode, severity);
        if (taken != null && !taken.getId().equals(id)) {
            throw new IllegalArgumentException(PatrolScopes.label(lineCode) + "在该环境下已配置" + severity + "的通报策略");
        }
    }

    private BusinessLineEntity requireEnabledBusinessLine(String code) {
        String normalized = trimToNull(code);
        if (normalized == null) throw new IllegalArgumentException("业务线编码不能为空");
        BusinessLineEntity entity = businessLines.findByCode(normalized);
        if (entity == null || !Boolean.TRUE.equals(entity.getEnabled())) {
            throw new IllegalArgumentException("业务线不存在或未启用: " + normalized);
        }
        return entity;
    }

    private static String requireSeverity(String severity) {
        String normalized = severity == null ? "" : severity.trim().toUpperCase(Locale.ROOT);
        if (!SEVERITIES.contains(normalized)) throw new IllegalArgumentException("级别只能是 P0 至 P3");
        return normalized;
    }

    private static String requireChannels(String severity, List<String> requested) {
        if (requested == null || requested.isEmpty()) throw new IllegalArgumentException("通报渠道不能为空");
        Set<String> accepted = new LinkedHashSet<>();
        for (String channel : requested) {
            String normalized = channel == null ? "" : channel.trim().toUpperCase(Locale.ROOT);
            if (!CHANNELS.contains(normalized)) throw new IllegalArgumentException("不支持的通报渠道: " + channel);
            accepted.add(normalized);
        }
        if ("P3".equals(severity) && !accepted.contains("INBOX")) {
            throw new IllegalArgumentException("P3 改进需选择站内信");
        }
        return String.join(",", accepted);
    }

    private static void applyTargets(NotifyPolicyEntity entity, NotifyPolicyRequest request) {
        if (request.targetType() != null && !Set.of("CONTROL", "FIX", "SUBMIT", "PLAN").contains(request.targetType())) {
            throw new IllegalArgumentException("目标类型不合法");
        }
        if (request.progressMinutes() != null && (request.progressMinutes() < 1 || request.progressMinutes() > 1440)) {
            throw new IllegalArgumentException("进度周期应在 1 至 1440 分钟之间");
        }
        if (request.calendarVersion() != null && !"CN-2026".equals(request.calendarVersion())) {
            throw new IllegalArgumentException("工作日历未确认");
        }
        entity.setTargetType(request.targetType());
        // 保留 JSON 原始数值到校验完成，避免小数反序列化为 Integer 时直接截断。
        Number reminder = request.overdueReminderMinutes();
        if (reminder != null && (reminder.doubleValue() != reminder.intValue()
                || reminder.intValue() < 1 || reminder.intValue() > 1440)) {
            throw new IllegalArgumentException("超时提醒间隔应为 1 至 1440 分钟");
        }
        entity.setOverdueReminderMinutes("P0".equals(entity.getSeverity()) && reminder != null ? reminder.intValue() : null);
        entity.setProgressMinutes(request.progressMinutes());
        entity.setCalendarVersion(request.calendarVersion());
    }

    private static void requireMinutes(Integer minutes, String label) {
        if (minutes != null && (minutes < 1 || minutes > 44640)) {
            throw new IllegalArgumentException(label + "必须在 1 到 44640 分钟之间");
        }
    }

    private static void requireHours(Integer hours) {
        if (hours != null && (hours < 1 || hours > 2160)) {
            throw new IllegalArgumentException("静默小时数必须在 1 到 2160 之间");
        }
    }

    private Map<String, String> lineNames() {
        return businessLines.findAll(null).stream()
                .collect(Collectors.toMap(BusinessLineEntity::getBusinessLineCode, BusinessLineEntity::getBusinessLineName, (a, b) -> a));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
