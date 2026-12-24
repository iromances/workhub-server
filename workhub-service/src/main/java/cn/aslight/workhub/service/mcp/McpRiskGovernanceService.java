package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpRiskRuleMapper;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpRiskRuleEntity;
import cn.aslight.workhub.model.mcp.McpRiskRuleResponse;
import cn.aslight.workhub.model.mcp.McpRiskRuleSaveRequest;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * MCP 双层风险拦截治理服务：第 1 层硬性规则引擎 + 第 2 层可配置 AI 风险审查。
 */
@Service
public class McpRiskGovernanceService {

    private static final Set<String> VALID_ACTIONS = Set.of("ALLOW", "REQUIRE_APPROVAL", "DENY");
    private static final Set<String> VALID_APPROVAL_MODES = Set.of("SELF_CONFIRM", "ROLE_APPROVER");

    private final McpRiskRuleMapper riskRuleMapper;
    private final McpGovernanceConfigService governanceConfigService;
    private final McpAiRiskReviewer aiRiskReviewer;
    private final SystemAuditService auditService;

    @Autowired
    public McpRiskGovernanceService(McpRiskRuleMapper riskRuleMapper,
                                    McpGovernanceConfigService governanceConfigService,
                                    McpAiRiskReviewer aiRiskReviewer,
                                    @Autowired(required = false) SystemAuditService auditService) {
        this.riskRuleMapper = riskRuleMapper;
        this.governanceConfigService = governanceConfigService;
        this.aiRiskReviewer = aiRiskReviewer;
        this.auditService = auditService;
    }

    public List<McpRiskRuleResponse> listRules() {
        return riskRuleMapper.findAll().stream().map(this::toResponse).toList();
    }

    @Transactional
    public McpRiskRuleResponse createRule(McpRiskRuleSaveRequest request, String operator, String ip) {
        validateRequest(request, true);
        String code = request.ruleCode().trim().toUpperCase(Locale.ROOT);
        if (riskRuleMapper.findByCode(code) != null) {
            throw new IllegalArgumentException("风控规则编码已存在: " + code);
        }
        McpRiskRuleEntity entity = new McpRiskRuleEntity();
        entity.setRuleCode(code);
        applyFields(entity, request);
        riskRuleMapper.insert(entity);
        if (auditService != null) {
            auditService.operation(operator, "ops:mcp-governance:manage", "CREATE", "MCP_RISK_RULE",
                    code, null, "新增 MCP 风控规则 " + entity.getRuleName(), "SUCCESS", null, ip);
        }
        return toResponse(riskRuleMapper.findById(entity.getId()));
    }

    @Transactional
    public McpRiskRuleResponse updateRule(Long id, McpRiskRuleSaveRequest request, String operator, String ip) {
        McpRiskRuleEntity existing = riskRuleMapper.findById(id);
        if (existing == null) {
            throw new IllegalArgumentException("风控规则不存在: " + id);
        }
        validateRequest(request, false);
        applyFields(existing, request);
        riskRuleMapper.update(existing);
        if (auditService != null) {
            auditService.operation(operator, "ops:mcp-governance:manage", "UPDATE", "MCP_RISK_RULE",
                    existing.getRuleCode(), null, "更新 MCP 风控规则 " + existing.getRuleName(), "SUCCESS", null, ip);
        }
        return toResponse(riskRuleMapper.findById(id));
    }

    @Transactional
    public void deleteRule(Long id, String operator, String ip) {
        McpRiskRuleEntity existing = riskRuleMapper.findById(id);
        if (existing == null) {
            throw new IllegalArgumentException("风控规则不存在: " + id);
        }
        riskRuleMapper.deleteById(id);
        if (auditService != null) {
            auditService.operation(operator, "ops:mcp-governance:manage", "DELETE", "MCP_RISK_RULE",
                    existing.getRuleCode(), null, "删除 MCP 风控规则 " + existing.getRuleName(), "SUCCESS", null, ip);
        }
    }

