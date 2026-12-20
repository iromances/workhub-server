package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 轮次令牌摘要（REQ-a365eca5）：同一令牌结果稳定、不同令牌可区分、输出不含令牌明文、没有令牌时为空。 */
class AgentTurnKeyTest {

    @Test
    void sameTokenYieldsSameSixteenHexKey() {
        String first = AgentTurnKey.of("4b0c9f2e-7d51-4d3a-9c62-8f1e2d3a4b5c");
        String second = AgentTurnKey.of("4b0c9f2e-7d51-4d3a-9c62-8f1e2d3a4b5c");

        assertEquals(first, second);
        assertEquals(16, first.length());
        assertTrue(first.matches("[0-9a-f]{16}"));
    }

    @Test
    void differentTokensYieldDifferentKeysWithoutLeakingTheToken() {
        String token = "4b0c9f2e-7d51-4d3a-9c62-8f1e2d3a4b5c";
        String other = "4b0c9f2e-7d51-4d3a-9c62-8f1e2d3a4b5d";

        String key = AgentTurnKey.of(token);

        assertNotEquals(key, AgentTurnKey.of(other));
        assertTrue(!key.contains(token) && !token.contains(key));
    }

    @Test
    void blankTokenGivesNullInsteadOfFailing() {
        assertNull(AgentTurnKey.of(null));
        assertNull(AgentTurnKey.of(""));
        assertNull(AgentTurnKey.of("   "));
    }
}
