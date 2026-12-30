package cn.aslight.workhub.service.im;

import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** REQ-f28567e3：Agent 接入的系统配置（组 agent.integration）。缺省值、现读、数字不合法时退回默认值。 */
class ImAgentSettingsTest {
    private final SysConfigService configs = mock(SysConfigService.class);
    private final ImAgentSettings settings = new ImAgentSettings(configs);

    @Test
    void nothingConfiguredMeansOffWithDefaultsAndNoModel() {
        when(configs.findPlainValues("agent.integration")).thenReturn(Map.of());

        ImAgentSettings.Settings current = settings.current();

        assertFalse(current.enabled(), "开关缺省是关");
        assertEquals("SERVER", current.defaultRunMode());
        assertNull(current.defaultModel());
        assertNull(current.defaultReasoningLevel());
        assertEquals(2_000, current.pollIntervalMs());
        assertEquals(4, current.maxConcurrentTasks());
        assertEquals(9_000, current.resultMaxLength());
        assertFalse(current.writeEnabled());
    }

    @Test
    void valuesAreReadFreshOnEveryCall() {
        Map<String, String> values = new HashMap<>(Map.of("enabled", "false"));
        when(configs.findPlainValues("agent.integration")).thenReturn(values);

        assertFalse(settings.current().enabled());

        // 管理员在系统配置页把开关打开：下一次读到的就是新值，不用重启
        values.put("enabled", "true");
        values.put("defaultRunMode", "Server");
        values.put("defaultModel", "new-provider/glm-5.3-flash");
        values.put("defaultReasoningLevel", "high");
        values.put("pollIntervalMs", " 3500 ");
        values.put("maxConcurrentTasks", "8");
        values.put("resultMaxLength", "12000");
        values.put("writeEnabled", "TRUE");

        ImAgentSettings.Settings current = settings.current();
        assertTrue(current.enabled());
        assertEquals("SERVER", current.defaultRunMode(), "不分大小写");
        assertEquals("new-provider/glm-5.3-flash", current.defaultModel());
        assertEquals("high", current.defaultReasoningLevel());
        assertEquals(3_500, current.pollIntervalMs());
        assertEquals(8, current.maxConcurrentTasks());
        assertEquals(12_000, current.resultMaxLength());
        assertTrue(current.writeEnabled());
    }

    @Test
    void valuesThatDoNotParseFallBackToDefaults() {
        Map<String, String> values = new HashMap<>(Map.of(
                "enabled", "yes", "defaultRunMode", "REMOTE",
                "pollIntervalMs", "abc", "maxConcurrentTasks", "0", "resultMaxLength", "-5"));
        when(configs.findPlainValues("agent.integration")).thenReturn(values);

        ImAgentSettings.Settings current = settings.current();

        assertFalse(current.enabled(), "只有 true 才算开");
        assertEquals("SERVER", current.defaultRunMode(), "只认 SERVER");
        // 配置里还留着 LOCAL（迁移之前的值）：本地运行已不再提供，同样回落到 SERVER
        values.put("defaultRunMode", "LOCAL");
        assertEquals("SERVER", settings.current().defaultRunMode(), "LOCAL 不再是一种运行方式");
        assertEquals(2_000, current.pollIntervalMs());
        assertEquals(4, current.maxConcurrentTasks());
        assertEquals(9_000, current.resultMaxLength());
    }

    @Test
    void outOfRangeIntervalsAreClampedToDefaults() {
        when(configs.findPlainValues("agent.integration")).thenReturn(Map.of("pollIntervalMs", "400", "maxConcurrentTasks", "999999"));
        ImAgentSettings.Settings current = settings.current();
        assertEquals(2_000, current.pollIntervalMs(), "比连接器一轮（1 秒）还小没有意义");
        assertEquals(4, current.maxConcurrentTasks());
    }
}
