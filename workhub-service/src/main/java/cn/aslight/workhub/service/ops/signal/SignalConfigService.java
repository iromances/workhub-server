package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ops.signal.SignalConfigMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.signal.SignalConfigEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.service.ops.OncallRosterService;
import cn.aslight.workhub.service.ops.PatrolScopes;
import cn.aslight.workhub.service.system.SystemAuditService;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * 信号配置（REQ-8537152e）：是否启用、接收批次的巡检员工、直通开关，以及分流与分发用到的全部参数。
 * 配置可以针对一条业务线，也可以针对全部业务线；查找时沿四档范围回退（{@link PatrolScopes}），表内留空的值先沿用更宽的配置行，
 * 再取 {@link SignalDefaults} 的默认值。归并任务每轮扫描都重新读取，页面修改后无需重启。
 * 每次修改记录修改人、时间、旧值与新值到操作审计。
 */
@Service
public class SignalConfigService {
    /** 批大小上限的可配范围。 */
    static final int MIN_BATCH_SIZE = 1;
    static final int MAX_BATCH_SIZE = 20;
    /** 每线会话位的可配范围。 */
    static final int MIN_LINE_SLOTS = 1;
    static final int MAX_LINE_SLOTS = 3;

    private final SignalConfigMapper configs;
    private final SignalDefaults defaults;
    private final AgentMapper agents;
    private final OncallRosterService roster;
    private final SystemAuditService audit;
    private final ObjectMapper json;

    public SignalConfigService(SignalConfigMapper configs, SignalDefaults defaults, AgentMapper agents,
                               OncallRosterService roster, SystemAuditService audit, ObjectMapper json) {
        this.configs = configs;
        this.defaults = defaults;
        this.agents = agents;
        this.roster = roster;
        this.audit = audit;
        this.json = json;
    }

    /** 一条业务线实际生效的设置：启不启用、派给谁、直通开关、参数。 */
    public record Resolved(String businessLineCode, String environmentCode, boolean enabled, String agentId,
                           boolean directNotifyEnabled, SignalModels.SignalParams params) {
    }

    /** 某业务线在某环境下的配置行，没有返回 null。 */
    public SignalConfigEntity find(String businessLineCode, String environmentCode) {
        return configs.find(businessLineCode, environmentCode);
    }

    /** 全部配置行（含未启用的），供归并任务按业务线取各自的停止时间。 */
    public List<SignalConfigEntity> entities() {
        return configs.list();
    }

    /** 全部配置（含未启用的），供页面展示。 */
    public List<SignalModels.SignalConfigResponse> list() {
        Map<String, SignalConfigEntity> index = index();
        return configs.list().stream().map(entity -> toResponse(entity, index)).toList();
    }

    public SignalModels.SignalConfigResponse get(Long id) {
        SignalConfigEntity entity = configs.findById(id);
        if (entity == null) throw new IllegalArgumentException("信号配置不存在: " + id);
        return toResponse(entity, index());
    }

    public SignalModels.SignalConfigOptions options() {
        List<PatrolConfigOptions.BusinessLineOption> lines = roster.businessLines();
        List<SignalModels.SignalConfigOptions.AgentOption> agentOptions = agents.listAgents(null, 0, 500).stream()
                .map(agent -> new SignalModels.SignalConfigOptions.AgentOption(agent.id(), nameOf(agent), agent.ownerName(),
                        agent.enabled(), scopesOf(agent)))
                .toList();
        return new SignalModels.SignalConfigOptions(lines, agentOptions, defaults.params());
    }

    @Transactional
    public SignalModels.SignalConfigResponse create(SignalModels.SignalConfigRequest request, String operator) {
        String line = requireTrim(request.businessLineCode(), "业务线");
        String environment = OncallRosterService.normalizeEnvironment(request.environmentCode());
        requireLineEnvironment(line, environment);
        requireAvailable(null, line, environment);
        SignalConfigEntity entity = new SignalConfigEntity();
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        LocalDateTime now = now();
        entity.setCreatedBy(operator);
        entity.setUpdatedBy(operator);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        apply(entity, request, line, environment);
        configs.insert(entity);
        record(operator, "CREATE", entity.getId(), null, entity);
        return toResponse(configs.findById(entity.getId()), index());
    }