    /**
     * 对外部 AI 工具调用执行双层风险评估。
     */
    public RiskEvaluation evaluate(McpCallerContext caller,
                                   String toolName,
                                   String capabilityGroup,
                                   String businessLineCode,
                                   String environmentCode,
                                   String argumentsJson) {
        if (caller == null || !caller.isExternal() || McpCapabilityCatalog.APPROVAL_RESULT_TOOL.equals(toolName)) {
            return RiskEvaluation.allow();
        }
        return assess(caller, toolName, capabilityGroup, businessLineCode, environmentCode, argumentsJson);
    }

    /**
     * REQ-f28567e3：IM 轮次每次调用工具都评估同一套双层风险，不看调用方是不是外部身份；数字员工轮次里的调用方是数字员工自己的身份。
     * 审批回查工具在 IM 轮次不可用，不评估。需要人工二次授权（REQUIRE_APPROVAL）的结论由调用方按拒绝处理，IM 群聊里不做审批。
     */
    public RiskEvaluation evaluateForImTurn(McpCallerContext caller,
                                            String toolName,
                                            String capabilityGroup,
                                            String businessLineCode,
                                            String environmentCode,
                                            String argumentsJson) {
        if (McpCapabilityCatalog.APPROVAL_RESULT_TOOL.equals(toolName)) {
            return RiskEvaluation.allow();
        }
        return assess(caller, toolName, capabilityGroup, businessLineCode, environmentCode, argumentsJson);
    }

    /** 双层风险评估：第 1 层硬性规则，第 2 层可配置的独立 AI 风险审查。外部调用方与 IM 轮次共用。 */
    private RiskEvaluation assess(McpCallerContext caller,
                                  String toolName,
                                  String capabilityGroup,
                                  String businessLineCode,
                                  String environmentCode,
                                  String argumentsJson) {
        // 第 1 层：硬性规则匹配（优先级升序，首次命中非 ALLOW 或显式 ALLOW 规则即决断）
        List<McpRiskRuleEntity> rules = riskRuleMapper.findEnabled();
        String tierName = caller == null || caller.clientTier() == null ? "INTERNAL_CLIENT" : caller.clientTier().name();
        for (McpRiskRuleEntity rule : rules) {
            if (!matchesRule(rule, toolName, capabilityGroup, environmentCode, tierName, argumentsJson)) {
                continue;
            }
            String action = rule.getAction() == null ? "DENY" : rule.getAction().trim().toUpperCase(Locale.ROOT);
            String reason = StringUtils.hasText(rule.getReasonTemplate())
                    ? rule.getReasonTemplate()
                    : "命中风控规则：" + rule.getRuleName();
            if ("DENY".equals(action)) {
                return new RiskEvaluation("DENY", "HARD_RULE", "CRITICAL", reason, null, rule.getRuleCode());
            }
            if ("REQUIRE_APPROVAL".equals(action)) {
                return new RiskEvaluation("REQUIRE_APPROVAL", "HARD_RULE", "HIGH", reason, rule.getApprovalMode(), rule.getRuleCode());
            }
            if ("ALLOW".equals(action)) {
                break;
            }
        }

        // 第 2 层：可配置的独立 AI 风险审查
        if (Boolean.TRUE.equals(governanceConfigService.getEntity().getAiRiskReviewEnabled())) {
            McpAiRiskReviewer.ReviewOutcome outcome = aiRiskReviewer.review(
                    caller, toolName, capabilityGroup, businessLineCode, environmentCode, argumentsJson);
            if ("DENY".equals(outcome.action())) {
                return new RiskEvaluation("DENY", "AI_REVIEW", outcome.riskLevel(), outcome.reason(), null, "mcp.risk.review");
            }
            if ("REQUIRE_APPROVAL".equals(outcome.action())) {
                return new RiskEvaluation("REQUIRE_APPROVAL", "AI_REVIEW", outcome.riskLevel(), outcome.reason(), null, "mcp.risk.review");
            }
        }
        return RiskEvaluation.allow();
    }

