package cn.aslight.workhub.service.project;

import cn.aslight.workhub.model.project.BusinessLineLabels;
import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 展示写法（REQ-a4dda753，Design §2）：与前端 businessLineLabel 是同一组用例，两边逐一一致。 */
class BusinessLineLabelsTest {

    @Test
    void writesTheNameFollowedByTheCodeInFullWidthParentheses() {
        assertEquals("保费分期（BL000001）", BusinessLineLabels.format("BL000001", "保费分期"));
        assertEquals("工作台（BL000000）", BusinessLineLabels.format("BL000000", " 工作台 "), "名称两侧的空白不进展示文字");
    }

    @Test
    void fallsBackToTheCodeWhenThereIsNoUsableName() {
        assertEquals("BL000012", BusinessLineLabels.format("BL000012", null), "名称为空");
        assertEquals("BL000012", BusinessLineLabels.format("BL000012", " "), "名称只有空白");
        assertEquals("BL000001", BusinessLineLabels.format("BL000001", "BL000001"), "名称与编码相同，不写两遍");
        assertEquals("BL000099", BusinessLineLabels.format("BL000099", null), "不在主数据里的编码原样输出");
    }

    @Test
    void theAllLinesMarkerIsWrittenOut() {
        assertEquals("全部业务线", BusinessLineLabels.format(BusinessLineLabels.ALL_BUSINESS_LINES, null));
        assertEquals("全部业务线", BusinessLineLabels.format(BusinessLineLabels.ALL_BUSINESS_LINES, "某条业务线"), "通配不显示某一条业务线的名字");
        assertEquals("*", BusinessLineLabels.ALL_BUSINESS_LINES);
    }

    @Test
    void anEmptyCodeStaysAsItWas() {
        assertNull(BusinessLineLabels.format(null, "保费分期"), "编码为空时不拿名称顶替：调用方按空值处理");
        assertEquals("", BusinessLineLabels.format("", "保费分期"));
    }

    /** 独立 MCP 进程的目录类不依赖 workhub-model，自己写了一遍同一条规则；这里对照两边对同一组输入的输出。 */
    @Test
    void theStandaloneMcpCatalogWritesTheSameLabels() {
        McpResourceCatalog catalog = new McpResourceCatalog(List.of(
                new McpResourceCatalog.BusinessLine("BL000001", "保费分期", "scf", List.of(), List.of(), true),
                new McpResourceCatalog.BusinessLine("BL000012", " ", null, List.of(), List.of(), true),
                new McpResourceCatalog.BusinessLine("BL000003", "BL000003", null, List.of(), List.of(), true)), List.of(), List.of(),
                List.of(), Map.of(), Map.of());

        // 目录里有的：名称由目录自己取；没有的（BL000099）按「没有名称」对照
        for (String[] row : new String[][]{{"BL000001", "保费分期"}, {"BL000012", " "}, {"BL000003", "BL000003"},
                {"BL000099", null}, {"*", null}}) {
            assertEquals(BusinessLineLabels.format(row[0], row[1]), catalog.businessLineLabel(row[0]), row[0]);
        }
        assertEquals(List.of("保费分期（BL000001）", "BL000012"), catalog.businessLineLabels(List.of("BL000001", "BL000012")));
        assertEquals(List.of(), catalog.businessLineLabels(null));
    }
}