    /**
     * 其余字段每次都校验；业务线与环境也可以改，它们是唯一键，改成与另一条配置都相同会被拒绝。
     * 范围只在改动时校验（业务线启用、环境在它支持的范围里）——配置所在的那条业务线后来停用了，这条配置照常能改。
     */
    @Transactional
    public SignalModels.SignalConfigResponse update(Long id, SignalModels.SignalConfigRequest request, String operator) {
        SignalConfigEntity entity = configs.findById(id);
        if (entity == null) throw new IllegalArgumentException("信号配置不存在: " + id);
        SignalConfigEntity before = copy(entity);
        String line = requireTrim(request.businessLineCode(), "业务线");
        String environment = OncallRosterService.normalizeEnvironment(request.environmentCode());
        if (!entity.getBusinessLineCode().equals(line) || !entity.getEnvironmentCode().equals(environment)) {
            requireLineEnvironment(line, environment);
            requireAvailable(id, line, environment);
        }
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        apply(entity, request, line, environment);
        entity.setUpdatedBy(operator);
        entity.setUpdatedAt(now());
        if (configs.update(entity) != 1) {
            throw new IllegalArgumentException("信号配置已被删除，请刷新后重试");
        }
        record(operator, "UPDATE", id, before, entity);
        return toResponse(configs.findById(id), index());
    }

    @Transactional
    public void delete(Long id, String operator) {
        SignalConfigEntity entity = configs.findById(id);
        if (entity == null) return;
        configs.delete(id);
        record(operator, "DELETE", id, entity, null);
    }

    /**
     * 归并任务每轮扫描与事件分发用：把启用的配置（含「全部业务线 / 全部环境」的配置行）展开成具体的「业务线:环境」，
     * 并算出每个范围实际生效的设置（Design §8.3）。
     *
     * @return 以“业务线:环境”为键；实际生效的设置是停用的范围不在结果里。
     */
    public Map<String, Resolved> resolveEnabled() {
        Map<String, Resolved> resolved = resolveConfigured();
        resolved.values().removeIf(item -> !item.enabled());
        return resolved;
    }

    /** 同 {@link #resolveEnabled()}，但保留实际生效为停用的范围：判断某个范围有没有配置、该用哪份参数时用。 */
    public Map<String, Resolved> resolveConfigured() {
        Map<String, SignalConfigEntity> index = index();
        Map<String, Resolved> resolved = new TreeMap<>();
        for (String key : scopesOf(index.values())) {
            int split = key.indexOf(':');
            Resolved item = resolve(index, key.substring(0, split), key.substring(split + 1));
            if (item != null) resolved.put(key, item);
        }
        return resolved;
    }

    /**
     * 某业务线在某环境下实际生效的设置（Design §8.2）：沿四档范围取配置行，最具体的配置行决定启不启用、直不直通；
     * 巡检员工与各参数按字段取第一个非空的值，都没有取系统默认。四档范围里都没有配置行时返回 null。
     */
    public Resolved resolve(String businessLineCode, String environmentCode) {
        return resolve(index(), businessLineCode, environmentCode);
    }

    private Resolved resolve(Map<String, SignalConfigEntity> index, String businessLineCode, String environmentCode) {
        List<SignalConfigEntity> chain = new ArrayList<>();
        for (PatrolScopes.Scope scope
                : PatrolScopes.candidates(businessLineCode, environmentCode)) {
            SignalConfigEntity entity = index.get(keyOf(scope.line(), scope.environment()));
            if (entity != null) chain.add(entity);
        }
        if (chain.isEmpty()) return null;
        SignalConfigEntity head = chain.getFirst();
        return new Resolved(businessLineCode, OncallRosterService.normalizeEnvironment(environmentCode),
                Boolean.TRUE.equals(head.getEnabled()), trimToNull(firstNonNull(chain, SignalConfigEntity::getAgentId)),
                Boolean.TRUE.equals(head.getDirectNotifyEnabled()), effective(merge(chain)));
    }

