package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.dao.ops.signal.PatrolRequiredCheckMapper;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.service.ops.OncallRosterService;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 应检清单（REQ-8537152e，T-10）：每条业务线在每个环境下必须检查的项目。巡检任务创建时做成快照，报告按 checks 的 key 逐项对照算缺项。
 * 从已关闭工单回流的提议（origin=INCIDENT）默认停用，人在页面上确认后才计入缺项（T-12）。
 */
@Service
public class PatrolCheckService {
    static final String PERMISSION = "ops:system-alert:manage";
    static final String MANUAL = "MANUAL";
    static final String INCIDENT = "INCIDENT";
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final Set<String> SEVERITIES = Set.of("P0", "P1", "P2");

    private final PatrolRequiredCheckMapper checks;
    private final OncallRosterService roster;
    private final SystemAuditService audit;
    private final ObjectMapper json;

    public PatrolCheckService(PatrolRequiredCheckMapper checks, OncallRosterService roster, SystemAuditService audit, ObjectMapper json) {
        this.checks = checks;
        this.roster = roster;
        this.audit = audit;
        this.json = json;
    }

    public List<PatrolRequiredCheckEntity> list(String businessLineCode, String environmentCode, boolean pendingOnly) {
        return checks.list(businessLineCode, environmentCode, pendingOnly ? Boolean.TRUE : null);
    }

    public PatrolRequiredCheckEntity get(long id) {
        PatrolRequiredCheckEntity entity = checks.findById(id);
        if (entity == null) throw new IllegalArgumentException("检查项不存在: " + id);
        return entity;
    }

    @Transactional
    public PatrolRequiredCheckEntity create(PatrolCheckModels.PatrolCheckRequest request, String operator) {
        String line = require(request.businessLineCode(), "业务线");
        String environment = OncallRosterService.normalizeEnvironment(request.environmentCode());
        requireLineEnvironment(line, environment);
        String code = request.checkCode() == null ? "" : request.checkCode().strip().toUpperCase(Locale.ROOT);
        if (!CODE.matcher(code).matches()) throw new IllegalArgumentException("检查项编号须是 1 到 64 位的大写字母、数字或下划线，并以字母开头");
        if (checks.find(line, environment, code) != null) throw new IllegalArgumentException("该业务线在该环境下已有这个检查项");
        PatrolRequiredCheckEntity entity = new PatrolRequiredCheckEntity();
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        entity.setCheckCode(code);
        entity.setOrigin(MANUAL);
        entity.setCreatedBy(operator);
        entity.setCreatedAt(now());
        apply(entity, request);
        entity.setUpdatedBy(operator);
        entity.setUpdatedAt(now());
        checks.insert(entity);
        record(operator, "CREATE", entity, null);
        return checks.findById(entity.getId());
    }

    @Transactional
    public PatrolRequiredCheckEntity update(long id, PatrolCheckModels.PatrolCheckRequest request, String operator) {
        PatrolRequiredCheckEntity entity = get(id);
        PatrolRequiredCheckEntity before = copy(entity);
        apply(entity, request);
        entity.setUpdatedBy(operator);
        entity.setUpdatedAt(now());
        checks.update(entity);
        record(operator, "UPDATE", entity, before);
        return checks.findById(id);
    }

    /** 确认回流的提议：启用它，从下一次建任务起计入应检清单。 */
    @Transactional
    public PatrolRequiredCheckEntity confirm(long id, String operator) {
        PatrolRequiredCheckEntity entity = get(id);
        PatrolRequiredCheckEntity before = copy(entity);
        entity.setEnabled(true);
        entity.setUpdatedBy(operator);
        entity.setUpdatedAt(now());
        checks.update(entity);
        record(operator, "CONFIRM", entity, before);
        return checks.findById(id);
    }

    @Transactional
    public void delete(long id, String operator) {
        PatrolRequiredCheckEntity entity = get(id);
        checks.delete(id);
        record(operator, "DELETE", entity, entity);
    }

    /** 某条业务线在某环境下已有的检查项（含停用与待确认的），没有返回 null。 */
    public PatrolRequiredCheckEntity find(String businessLineCode, String environmentCode, String checkCode) {
        return checks.find(businessLineCode, environmentCode, checkCode);
    }

