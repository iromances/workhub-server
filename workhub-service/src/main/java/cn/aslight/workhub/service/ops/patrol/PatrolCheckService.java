package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.dao.ops.signal.PatrolRequiredCheckMapper;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.service.ops.OncallRosterService;
import cn.aslight.workhub.service.ops.PatrolScopes;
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
    private static final Set<String> SEVERITIES = Set.of("P0", "P1", "P2", "P3");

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
        requireAvailable(null, line, environment, code);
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

    /**
     * 内容每次都校验；业务线、环境、编号也可以改，它们是唯一键，改成与另一个检查项都相同会被拒绝。
     * 改了编号只校验编号的写法；改了业务线或环境才校验范围（业务线启用、环境在它支持的范围里）——
     * 检查项所在的那条业务线后来停用了，内容与编号照常能改，只是不能再挪范围。
     */
    @Transactional
    public PatrolRequiredCheckEntity update(long id, PatrolCheckModels.PatrolCheckRequest request, String operator) {
        PatrolRequiredCheckEntity entity = get(id);
        PatrolRequiredCheckEntity before = copy(entity);
        String line = require(request.businessLineCode(), "业务线");
        String environment = OncallRosterService.normalizeEnvironment(request.environmentCode());
        String code = request.checkCode() == null ? "" : request.checkCode().strip().toUpperCase(Locale.ROOT);
        boolean moved = !entity.getBusinessLineCode().equals(line) || !entity.getEnvironmentCode().equals(environment);
        boolean renamed = !entity.getCheckCode().equals(code);
        if (renamed && !CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("检查项编号须是 1 到 64 位的大写字母、数字或下划线，并以字母开头");
        }
        if (moved) requireLineEnvironment(line, environment);
        if (moved || renamed) requireAvailable(id, line, environment, code);
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(environment);
        entity.setCheckCode(code);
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

    /**
     * 某条业务线在某环境下已有的同编号检查项（含停用与待确认的）：在它实际生效的那一份清单里找（见 {@link #effectiveScope}），
     * 没有返回 null。
     */
    public PatrolRequiredCheckEntity find(String businessLineCode, String environmentCode, String checkCode) {
        PatrolScopes.Scope scope = effectiveScope(businessLineCode, environmentCode);
        return checks.find(scope.line(), scope.environment(), checkCode);
    }

    /**
     * 这条业务线在这个环境下实际生效的那一份清单所在的范围：四档范围里第一个配过检查项的；
     * 都没配过时就是它自己的范围（业务线, 环境）。
     */
    public PatrolScopes.Scope effectiveScope(String businessLineCode, String environmentCode) {
        List<PatrolScopes.Scope> candidates = PatrolScopes.candidates(businessLineCode, environmentCode);
        for (PatrolScopes.Scope scope : candidates) {
            if (checks.countByScope(scope.line(), scope.environment()) > 0) return scope;
        }
        return candidates.getFirst();
    }

    /**
     * 某条业务线在某环境下实际生效的应检清单（Design §8.2）：沿四档范围找到第一个配过检查项的范围，
     * 只返回其中启用的。业务线自己配过就用它那一份，哪怕全部停用，不再回退到全部业务线的；都没配过返回空列表。
     */
    public List<PatrolRequiredCheckEntity> resolveEnabled(String businessLineCode, String environmentCode) {
        return resolveEnabled(checks, businessLineCode, environmentCode);
    }

    /** 同 {@link #resolveEnabled(String, String)}，供已经持有 mapper 的调用方使用，不必再注入本服务。 */
    public static List<PatrolRequiredCheckEntity> resolveEnabled(PatrolRequiredCheckMapper mapper, String businessLineCode,
                                                                 String environmentCode) {
        for (PatrolScopes.Scope scope : PatrolScopes.candidates(businessLineCode, environmentCode)) {
            if (mapper.countByScope(scope.line(), scope.environment()) == 0) continue;
            return mapper.listEnabled(scope.line(), scope.environment());
        }
        return List.of();
    }

    /**
     * 基线回流（T-12）：把已关闭工单的签名起草成一条应检项的提议。一律停用，人在页面上确认后才计入应检清单。
     * 提议落在这条业务线这个环境实际生效的那一份清单里（Design §8.2）：清单是全部业务线共用的就落进共用那一份，
     * 不在业务线下另起一份把它盖掉；那一份里已有同编号的检查项时不再起草，直接返回已有的那条。
     *
     * @return 新建的提议；实际生效的那一份清单里已有同一编号的检查项时返回已有的那条
     */
    public PatrolRequiredCheckEntity propose(String line, String environment, String code, String category, String title, String params,
                                       String evidence, String severity, Long ticketId, String proposedBy) {
        PatrolScopes.Scope target = effectiveScope(line, environment);
        PatrolRequiredCheckEntity existing = checks.find(target.line(), target.environment(), code);
        if (existing != null) return existing;
        PatrolRequiredCheckEntity entity = new PatrolRequiredCheckEntity();
        entity.setBusinessLineCode(target.line());
        entity.setEnvironmentCode(target.environment());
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
            PatrolRequiredCheckEntity raced = checks.find(target.line(), target.environment(), code);
            if (raced != null) return raced;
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
        if (!SEVERITIES.contains(severity)) throw new IllegalArgumentException("默认级别只能是 P0 至 P3");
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

    /** 唯一键（业务线、环境、编号）已被另一个检查项占用时拒绝；id 是正在修改的那条，新增时传 null。 */
    private void requireAvailable(Long id, String line, String environment, String code) {
        PatrolRequiredCheckEntity taken = checks.find(line, environment, code);
        if (taken != null && !taken.getId().equals(id)) {
            throw new IllegalArgumentException(PatrolScopes.label(line) + "在该环境下已有这个检查项");
        }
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
