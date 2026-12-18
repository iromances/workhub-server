package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.ai.TestPromptTemplates;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 迭代工单的提测 AI 审核复用 intake.submit-test.review 场景：变量名必须与模板占位逐一对上。
 * 2026-12-17 真实实例走查时变量名写错，网关以「提示词变量缺失」拒掉整次审核，单测因网关是桩而没发现，这里改用真实模板渲染兜底。
 */
class IterationTicketAutomationServiceTest {

    @Test
    void reviewVariablesRenderRealSubmitTestReviewTemplate() {
        IterationTicketEntity ticket = minimalTicket();

        Map<String, Object> variables = IterationTicketAutomationService.buildReviewVariables(ticket, "工作台");

        assertEquals(AiUseCaseDefinitions.require(AiUseCaseDefinitions.SUBMIT_TEST_REVIEW).allowedPromptVariables(),
                variables.keySet());
        String rendered = TestPromptTemplates.render(AiUseCaseDefinitions.SUBMIT_TEST_REVIEW, variables);
        assertFalse(rendered.contains("${"), "模板占位应全部渲染");
        assertFalse(rendered.contains("null"), "可选字段为空时应给中文占位而不是 null");
        assertTrue(variables.get("developmentBranch").equals("未设置研发分支"));
    }

    @Test
    void reviewVariablesCarryDeliveryInfoOfTicket() {
        IterationTicketEntity ticket = minimalTicket();
        ticket.setBranchName("fix/tk-010");
        ticket.setRepoName("workhub-server");
        ticket.setCommitSha("6aa67ffbb566f2f74196387f8e9bc1c696206a79");
        ticket.setMrUrl("https://example.invalid/mr/1");
        ticket.setProblemSummary("页面空白");
        ticket.setFixSuggestion("补上 onActivated 刷新\n并加单测");

        Map<String, Object> variables = IterationTicketAutomationService.buildReviewVariables(ticket, "工作台");

        assertEquals("fix/tk-010", variables.get("developmentBranch"));
        String diff = (String) variables.get("diffSummary");
        assertTrue(diff.contains("workhub-server") && diff.contains("6aa67ffbb566f2f74196387f8e9bc1c696206a79")
                && diff.contains("https://example.invalid/mr/1"));
        assertTrue(((String) variables.get("verificationEvidence")).contains("页面空白"));
        assertEquals("- 补上 onActivated 刷新\n- 并加单测", variables.get("workItems"));
        assertTrue(((String) variables.get("intakeInfo")).contains("TK-20261217-010"));
    }

    private static IterationTicketEntity minimalTicket() {
        IterationTicketEntity ticket = new IterationTicketEntity();
        ticket.setTicketNo("TK-20261217-010");
        ticket.setTitle("走查测试");
        ticket.setSeverity("P2");
        ticket.setBusinessLineCode("BL000000");
        ticket.setEnvironmentCode("PROD");
        return ticket;
    }
}