    private Map<String, SignalConfigEntity> index() {
        Map<String, SignalConfigEntity> index = new HashMap<>();
        for (SignalConfigEntity entity : configs.list()) {
            index.put(keyOf(entity.getBusinessLineCode(), entity.getEnvironmentCode()), entity);
        }
        return index;
    }

    /**
     * 配置行能覆盖到的具体范围：通配的业务线展开成每条启用的业务线，通配的环境展开成该业务线支持的每个环境。
     * 「全部业务线」配了具体环境时，业务线没有环境列表或支持这个环境才纳入；主数据里找不到的业务线无从展开它支持的环境，跳过。
     */
    private List<String> scopesOf(Collection<SignalConfigEntity> rows) {
        Map<String, PatrolConfigOptions.BusinessLineOption> lines = new LinkedHashMap<>();
        for (PatrolConfigOptions.BusinessLineOption line : roster.businessLines()) lines.put(line.code(), line);
        Set<String> keys = new LinkedHashSet<>();
        for (SignalConfigEntity row : rows) {
            boolean allLines = PatrolScopes.isAllLine(row.getBusinessLineCode());
            boolean allEnvironments = OncallRosterService.ALL_ENVIRONMENTS.equals(row.getEnvironmentCode());
            List<String> lineCodes = allLines ? List.copyOf(lines.keySet()) : List.of(row.getBusinessLineCode());
            for (String line : lineCodes) {
                PatrolConfigOptions.BusinessLineOption option = lines.get(line);
                if (allEnvironments) {
                    if (option == null) continue;
                    for (String environment : option.environments()) keys.add(keyOf(line, environment));
                } else {
                    if (allLines && option != null && !option.environments().isEmpty()
                            && !option.environments().contains(row.getEnvironmentCode())) continue;
                    keys.add(keyOf(line, row.getEnvironmentCode()));
                }
            }
        }
        return List.copyOf(keys);
    }

    /** 按字段取第一个非空的值：最具体的配置行留空的字段，沿用更宽的配置行。 */
    private static SignalConfigEntity merge(List<SignalConfigEntity> chain) {
        SignalConfigEntity merged = copy(chain.getFirst());
        merged.setHardSignalTypes(firstNonNull(chain, SignalConfigEntity::getHardSignalTypes));
        merged.setNewWindowHours(firstNonNull(chain, SignalConfigEntity::getNewWindowHours));
        merged.setSpikeWindowMinutes(firstNonNull(chain, SignalConfigEntity::getSpikeWindowMinutes));
        merged.setSpikeThreshold(firstNonNull(chain, SignalConfigEntity::getSpikeThreshold));
        merged.setRecurrentQuietDays(firstNonNull(chain, SignalConfigEntity::getRecurrentQuietDays));
        merged.setChronicDays(firstNonNull(chain, SignalConfigEntity::getChronicDays));
        merged.setChronicStableRatio(firstNonNull(chain, SignalConfigEntity::getChronicStableRatio));
        merged.setStopMinutes(firstNonNull(chain, SignalConfigEntity::getStopMinutes));
        merged.setBatchWindowSeconds(firstNonNull(chain, SignalConfigEntity::getBatchWindowSeconds));
        merged.setBatchSize(firstNonNull(chain, SignalConfigEntity::getBatchSize));
        merged.setLineSlots(firstNonNull(chain, SignalConfigEntity::getLineSlots));
        merged.setRedispatchMinutes(firstNonNull(chain, SignalConfigEntity::getRedispatchMinutes));
        merged.setShiftHours(firstNonNull(chain, SignalConfigEntity::getShiftHours));
        merged.setShiftMaxBatches(firstNonNull(chain, SignalConfigEntity::getShiftMaxBatches));
        merged.setBacklogThreshold(firstNonNull(chain, SignalConfigEntity::getBacklogThreshold));
        merged.setFallbackMinutes(firstNonNull(chain, SignalConfigEntity::getFallbackMinutes));
        return merged;
    }

    private static <T> T firstNonNull(List<SignalConfigEntity> chain, Function<SignalConfigEntity, T> getter) {
        for (SignalConfigEntity entity : chain) {
            T value = getter.apply(entity);
            if (value != null) return value;
        }
        return null;
    }