    /**
     * 基线回流（T-12）：把已关闭工单的签名起草成一条应检项的提议。一律停用，人在页面上确认后才计入应检清单。
     *
     * @return 新建的提议；这个业务线与环境里已有同一编号的检查项时返回已有的那条
     */
    public PatrolRequiredCheckEntity propose(String line, String environment, String code, String category, String title, String params,
                                       String evidence, String severity, Long ticketId, String proposedBy) {
        PatrolRequiredCheckEntity entity = new PatrolRequiredCheckEntity();
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        entity.setCheckCode(code);
        entity.setCategory(category);
        entity.setTitle(title);
        entity.setParamsJson(params);
        entity.setEvidenceRequirement(evidence);
        entity.setDefaultSeverity(severity);
        entity.setEnabled(false);
        entity.setSortOrder(100);
        entity.setOrigin(INCIDENT);
        entity.setSourceTicketId(ticketId);
        entity.setProposedBy(proposedBy);
        entity.setCreatedBy(proposedBy);
        entity.setUpdatedBy(proposedBy);
        entity.setCreatedAt(now());
        entity.setUpdatedAt(now());
        try {
            checks.insert(entity);
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            // 同一签名先后关了两张工单、或人已经手工建了同一编号的检查项：用已有的那条
            PatrolRequiredCheckEntity existing = checks.find(line, environment, code);
            if (existing != null) return existing;
            throw ex;
        }
        return entity;
    }

    private void apply(PatrolRequiredCheckEntity entity, PatrolCheckModels.PatrolCheckRequest request) {
        entity.setCategory(abbreviate(require(request.category(), "检查类别"), 64));
        entity.setTitle(abbreviate(require(request.title(), "检查内容"), 200));
        entity.setParamsJson(params(request.params()));
        entity.setEvidenceRequirement(blankToNull(abbreviate(request.evidenceRequirement(), 500)));
        String severity = request.defaultSeverity() == null ? "P1" : request.defaultSeverity().strip().toUpperCase(Locale.ROOT);
        if (!SEVERITIES.contains(severity)) throw new IllegalArgumentException("默认级别只能是 P0、P1 或 P2");
        entity.setDefaultSeverity(severity);
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setSortOrder(request.sortOrder() == null ? 0 : Math.max(0, Math.min(request.sortOrder(), 9999)));
        entity.setRemark(blankToNull(abbreviate(request.remark(), 500)));
    }

    /** 检查参数：留空表示没有；填了须是 JSON 对象，存紧凑形式，巡检员工照着它去查。 */
    private String params(String value) {
        String text = blankToNull(abbreviate(value, 1000));
        if (text == null) return null;
        try {
            var node = json.readTree(text);
            if (!node.isObject()) throw new IllegalArgumentException("检查参数须是 JSON 对象，例如 {\"window\":\"1h\"}");
            return json.writeValueAsString(node);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("检查参数须是 JSON 对象，例如 {\"window\":\"1h\"}");
        }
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

    private void record(String operator, String action, PatrolRequiredCheckEntity after, PatrolRequiredCheckEntity before) {
        try {
            audit.operation(operator, PERMISSION, action, "PATROL_REQUIRED_CHECK", String.valueOf(after.getId()),
                    before == null ? null : json.writeValueAsString(before), json.writeValueAsString(after), "SUCCESS", null, null);
        } catch (JacksonException ex) {
            throw new IllegalStateException("应检清单审计序列化失败", ex);
        }
    }

    private static PatrolRequiredCheckEntity copy(PatrolRequiredCheckEntity source) {
        PatrolRequiredCheckEntity target = new PatrolRequiredCheckEntity();
        target.setId(source.getId());
        target.setBusinessLineCode(source.getBusinessLineCode());
        target.setEnvironmentCode(source.getEnvironmentCode());
        target.setCheckCode(source.getCheckCode());
        target.setCategory(source.getCategory());
        target.setTitle(source.getTitle());
        target.setParamsJson(source.getParamsJson());
        target.setEvidenceRequirement(source.getEvidenceRequirement());
        target.setDefaultSeverity(source.getDefaultSeverity());
        target.setEnabled(source.getEnabled());
        target.setSortOrder(source.getSortOrder());
        target.setOrigin(source.getOrigin());
        target.setSourceTicketId(source.getSourceTicketId());
        target.setProposedBy(source.getProposedBy());
        target.setRemark(source.getRemark());
        target.setCreatedBy(source.getCreatedBy());
        target.setUpdatedBy(source.getUpdatedBy());
        target.setCreatedAt(source.getCreatedAt());
        target.setUpdatedAt(source.getUpdatedAt());
        return target;
    }

    private static String require(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
        return value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String abbreviate(String value, int max) {
        if (value == null) return null;
        String stripped = value.strip();
        return stripped.length() <= max ? stripped : stripped.substring(0, max);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
