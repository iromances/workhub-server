package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 平台数据指南的兜底文案（REQ-a365eca5）：补上两个新工具，且仍以数据来源限制的要求收尾。 */
class AgentPlatformGuideTest {
    private static final String DATA_GUIDE_REQUIREMENT = "结论必须说明数据来源受限，不得虚构查询。）\n";

    private final SysConfigService configs = mock(SysConfigService.class);
    private final AgentPlatformGuide guide = new AgentPlatformGuide(configs);

    @Test
    void fallbackWithoutMcpNamesTheDiscoveryToolsAndStillForbidsInventedQueries() {
        when(configs.findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY)).thenReturn(null);

        String text = guide.guide(List.of(), AgentPlatformGuide.Channel.CLI_WITH_MCP);

        assertTrue(text.startsWith("（未配置平台数据指南："), text);
        for (String tool : List.of("list_mcp_targets", "get_business_line_context", "get_troubleshooting_context",
                "describe_business_schema")) {
            assertTrue(text.contains(tool), "兜底文案缺少 " + tool + "：" + text);
        }
        // 数据指南这一段仍以来源限制的要求收尾，之后才是原有的监测口径
        assertTrue(text.contains(DATA_GUIDE_REQUIREMENT), text);
        assertTrue(text.indexOf(DATA_GUIDE_REQUIREMENT) < text.indexOf("一致性场景仅手动或明确任务执行"), text);
    }

    @Test
    void blankConfigurationIsTreatedAsNotConfigured() {
        when(configs.findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY)).thenReturn("   ");

        String text = guide.guide(List.of(), AgentPlatformGuide.Channel.CLI_WITH_MCP);

        assertTrue(text.startsWith("（未配置平台数据指南："), text);
        assertTrue(text.contains(DATA_GUIDE_REQUIREMENT), text);
    }

    @Test
    void channelsWithoutMcpKeepTheBareRestriction() {
        when(configs.findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY)).thenReturn(null);

        String api = guide.guide(List.of(), AgentPlatformGuide.Channel.API);
        String cli = guide.guide(List.of(), AgentPlatformGuide.Channel.CLI);

        for (String text : List.of(api, cli)) {
            assertTrue(text.startsWith("未配置平台数据指南，必须说明数据来源限制，不得虚构查询。\n"), text);
            assertFalse(text.contains("describe_business_schema") || text.contains("get_troubleshooting_context"),
                    "没有 MCP 的通道不提工具：" + text);
        }
    }

    @Test
    void configuredGuideReplacesTheFallback() {
        when(configs.findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY))
                .thenReturn("  库表坐标由平台维护。  ");

        String text = guide.guide(List.of(), AgentPlatformGuide.Channel.CLI_WITH_MCP);

        assertTrue(text.startsWith("库表坐标由平台维护。\n"), text);
        assertTrue(text.contains("一致性场景仅手动或明确任务执行，不按 check_time 自动调度。"), text);
        assertTrue(text.contains(AgentPlatformGuide.MONITOR_GUIDE.strip()), text);
        assertFalse(text.contains("未配置平台数据指南"), text);
    }
}