    /** 把表内的值与全局默认合并：业务线单独设置的值优先。 */
    public SignalModels.SignalParams effective(SignalConfigEntity entity) {
        List<String> hardTypes = trimToNull(entity.getHardSignalTypes()) == null
                ? SignalDefaults.splitTypes(defaults.hardSignalTypes()) : SignalDefaults.splitTypes(entity.getHardSignalTypes());
        return new SignalModels.SignalParams(
                value(entity.getNewWindowHours(), defaults.newWindowHours()),
                value(entity.getSpikeWindowMinutes(), defaults.spikeWindowMinutes()),
                value(entity.getSpikeThreshold(), defaults.spikeThreshold()),
                value(entity.getRecurrentQuietDays(), defaults.recurrentQuietDays()),
                value(entity.getChronicDays(), defaults.chronicDays()),
                value(entity.getChronicStableRatio(), defaults.chronicStableRatio()),
                value(entity.getStopMinutes(), defaults.stopMinutes()),
                value(entity.getBatchWindowSeconds(), defaults.batchWindowSeconds()),
                value(entity.getBatchSize(), defaults.batchSize()),
                value(entity.getLineSlots(), defaults.lineSlots()),
                value(entity.getRedispatchMinutes(), defaults.redispatchMinutes()),
                value(entity.getShiftHours(), defaults.shiftHours()),
                value(entity.getShiftMaxBatches(), defaults.shiftMaxBatches()),
                value(entity.getBacklogThreshold(), defaults.backlogThreshold()),
                value(entity.getFallbackMinutes(), defaults.fallbackMinutes()),
                defaults.globalSlots(),
                hardTypes);
    }

    /** 这名数字员工能否接收该业务线该环境的批次；不能时返回原因，能时返回 null。 */
    public String unavailableReason(String agentId, String businessLineCode, String environmentCode) {
        if (agentId == null || agentId.isBlank()) return "未指定巡检员工";
        AgentDefinitionEntity agent = agents.findAgent(agentId);
        if (agent == null) return "巡检员工不存在";
        if (!agent.enabled()) return "巡检员工已停用";
        AgentConfiguration configuration = scopesConfiguration(agent);
        if (configuration == null) return "巡检员工的配置无法解析";
        // 业务线传 null 表示不绑定具体范围（全部业务线的配置）：不校验授权，派发时再对每个范围校验
        if (businessLineCode != null && !serves(configuration, businessLineCode, environmentCode)) {
            return "巡检员工没有该业务线或环境的授权";
        }
        if (agent.ownerName() == null || agent.ownerName().isBlank()) return "巡检员工没有归属人";
        return null;
    }

    /**
     * 员工能否服务这条业务线的这个环境。环境是「全部环境」时，对这条业务线的任一环境有授权即可：配置行覆盖哪几个环境要到展开时才知道，
     * 派发时再按具体环境校验。
     */
    private static boolean serves(AgentConfiguration configuration, String line, String environment) {
        if (configuration.allowsScope(new AgentScope(line, environment))) return true;
        if (!OncallRosterService.ALL_ENVIRONMENTS.equals(environment) || configuration.scopes() == null) return false;
        for (AgentScope scope : configuration.scopes()) {
            if (line.equals(scope.businessLineCode())) return true;
        }
        return false;
    }