    private boolean matchesRule(McpRiskRuleEntity rule,
                                String toolName,
                                String capabilityGroup,
                                String environmentCode,
                                String clientTier,
                                String argumentsJson) {
        if (!matchesPattern(rule.getToolPattern(), toolName)
                && !matchesPattern(rule.getToolPattern(), capabilityGroup)) {
            return false;
        }
        if (!matchesPattern(rule.getEnvironmentPattern(), environmentCode)) {
            return false;
        }
        if (!matchesPattern(rule.getClientTier(), clientTier)) {
            return false;
        }
        if (StringUtils.hasText(rule.getArgumentRegex())) {
            String payload = argumentsJson == null ? "" : argumentsJson;
            try {
                if (!Pattern.compile(rule.getArgumentRegex()).matcher(payload).find()) {
                    return false;
                }
            } catch (PatternSyntaxException ignored) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesPattern(String pattern, String value) {
        if (!StringUtils.hasText(pattern) || "*".equals(pattern.trim())) {
            return true;
        }
        if (!StringUtils.hasText(value)) {
            return false;
        }
        for (String item : pattern.split("[,;\\s]+")) {
            if (!item.isBlank() && item.trim().equalsIgnoreCase(value.trim())) {
                return true;
            }
        }
        return false;
    }

    private void validateRequest(McpRiskRuleSaveRequest request, boolean requireCode) {
        if (request == null) {
            throw new IllegalArgumentException("风控规则请求不能为空");
        }
        if (requireCode && !StringUtils.hasText(request.ruleCode())) {
            throw new IllegalArgumentException("规则编码不能为空");
        }
        if (!StringUtils.hasText(request.ruleName())) {
            throw new IllegalArgumentException("规则名称不能为空");
        }
        if (!StringUtils.hasText(request.toolPattern())) {
            throw new IllegalArgumentException("匹配工具或能力分组不能为空");
        }
        String action = request.action() == null ? "" : request.action().trim().toUpperCase(Locale.ROOT);
        if (!VALID_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("处置动作仅支持 ALLOW / REQUIRE_APPROVAL / DENY");
        }
        if (StringUtils.hasText(request.approvalMode())
                && !VALID_APPROVAL_MODES.contains(request.approvalMode().trim().toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("审批模式仅支持 SELF_CONFIRM / ROLE_APPROVER");
        }
        if (StringUtils.hasText(request.argumentRegex())) {
            try {
                Pattern.compile(request.argumentRegex());
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException("参数匹配正则不合法: " + ex.getDescription());
            }
        }
    }

    private void applyFields(McpRiskRuleEntity entity, McpRiskRuleSaveRequest request) {
        entity.setRuleName(request.ruleName().trim());
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setPriority(request.priority() == null ? 100 : request.priority());
        entity.setToolPattern(request.toolPattern().trim());
        entity.setEnvironmentPattern(StringUtils.hasText(request.environmentPattern())
                ? request.environmentPattern().trim().toUpperCase(Locale.ROOT) : "*");
        entity.setClientTier(StringUtils.hasText(request.clientTier())
                ? request.clientTier().trim().toUpperCase(Locale.ROOT) : "*");
        entity.setArgumentRegex(StringUtils.hasText(request.argumentRegex()) ? request.argumentRegex().trim() : null);
        entity.setAction(request.action().trim().toUpperCase(Locale.ROOT));
        entity.setApprovalMode(StringUtils.hasText(request.approvalMode())
                ? request.approvalMode().trim().toUpperCase(Locale.ROOT) : null);
        entity.setReasonTemplate(StringUtils.hasText(request.reasonTemplate()) ? request.reasonTemplate().trim() : null);
    }

    private McpRiskRuleResponse toResponse(McpRiskRuleEntity entity) {
        return new McpRiskRuleResponse(
                entity.getId(),
                entity.getRuleCode(),
                entity.getRuleName(),
                Boolean.TRUE.equals(entity.getEnabled()),
                entity.getPriority() == null ? 100 : entity.getPriority(),
                entity.getToolPattern(),
                entity.getEnvironmentPattern(),
                entity.getClientTier(),
                entity.getArgumentRegex(),
                entity.getAction(),
                entity.getApprovalMode(),
                entity.getReasonTemplate(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    public record RiskEvaluation(
            String action,
            String riskSource,
            String riskLevel,
            String reason,
            String approvalModeOverride,
            String matchedCode
    ) {
        public static RiskEvaluation allow() {
            return new RiskEvaluation("ALLOW", "NONE", "LOW", null, null, null);
        }
    }
}
