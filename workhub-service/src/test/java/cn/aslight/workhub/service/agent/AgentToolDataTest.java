package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class AgentToolDataTest {
    private static final String PHONE = "13812345678";
    private static final String UUID_V4 = "12345678-1234-4abc-8abc-" + PHONE + "a";
    private final AgentToolData data = new AgentToolData(new ObjectMapper());

    @Test
    void preservesExecutionAndWindowUuidsAcrossRepeatedMasking() {
        var result = data.sanitize(Map.of("executionEvidence", Map.of("executionId", UUID_V4, "windowId", UUID_V4)));
        assertEquals(UUID_V4, result.at("/executionEvidence/executionId").asText());
        assertEquals(UUID_V4, result.at("/executionEvidence/windowId").asText());
        assertEquals(result, data.sanitizeReport(result));
    }

    @Test
    void masksPhoneNumbersAndInvalidEvidenceIds() {
        for (String value : List.of(PHONE, UUID_V4.replace("-4abc-", "-1abc-"), UUID_V4.replace("-8abc-", "-cabc-"), "id=" + UUID_V4)) {
            var result = data.sanitize(Map.of("executionEvidence", Map.of("executionId", value, "windowId", value)));
            assertFalse(result.toString().contains(PHONE));
        }
    }

    @Test
    void keepsMaskingSecretsTextAndUnrelatedIds() {
        var result = data.sanitize(Map.of(
                "executionId", UUID_V4,
                "executionEvidence", Map.of("apiKey", UUID_V4, "message", UUID_V4, "id", UUID_V4,
                        "sourceId", UUID_V4, "windowId", List.of(UUID_V4), "definition", Map.of("executionId", UUID_V4)),
                "sample", Map.of("executionEvidence", Map.of("windowId", UUID_V4))));
        assertEquals("******", result.at("/executionEvidence/apiKey").asText());
        assertFalse(result.toString().contains(PHONE));
    }
}
