package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.OncallRosterMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.OncallRosterEntity;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.OncallRosterRequest;
import cn.aslight.workhub.model.ops.OncallRosterResponse;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * REQ-8537152e 值班与责任表：按业务线（或「全部业务线」）与环境（或「全部环境」）配置主值班、备值班、开发负责人、业务负责人。
 * 查找时沿四档范围从具体到宽泛回退，见 {@link PatrolScopes}；按角色分别回退，不合并。第一版是静态配置，不做日历轮班。
 */
@Service
public class OncallRosterService {
    /** 表示“全部环境”的环境编码。 */
    public static final String ALL_ENVIRONMENTS = "";

    private static final String TARGET = "ONCALL_ROSTER";

    private final OncallRosterMapper roster;
    private final BusinessLineMapper businessLines;
    private final UserMapper users;
    private final ClosedLoopSwitches switches;
    private final Clock clock;
    /** 修改审计：每次增删改记修改人、时间、旧值与新值；单元测试里不接。 */
    @Autowired(required = false)
    private PatrolConfigAudit audit;

    @Autowired
    public OncallRosterService(OncallRosterMapper roster, BusinessLineMapper businessLines, UserMapper users,
                               ClosedLoopSwitches switches) {
        this(roster, businessLines, users, switches, Clock.systemUTC());
    }

    OncallRosterService(OncallRosterMapper roster, BusinessLineMapper businessLines, UserMapper users,
                        ClosedLoopSwitches switches, Clock clock) {
        this.roster = roster;
        this.businessLines = businessLines;
        this.users = users;
        this.switches = switches;
        this.clock = clock;
    }

    /** 值班表与通报策略表单的下拉：启用的业务线及其支持的环境、平台活跃用户，以及通报策略的默认静默小时数。 */
    public PatrolConfigOptions options() {
        return new PatrolConfigOptions(
                businessLines(),
                users.findActiveUsers().stream()
                        .filter(user -> user.userName() != null)
                        .map(user -> new PatrolConfigOptions.UserOption(user.userName(), user.displayName()))
                        .toList(),
                switches.defaultSuppressHours());
    }

    /** 启用的业务线及其支持的环境：各配置下拉的来源，也是信号配置把「全部业务线」展开成具体范围的依据。 */
    public List<PatrolConfigOptions.BusinessLineOption> businessLines() {
        return businessLines.findAll(null).stream()
                .filter(line -> Boolean.TRUE.equals(line.getEnabled()) && line.getBusinessLineCode() != null)
                .map(line -> new PatrolConfigOptions.BusinessLineOption(line.getBusinessLineCode(),
                        line.getBusinessLineName() == null ? line.getBusinessLineCode() : line.getBusinessLineName(),
                        environments(line.getSupportedEnvironments())))
                .toList();
    }

    public List<OncallRosterResponse> list(String businessLineCode) {
        Map<String, String> lineNames = lineNames();
        Map<String, String> displayNames = displayNames();
        return roster.list(businessLineCode == null ? null : businessLineCode.trim()).stream()
                .map(entity -> toResponse(entity, lineNames, displayNames))
                .toList();
    }

    @Transactional
    public OncallRosterResponse create(OncallRosterRequest request, String operator) {
        String lineCode = requireScopeLine(request.businessLineCode());
        OncallRole role = OncallRole.parse(request.role());
        String userName = requireActiveUser(request.userName());
        String environmentCode = normalizeEnvironment(request.environmentCode());
        requireAvailable(null, lineCode, environmentCode, role, userName);
        LocalDateTime now = now();
        OncallRosterEntity entity = new OncallRosterEntity();
        entity.setBusinessLineCode(lineCode);
        entity.setEnvironmentCode(environmentCode);
        entity.setRole(role.name());
        entity.setUserName(userName);
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setRemark(trimToNull(request.remark()));
        entity.setCreatedBy(operator);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        roster.insert(entity);
        OncallRosterEntity saved = requireEntity(entity.getId());
        record(operator, "CREATE", saved.getId(), null, saved);
        return toResponse(saved, lineNames(), displayNames());
    }

    /**
     * 六项都可以改。角色与用户每次都校验；业务线只在改动时校验是否仍启用——记录所在的那条业务线后来停用了，这条记录照常能改。
     * 业务线、环境、角色、用户是唯一键，改成与另一条记录都相同会被拒绝。
     */
    @Transactional
    public OncallRosterResponse update(Long id, OncallRosterRequest request, String operator) {
        OncallRosterEntity entity = requireEntity(id);
        String before = snapshot(entity);
        boolean lineChanged = !entity.getBusinessLineCode().equals(trimToNull(request.businessLineCode()));
        String lineCode = lineChanged ? requireScopeLine(request.businessLineCode()) : entity.getBusinessLineCode();
        OncallRole role = OncallRole.parse(request.role());
        String userName = requireActiveUser(request.userName());
        String environmentCode = normalizeEnvironment(request.environmentCode());
        requireAvailable(id, lineCode, environmentCode, role, userName);
        entity.setBusinessLineCode(lineCode);
        entity.setEnvironmentCode(environmentCode);
        entity.setRole(role.name());
        entity.setUserName(userName);
        entity.setEnabled(request.enabled() == null ? entity.getEnabled() : request.enabled());
        entity.setRemark(trimToNull(request.remark()));
        entity.setUpdatedAt(now());
        if (roster.update(entity) != 1) {
            throw new IllegalArgumentException("值班记录已被删除，请刷新后重试");
        }
        OncallRosterEntity saved = requireEntity(id);
        record(operator, "UPDATE", id, before, saved);
        return toResponse(saved, lineNames(), displayNames());
    }

