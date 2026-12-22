package cn.aslight.workhub.model.agent;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数字员工配置的 JSON 形态（REQ-33693caf）：包含已有的推理强度设置，会话的记忆范围不进入全局配置。
 * 预警级别、预警方式、并行轮次已删除，存量 JSON 里的旧键读取时被忽略。
 */
class AgentConfigurationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void legacyKeysInStoredConfigurationAreIgnoredWhenReading() {
        String stored = """
                {"name":"巡检助手","model":null,"scopes":[{"businessLineCode":"BL000001","environmentCode":"PROD"}],
                 "alertLevel":"P1","description":"日常巡检","alertChannels":["INBOX","WECOM"],
                 "providerConfigId":3,"maxConcurrentRuns":1}
                """;
        var configuration = json.readValue(stored, AgentConfiguration.class);
        assertEquals("巡检助手", configuration.name());
        assertEquals("日常巡检", configuration.description());
        assertEquals(3L, configuration.providerConfigId());
        assertEquals(List.of(new AgentScope("BL000001", "PROD")), configuration.scopes());
        assertNull(configuration.position());
        assertFalse(configuration.allowsScope(new AgentScope("BL000001", "UAT")));
    }

    @Test
    void memoryScopeIsOnlySerializedOnTheConversationAndDoesNotBroadenAgentConfiguration() {
        var configuration = new AgentConfiguration("巡检助手", "日常巡检", 3L, null, List.of(), " OPS ");
        assertEquals("{\"name\":\"巡检助手\",\"description\":\"日常巡检\",\"providerConfigId\":3,\"model\":null,\"scopes\":[],\"position\":\"OPS\",\"reasoningLevel\":null}",
                json.writeValueAsString(configuration));
        var request = new AgentConversationCreateRequest("巡检", null, null, new AgentScope("BL000002", "PROD"));
        assertEquals(request, json.readValue(json.writeValueAsString(request), AgentConversationCreateRequest.class));
        assertNull(json.readValue("{\"title\":\"巡检\"}", AgentConversationCreateRequest.class).memoryScope());
        // 空业务线表示不限；空白岗位归一化为未设置
        assertTrue(configuration.allowsScope(new AgentScope("BL000002", "PROD")));
        assertNull(new AgentConfiguration("巡检助手", "日常巡检", 3L, null, List.of(), "  ").position());
        assertNull(json.readValue("{\"name\":\"巡检助手\",\"description\":\"日常巡检\",\"providerConfigId\":3,\"scopes\":[]}",
                AgentConfiguration.class).position());
    }
}
