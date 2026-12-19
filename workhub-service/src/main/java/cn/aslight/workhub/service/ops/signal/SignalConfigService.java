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
import cn.aslight.workhub.service.system.SystemAuditService;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * 每条业务线的信号配置（REQ-8537152e）：是否启用、接收批次的巡检员工、直通开关，以及分流与分发用到的全部参数。
 * 表内留空的值取 {@link SignalDefaults} 的全局默认值；归并任务每轮扫描都重新读取，页面修改后无需重启。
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
        return configs.list().stream().map(this::toResponse).toList();
    }

    public SignalModels.SignalConfigResponse get(Long id) {
        SignalConfigEntity entity = configs.findById(id);
        if (entity == null) throw new IllegalArgumentException("信号配置不存在: " + id);
        return toResponse(entity);
    }

    public SignalModels.SignalConfigOptions options() {
        List<PatrolConfigOptions.BusinessLineOption> lines = roster.options().businessLines();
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
        if (configs.find(line, environment) != null) {
            throw new IllegalArgumentException("该业务线在该环境下已有信号配置");
        }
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
        return toResponse(configs.findById(entity.getId()));
    }

    @Transactional
    public SignalModels.SignalConfigResponse update(Long id, SignalModels.SignalConfigRequest request, String operator) {
        SignalConfigEntity entity = configs.findById(id);
        if (entity == null) throw new IllegalArgumentException("信号配置不存在: " + id);
        SignalConfigEntity before = copy(entity);
        apply(entity, request, entity.getBusinessLineCode(), entity.getEnvironmentCode());
        entity.setUpdatedBy(operator);
        entity.setUpdatedAt(now());
        if (configs.update(entity) != 1) {
            throw new IllegalArgumentException("信号配置已被删除，请刷新后重试");
        }
        record(operator, "UPDATE", id, before, entity);
        return toResponse(configs.findById(id));
    }

    @Transactional
    public void delete(Long id, String operator) {
        SignalConfigEntity entity = configs.findById(id);
        if (entity == null) return;
        configs.delete(id);
        record(operator, "DELETE", id, entity, null);
    }

    /**
     * 归并任务每轮扫描用：读出启用的配置并算出实际生效的参数。
     *
     * @return 以“业务线:环境”为键；该线没有配置或未启用时不在结果里。
     */
    public java.util.Map<String, Resolved> resolveEnabled() {
        java.util.Map<String, Resolved> resolved = new java.util.HashMap<>();
        for (SignalConfigEntity entity : configs.listEnabled()) {
            if (!Boolean.TRUE.equals(entity.getEnabled())) continue;
            resolved.put(entity.getBusinessLineCode() + ":" + entity.getEnvironmentCode(), new Resolved(
                    entity.getBusinessLineCode(), entity.getEnvironmentCode(), true, trimToNull(entity.getAgentId()),
                    Boolean.TRUE.equals(entity.getDirectNotifyEnabled()), effective(entity)));
        }
        return resolved;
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
        if (!configuration.allowsScope(new AgentScope(businessLineCode, environmentCode))) return "巡检员工没有该业务线或环境的授权";
        if (agent.ownerName() == null || agent.ownerName().isBlank()) return "巡检员工没有归属人";
        return null;
    }

    private void apply(SignalConfigEntity entity, SignalModels.SignalConfigRequest request, String line, String environment) {
        entity.setEnabled(Boolean.TRUE.equals(request.enabled()));
        entity.setDirectNotifyEnabled(Boolean.TRUE.equals(request.directNotifyEnabled()));
        String agentId = trimToNull(request.agentId());
        if (agentId != null) {
            String reason = unavailableReason(agentId, line, environment);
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

    private SignalModels.SignalConfigResponse toResponse(SignalConfigEntity entity) {
        String lineName = null;
        for (PatrolConfigOptions.BusinessLineOption option : roster.options().businessLines()) {
            if (option.code().equals(entity.getBusinessLineCode())) lineName = option.name();
        }
        AgentDefinitionEntity agent = entity.getAgentId() == null ? null : agents.findAgent(entity.getAgentId());
        return new SignalModels.SignalConfigResponse(entity.getId(), entity.getBusinessLineCode(), lineName,
                entity.getEnvironmentCode(), entity.getEnabled(), entity.getAgentId(), agent == null ? null : nameOf(agent),
                entity.getDirectNotifyEnabled(), entity.getHardSignalTypes(), entity.getNewWindowHours(),
                entity.getSpikeWindowMinutes(), entity.getSpikeThreshold(), entity.getRecurrentQuietDays(),
                entity.getChronicDays(), entity.getChronicStableRatio(), entity.getStopMinutes(), entity.getBatchWindowSeconds(),
                entity.getBatchSize(), entity.getLineSlots(), entity.getRedispatchMinutes(), entity.getShiftHours(),
                entity.getShiftMaxBatches(), entity.getBacklogThreshold(), entity.getFallbackMinutes(), entity.getRemark(),
                effective(entity), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private void requireLineEnvironment(String line, String environment) {
        for (PatrolConfigOptions.BusinessLineOption option : roster.options().businessLines()) {
            if (option.code().equals(line)) {
                if (option.environments().isEmpty() || option.environments().contains(environment)) return;
                throw new IllegalArgumentException("环境不在该业务线支持的范围里: " + environment);
            }
        }
        throw new IllegalArgumentException("业务线不存在或已停用: " + line);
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