    @Transactional
    public void delete(Long id, String operator) {
        OncallRosterEntity entity = requireEntity(id);
        if (roster.delete(id) != 1) {
            throw new IllegalArgumentException("值班记录不存在: " + id);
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
     * 某业务线在某环境某角色下的启用值班人。沿四档范围找第一个配了人的范围（Design §8.1）：该环境没有时退回全部环境，
     * 业务线没有时退回全部业务线。按角色分别回退，不合并。返回的用户名已去重、保持先后。
     */
    public List<String> resolve(String businessLineCode, String environmentCode, OncallRole role) {
        for (PatrolScopes.Scope scope : PatrolScopes.candidates(businessLineCode, environmentCode)) {
            List<String> names = names(roster.listEnabled(scope.line(), scope.environment(), role.name()));
            if (!names.isEmpty()) return names;
        }
        return List.of();
    }

    private List<String> names(List<OncallRosterEntity> entities) {
        return entities.stream().map(OncallRosterEntity::getUserName)
                .filter(Objects::nonNull).distinct().toList();
    }

    private OncallRosterResponse requireResponse(Long id) {
        return toResponse(requireEntity(id), lineNames(), displayNames());
    }

    private OncallRosterEntity requireEntity(Long id) {
        OncallRosterEntity entity = roster.findById(id);
        if (entity == null) throw new IllegalArgumentException("值班记录不存在: " + id);
        return entity;
    }

    private OncallRosterResponse toResponse(OncallRosterEntity entity, Map<String, String> lineNames,
                                            Map<String, String> displayNames) {
        OncallRole role = OncallRole.parse(entity.getRole());
        return new OncallRosterResponse(entity.getId(), entity.getBusinessLineCode(),
                PatrolScopes.displayName(entity.getBusinessLineCode(), lineNames.get(entity.getBusinessLineCode())),
                entity.getEnvironmentCode(), role.name(), role.label(), entity.getUserName(),
                displayNames.getOrDefault(entity.getUserName(), entity.getUserName()),
                Boolean.TRUE.equals(entity.getEnabled()), entity.getRemark(), entity.getCreatedBy(),
                entity.getCreatedAt(), entity.getUpdatedAt());
    }

    /** 配置可以用的业务线编码：「全部业务线」，或一条存在且启用的业务线。 */
    private String requireScopeLine(String code) {
        String normalized = trimToNull(code);
        if (normalized == null) throw new IllegalArgumentException("业务线编码不能为空");
        if (PatrolScopes.isAllLine(normalized)) return normalized;
        return requireEnabledBusinessLine(normalized).getBusinessLineCode();
    }

    /** 唯一键（业务线、环境、角色、用户）已被另一条记录占用时拒绝；id 是正在修改的那条，新增时传 null。 */
    private void requireAvailable(Long id, String lineCode, String environmentCode, OncallRole role, String userName) {
        OncallRosterEntity taken = roster.findByScopeRoleUser(lineCode, environmentCode, role.name(), userName);
        if (taken != null && !taken.getId().equals(id)) {
            throw new IllegalArgumentException("该用户已是" + PatrolScopes.label(lineCode) + "在该环境下的" + role.label());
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

    private String requireActiveUser(String userName) {
        String normalized = trimToNull(userName);
        if (normalized == null) throw new IllegalArgumentException("用户不能为空");
        boolean active = users.findActiveUsers().stream()
                .anyMatch(user -> normalized.equals(user.userName()));
        if (!active) throw new IllegalArgumentException("平台用户不存在或未启用: " + normalized);
        return normalized;
    }

    /** 业务线支持的环境是逗号分隔的文本（如 TEST,PROD），转成大写去重的列表；未配置时为空列表。 */
    static List<String> environments(String supportedEnvironments) {
        if (supportedEnvironments == null) return List.of();
        return Arrays.stream(supportedEnvironments.split(","))
                .map(OncallRosterService::normalizeEnvironment)
                .filter(code -> !ALL_ENVIRONMENTS.equals(code))
                .distinct()
                .toList();
    }

    /** 环境编码统一大写；为空表示全部环境。 */
    public static String normalizeEnvironment(String environmentCode) {
        String trimmed = trimToNull(environmentCode);
        return trimmed == null ? ALL_ENVIRONMENTS : trimmed.toUpperCase(Locale.ROOT);
    }

    private Map<String, String> lineNames() {
        return businessLines.findAll(null).stream()
                .collect(Collectors.toMap(BusinessLineEntity::getBusinessLineCode, BusinessLineEntity::getBusinessLineName, (a, b) -> a));
    }

    private Map<String, String> displayNames() {
        return users.findActiveUsers().stream()
                .filter(user -> user.userName() != null)
                .collect(Collectors.toMap(UserOptionResponse::userName, user -> user.displayName() == null ? user.userName() : user.displayName(), (a, b) -> a));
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