    private void apply(SignalConfigEntity entity, SignalModels.SignalConfigRequest request, String line, String environment) {
        entity.setEnabled(Boolean.TRUE.equals(request.enabled()));
        entity.setDirectNotifyEnabled(Boolean.TRUE.equals(request.directNotifyEnabled()));
        String agentId = trimToNull(request.agentId());
        if (agentId != null) {
            // 全部业务线的配置不绑定具体范围：只校验员工本身，派发时再对每个业务线与环境校验授权
            String reason = unavailableReason(agentId, PatrolScopes.isAllLine(line) ? null : line, environment);
            if (reason != null && Boolean.TRUE.equals(entity.getEnabled())) throw new IllegalArgumentException(reason);
        }
        entity.setAgentId(agentId);
        String hardTypes = trimToNull(request.hardSignalTypes());
        entity.setHardSignalTypes(hardTypes == null ? null : String.join(",", SignalDefaults.splitTypes(hardTypes)));
        entity.setNewWindowHours(positive(request.newWindowHours(), "新指纹窗口"));
        entity.setSpikeWindowMinutes(positive(request.spikeWindowMinutes(), "激增统计窗口"));
        entity.setSpikeThreshold(positive(request.spikeThreshold(), "激增阈值"));
        entity.setRecurrentQuietDays(positive(request.recurrentQuietDays(), "复发安静期"));
        entity.setChronicDays(positive(request.chronicDays(), "慢性判定天数"));
        entity.setChronicStableRatio(positive(request.chronicStableRatio(), "慢性稳定倍数"));
        entity.setStopMinutes(positive(request.stopMinutes(), "事件停止时间"));
        entity.setBatchWindowSeconds(positive(request.batchWindowSeconds(), "攒批窗口"));
        entity.setBatchSize(range(request.batchSize(), "批大小上限", MIN_BATCH_SIZE, MAX_BATCH_SIZE));
        entity.setLineSlots(range(request.lineSlots(), "每线会话位", MIN_LINE_SLOTS, MAX_LINE_SLOTS));
        entity.setRedispatchMinutes(positive(request.redispatchMinutes(), "重派间隔"));
        entity.setShiftHours(positive(request.shiftHours(), "换班间隔"));
        entity.setShiftMaxBatches(positive(request.shiftMaxBatches(), "每会话批次数上限"));
        entity.setBacklogThreshold(positive(request.backlogThreshold(), "积压阈值"));
        entity.setFallbackMinutes(positive(request.fallbackMinutes(), "兜底时限"));
        entity.setRemark(trimToNull(request.remark()));
    }

