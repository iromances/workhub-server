package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpRiskRuleMapper;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.model.mcp.McpRiskRuleEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3：平台任务轮次每次调用工具都走 {@link McpRiskGovernanceService#evaluateForImTurn}，
 * 与外部调用方同一套硬性规则和 AI 风险审查，只是不看调用方是不是外部身份。
 */
class McpRiskGovernanceServiceImTurnTest {
    private static final McpCallerContext EMPLOYEE = McpCallerContext.employee("run-1", "agent-1");
    private static final String SEARCH = "search_intakes";
    private static final String GROUP = "INTAKE_READ";

    private final McpRiskRuleMapper riskRules = mock(McpRiskRuleMapper.class);
    private final McpGovernanceConfigService governance = mock(McpGovernanceConfigService.class);
    private final McpAiRiskReviewer aiReviewer = mock(McpAiRiskReviewer.class);
    private final McpRiskGovernanceService service = new McpRiskGovernanceService(riskRules, governance, aiReviewer, null);
    /** 本类用例启用的风控规则。 */
    private final List<McpRiskRuleEntity> rules = new ArrayList<>();

    private void stubRules() {
        rules.clear();
        when(riskRules.findEnabled()).thenAnswer(call -> List.copyOf(rules));
        when(governance.getEntity()).thenReturn(config(false));
    }

    /** 回归：外部入口对数字员工自己的轮次照旧不评估。 */
    @Test
    void employeeCallsStillSkipTheExternalEntry() {
        stubRules();
        rules.add(rule("R-001", SEARCH, "DENY", "*", null));

        assertEquals("ALLOW", service.evaluate(EMPLOYEE, SEARCH, GROUP, null, null, "{}").action());
        verifyNoInteractions(riskRules, aiReviewer);
    }

    /** Agent 接入入口：硬性规则命中 DENY 就拒绝，结论里带着命中的规则和原因。 */
    @Test
    void hardRuleDenyIsReportedWithItsRule() {
        stubRules();
        rules.add(rule("R-001", SEARCH, "DENY", "*", null, "生产数据不得带出 WorkHub"));

        var risk = service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, "BL000005", "PROD", "{\"keyword\":\"对账\"}");

        assertEquals("DENY", risk.action());
        assertEquals("HARD_RULE", risk.riskSource());
        assertEquals("CRITICAL", risk.riskLevel());
        assertEquals("生产数据不得带出 WorkHub", risk.reason());
        assertEquals("R-001", risk.matchedCode());
        verifyNoInteractions(aiReviewer);
    }

    /** 没写原因模板时用规则名；Agent 接入入口按数字员工的内部客户端等级匹配规则。 */
    @Test
    void rulesMatchTheEmployeeTierAndArguments() {
        stubRules();
        // 只对外部云 AI 生效的规则，不拦平台任务轮次
        rules.add(rule("R-CLOUD", "*", "DENY", "EXTERNAL_CLOUD_AI", null));
        assertEquals("ALLOW", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, null, null, "{}").action());

        rules.add(rule("R-001", SEARCH, "DENY", "INTERNAL_CLIENT", null));
        var risk = service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, null, null, "{}");
        assertEquals("DENY", risk.action());
        assertEquals("命中风控规则：规则R-001", risk.reason());

        // 参数正则不命中时不拦
        rules.clear();
        rules.add(rule("R-002", "*", "DENY", "*", "password"));
        assertEquals("ALLOW", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, null, null, "{\"keyword\":\"对账\"}").action());
        assertEquals("R-002", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, null, null, "{\"keyword\":\"password\"}").matchedCode());
    }

    /** 需要审批的规则在 Agent 接入入口照常给出 REQUIRE_APPROVAL，由调用方按拒绝处理；这里不生成任何审批单。 */
    @Test
    void approvalRuleIsReportedForTheCallerToDeny() {
        stubRules();
        rules.add(rule("R-003", "run_readonly_query", "REQUIRE_APPROVAL", "*", null, "生产库查询需要审批"));
        rules.get(0).setApprovalMode("ROLE_APPROVER");

        var risk = service.evaluateForImTurn(EMPLOYEE, "run_readonly_query", "DATABASE_READ", "BL000005", "PROD", "{}");

        assertEquals("REQUIRE_APPROVAL", risk.action());
        assertEquals("HARD_RULE", risk.riskSource());
        assertEquals("HIGH", risk.riskLevel());
        assertEquals("生产库查询需要审批", risk.reason());
        assertEquals("ROLE_APPROVER", risk.approvalModeOverride());
        assertEquals("R-003", risk.matchedCode());
        // 规则不拦的调用放行
        assertEquals("ALLOW", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, null, null, "{}").action());
    }

    /** 全局启用了 AI 风险审查时，Agent 接入入口同样审查；审查的人看到的是数字员工自己的调用方身份。 */
    @Test
    void aiReviewRunsOnlyWhenEnabledGlobally() {
        stubRules();
        when(aiReviewer.review(eq(EMPLOYEE), eq(SEARCH), eq(GROUP), eq("BL000005"), eq("PROD"), any()))
                .thenReturn(new McpAiRiskReviewer.ReviewOutcome("DENY", "HIGH", "疑似导出客户手机号"));
        // 总开关关着：不审查
        assertEquals("ALLOW", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, "BL000005", "PROD", "{}").action());
        verify(aiReviewer, never()).review(any(), any(), any(), any(), any(), any());

        // 启用后按审查结论处理
        when(governance.getEntity()).thenReturn(config(true));
        var denied = service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, "BL000005", "PROD", "{}");
        assertEquals("DENY", denied.action());
        assertEquals("AI_REVIEW", denied.riskSource());
        assertEquals("疑似导出客户手机号", denied.reason());
        assertEquals("mcp.risk.review", denied.matchedCode());
        assertNull(denied.approvalModeOverride());

        when(aiReviewer.review(eq(EMPLOYEE), eq(SEARCH), eq(GROUP), eq("BL000005"), eq("PROD"), any()))
                .thenReturn(new McpAiRiskReviewer.ReviewOutcome("REQUIRE_APPROVAL", "HIGH", "需要确认"));
        assertEquals("REQUIRE_APPROVAL", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, "BL000005", "PROD", "{}").action());
        // 审查放行时才放行；两层的结论互不覆盖
        when(aiReviewer.review(eq(EMPLOYEE), eq(SEARCH), eq(GROUP), eq("BL000005"), eq("PROD"), any()))
                .thenReturn(new McpAiRiskReviewer.ReviewOutcome("ALLOW", "LOW", "低风险"));
        assertEquals("ALLOW", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, "BL000005", "PROD", "{}").action());
        rules.add(rule("R-001", SEARCH, "DENY", "*", null));
        assertEquals("R-001", service.evaluateForImTurn(EMPLOYEE, SEARCH, GROUP, "BL000005", "PROD", "{}").matchedCode(),
                "硬性规则命中时直接决断，不再交给 AI 审查");
    }

    /** 审批回查在平台任务轮次不可用，不评估。 */
    @Test
    void approvalResultToolIsNotAssessed() {
        stubRules();
        rules.add(rule("R-001", "*", "DENY", "*", null));

        var risk = service.evaluateForImTurn(EMPLOYEE, McpCapabilityCatalog.APPROVAL_RESULT_TOOL, "DISCOVERY", null, null, "{}");

        assertEquals("ALLOW", risk.action());
        verifyNoInteractions(riskRules, aiReviewer);
    }

    // ---- 夹具 ----

    private static McpRiskRuleEntity rule(String code, String toolPattern, String action, String clientTier, String argumentRegex) {
        return rule(code, toolPattern, action, clientTier, argumentRegex, null);
    }

    private static McpRiskRuleEntity rule(String code, String toolPattern, String action, String clientTier,
                                          String argumentRegex, String reasonTemplate) {
        var rule = new McpRiskRuleEntity();
        rule.setRuleCode(code);
        rule.setRuleName("规则" + code);
        rule.setEnabled(true);
        rule.setPriority(10);
        rule.setToolPattern(toolPattern);
        rule.setEnvironmentPattern("*");
        rule.setClientTier(clientTier);
        rule.setArgumentRegex(argumentRegex);
        rule.setAction(action);
        rule.setApprovalMode("SELF_CONFIRM");
        rule.setReasonTemplate(reasonTemplate);
        return rule;
    }

    private static McpGovernanceConfigEntity config(boolean aiRiskReviewEnabled) {
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(false);
        config.setExternalWriteEnabled(false);
        config.setAiRiskReviewEnabled(aiRiskReviewEnabled);
        return config;
    }
}
