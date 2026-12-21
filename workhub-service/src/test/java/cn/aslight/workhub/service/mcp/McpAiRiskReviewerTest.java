package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayRequest;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** AI 风险审查的提示词变量里，业务线写名称（编码）（REQ-a4dda753）。 */
class McpAiRiskReviewerTest {

    @Test
    void thePromptVariableNamesTheBusinessLineAsNameAndCode() {
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        when(gateway.isConfigured(AiUseCaseDefinitions.MCP_RISK_REVIEW)).thenReturn(true);
        when(gateway.execute(any())).thenReturn(AiGatewayResult.failed("空响应", "provider", "model", 1, null));
        McpGovernanceConfigService configs = mock(McpGovernanceConfigService.class);
        when(configs.getEntity()).thenReturn(new McpGovernanceConfigEntity());
        McpAiRiskReviewer reviewer = new McpAiRiskReviewer(gateway, configs);
        reviewer.setBusinessLineNames(BusinessLineNames.fixed(Map.of("BL000001", "保费分期")));

        reviewer.review(null, "run_readonly_query", "DATA", "BL000001", "PROD", "{}");

        ArgumentCaptor<AiGatewayRequest> request = ArgumentCaptor.forClass(AiGatewayRequest.class);
        verify(gateway).execute(request.capture());
        assertEquals("保费分期（BL000001）", request.getValue().variables().get("businessLine"));
    }
}