    private SignalModels.SignalConfigResponse toResponse(SignalConfigEntity entity, Map<String, SignalConfigEntity> index) {
        String lineName = null;
        for (PatrolConfigOptions.BusinessLineOption option : roster.businessLines()) {
            if (option.code().equals(entity.getBusinessLineCode())) lineName = option.name();
        }
        AgentDefinitionEntity agent = entity.getAgentId() == null ? null : agents.findAgent(entity.getAgentId());
        return new SignalModels.SignalConfigResponse(entity.getId(), entity.getBusinessLineCode(),
                PatrolScopes.displayName(entity.getBusinessLineCode(), lineName),
                entity.getEnvironmentCode(), entity.getEnabled(), entity.getAgentId(), agent == null ? null : nameOf(agent),
                entity.getDirectNotifyEnabled(), entity.getHardSignalTypes(), entity.getNewWindowHours(),
                entity.getSpikeWindowMinutes(), entity.getSpikeThreshold(), entity.getRecurrentQuietDays(),
                entity.getChronicDays(), entity.getChronicStableRatio(), entity.getStopMinutes(), entity.getBatchWindowSeconds(),
                entity.getBatchSize(), entity.getLineSlots(), entity.getRedispatchMinutes(), entity.getShiftHours(),
                entity.getShiftMaxBatches(), entity.getBacklogThreshold(), entity.getFallbackMinutes(), entity.getRemark(),
                effectiveOf(entity, index), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    /**
     * 页面上显示的生效参数。具体到「业务线 + 环境」的配置行按四档范围合并后显示：它留空的值可能取自全部业务线那行。
     * 带通配的配置行（全部业务线，或全部环境）只显示自己设置的值与系统默认值：它覆盖到的各个范围留空的值各不相同，没有单一的生效值。
     */
    private SignalModels.SignalParams effectiveOf(SignalConfigEntity entity, Map<String, SignalConfigEntity> index) {
        boolean concrete = !PatrolScopes.isAllLine(entity.getBusinessLineCode())
                && !OncallRosterService.ALL_ENVIRONMENTS.equals(entity.getEnvironmentCode());
        return concrete ? resolve(index, entity.getBusinessLineCode(), entity.getEnvironmentCode()).params() : effective(entity);
    }

    /** 全部业务线不校验环境；具体业务线可以选「全部环境」，或它支持范围内的某个环境。 */
    private void requireLineEnvironment(String line, String environment) {
        if (PatrolScopes.isAllLine(line)) return;
        for (PatrolConfigOptions.BusinessLineOption option : roster.businessLines()) {
            if (option.code().equals(line)) {
                if (OncallRosterService.ALL_ENVIRONMENTS.equals(environment)
                        || option.environments().isEmpty() || option.environments().contains(environment)) return;
                throw new IllegalArgumentException("环境不在该业务线支持的范围里: " + environment);
            }
        }
        throw new IllegalArgumentException("业务线不存在或已停用: " + line);
    }

    /** 唯一键（业务线、环境）已被另一条配置占用时拒绝；id 是正在修改的那条，新增时传 null。 */
    private void requireAvailable(Long id, String line, String environment) {
        SignalConfigEntity taken = configs.find(line, environment);
        if (taken != null && !taken.getId().equals(id)) {
            throw new IllegalArgumentException(PatrolScopes.label(line) + "在该环境下已有信号配置");
        }
    }

    private AgentConfiguration scopesConfiguration(AgentDefinitionEntity agent) {
        try {
            return json.readValue(agent.configurationJson(), AgentConfiguration.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private List<AgentScope> scopesOf(AgentDefinitionEntity agent) {
        AgentConfiguration configuration = scopesConfiguration(agent);
        return configuration == null || configuration.scopes() == null ? List.of() : configuration.scopes();
    }

    private static String nameOf(AgentDefinitionEntity agent) {
        return agent.name() == null || agent.name().isBlank() ? agent.id() : agent.name();
    }

    private void record(String operator, String action, Long id, SignalConfigEntity before, SignalConfigEntity after) {
        try {
            audit.operation(operator, "ops:system-alert:manage", action, "SIGNAL_CONFIG", String.valueOf(id),
                    before == null ? null : json.writeValueAsString(before), after == null ? null : json.writeValueAsString(after),
                    "SUCCESS", null, null);
        } catch (Exception ex) {
            throw new IllegalStateException("信号配置审计序列化失败", ex);
        }
    }

    private static SignalConfigEntity copy(SignalConfigEntity source) {
        SignalConfigEntity target = new SignalConfigEntity();
        target.setId(source.getId());
        target.setBusinessLineCode(source.getBusinessLineCode());
        target.setEnvironmentCode(source.getEnvironmentCode());
        target.setEnabled(source.getEnabled());
        target.setAgentId(source.getAgentId());
        target.setDirectNotifyEnabled(source.getDirectNotifyEnabled());
        target.setHardSignalTypes(source.getHardSignalTypes());
        target.setNewWindowHours(source.getNewWindowHours());
        target.setSpikeWindowMinutes(source.getSpikeWindowMinutes());
        target.setSpikeThreshold(source.getSpikeThreshold());
        target.setRecurrentQuietDays(source.getRecurrentQuietDays());
        target.setChronicDays(source.getChronicDays());
        target.setChronicStableRatio(source.getChronicStableRatio());
        target.setStopMinutes(source.getStopMinutes());
        target.setBatchWindowSeconds(source.getBatchWindowSeconds());
        target.setBatchSize(source.getBatchSize());
        target.setLineSlots(source.getLineSlots());
        target.setRedispatchMinutes(source.getRedispatchMinutes());
        target.setShiftHours(source.getShiftHours());
        target.setShiftMaxBatches(source.getShiftMaxBatches());
        target.setBacklogThreshold(source.getBacklogThreshold());
        target.setFallbackMinutes(source.getFallbackMinutes());
        target.setRemark(source.getRemark());
        return target;
    }

    private static int value(Integer configured, int fallback) {
        return configured == null || configured <= 0 ? fallback : configured;
    }

    private static Integer positive(Integer value, String label) {
        if (value == null) return null;
        if (value <= 0) throw new IllegalArgumentException(label + "必须是正整数");
        return value;
    }

    private static Integer range(Integer value, String label, int min, int max) {
        if (value == null) return null;
        if (value < min || value > max) throw new IllegalArgumentException(label + "必须在 " + min + " 到 " + max + " 之间");
        return value;
    }

    private static String requireTrim(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
        return value.strip();
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    static String keyOf(String line, String environment) {
        return line + ":" + Objects.requireNonNull(environment, "environment");
    }
}
