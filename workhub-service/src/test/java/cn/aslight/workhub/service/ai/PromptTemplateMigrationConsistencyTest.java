package cn.aslight.workhub.service.ai;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验提示词迁移文件中的模板占位与代码变量白名单一一对应。
 */
class PromptTemplateMigrationConsistencyTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)}");

    @Test
    void inlineMcpTemplateAndLatestStructuredReviewCoexist() {
        String risk = TestPromptTemplates.template(AiUseCaseDefinitions.MCP_RISK_REVIEW);
        assertTrue(risk.contains("REQUIRE_APPROVAL"));
        assertTrue(risk.contains("\n\n"));
        assertFalse(risk.contains("\\n"));
        String review = TestPromptTemplates.template(AiUseCaseDefinitions.SUBMIT_TEST_REVIEW);
        assertTrue(review.contains("JSON Schema"));
        assertTrue(review.contains("PASS_WITH_NOTES"));
        assertTrue(review.contains("没有读取文件、执行命令或查看代码仓库的工具"));
    }

    @Test
    void mcpInsertMatchesColumnNamesAndPreservesQuotedContent() {
        var templates = new LinkedHashMap<String, String>();
        String sql = """
                INSERT INTO ai_use_case_config (prompt_template, provider_config_id, use_case_code)
                SELECT '一,二\\n''三''', p.id, 'mcp.risk.review' FROM (SELECT 1) p
                """;
        TestPromptTemplates.readMcpTemplates(sql, templates);
        assertEquals("一,二\n'三'", templates.get(AiUseCaseDefinitions.MCP_RISK_REVIEW));
        assertThrows(IllegalStateException.class,
                () -> TestPromptTemplates.readMcpTemplates(sql.replace("p.id,", ""), templates));
    }

    @Test
    void migrationTemplates_shouldCoverExactlyTheWhitelistedVariables() {
        for (AiUseCaseDefinitions.Definition definition : AiUseCaseDefinitions.all().values()) {
            String template = TestPromptTemplates.template(definition.code());
            Set<String> placeholders = new LinkedHashSet<>();
            Matcher matcher = PLACEHOLDER.matcher(template);
            while (matcher.find()) {
                placeholders.add(matcher.group(1));
            }
            assertEquals(definition.allowedPromptVariables(), placeholders,
                    "场景 " + definition.code() + " 的模板占位与变量白名单不一致");
        }
    }

    @Test
    void migrationTemplates_shouldDefineEveryUseCaseWithTheChatContextGuidance() {
        for (String code : AiUseCaseDefinitions.all().keySet()) {
            assertTrue(TestPromptTemplates.template(code).contains("${"),
                    "场景 " + code + " 的模板缺少数据占位");
        }
        // REQ-c051a911：任务模式的两个步进场景已随任务模式删除，数字员工只剩对话工位指引
        assertFalse(AiUseCaseDefinitions.all().containsKey("agent.api.step"));
        assertFalse(AiUseCaseDefinitions.all().containsKey("agent.cli.step"));
        String template = TestPromptTemplates.template(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT);
        // REQ-e9ff9caf：职责改为描述，以员工描述段承载 ${agentInstructions}，模板不再引用岗位名变量。
        // REQ-33693caf：岗位恢复为可选，岗位说明段由后端组装成 ${positionSection} 放在员工描述段之前，模板本身不写岗位文字。
        assertFalse(template.contains("positionName"), "场景 agent.chat.context 的模板仍引用 positionName");
        assertTrue(!template.contains("岗位") && template.contains("\n${positionSection}员工描述（说明"),
                "场景 agent.chat.context 的模板应在员工描述段之前放置 ${positionSection}，且不含岗位文字");
        assertTrue(template.contains("员工描述（说明") && template.contains("${agentInstructions}"),
                "场景 agent.chat.context 的模板缺少员工描述段");
        // 正式产出一律经对话内工具提交：报告、业务监测批次、代码交付、定时
        for (String tool : List.of("submit_report", "run_business_monitor", "submit_delivery", "update_schedule")) {
            assertTrue(template.contains(tool), "对话工位指引缺少提交方式: " + tool);
        }
        assertTrue(template.lines().noneMatch(line -> line.contains("update_duty_schedule")));
    }

    @Test
    void chatContextGuideCoversThePlatformInitiatedVerificationTurns() {
        // REQ-8537152e：平台自己起的信号核实与工单复查两类受范围轮次
        String template = TestPromptTemplates.template(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT);
        assertTrue(template.contains("【信号核实任务】") && template.contains("【工单复查任务】"));
        assertTrue(template.contains("signature 原样照抄该事件的指纹"), "核实的签名必须照抄事件指纹，自动建单才能对上");
        assertTrue(template.contains("key 用任务文本里该事件的序号"));
        assertTrue(template.contains("RESOLVED") && template.contains("UNVERIFIED"));
        assertTrue(template.contains("子代理只读、不单独提交报告，由你汇总后统一提交"));
        assertTrue(template.contains("平台发起的核实任务时"), "平台发起的核实任务也要提交正式报告");
        // 迁移只追加数据指南，不覆盖管理员维护的内容
        String sql = TestPromptTemplates.migrationSql("V20261219_120000__patrol_signal_prompt.sql");
        assertTrue(sql.contains("CONCAT(plain_value, CHAR(10), CHAR(10), '【信号事件核实】"));
        assertTrue(sql.contains("AND plain_value NOT LIKE '%【信号事件核实】%'"), "重复执行不会追加两遍");
        assertTrue(sql.contains("modify_by = 'flyway-patrol-signal'") && sql.contains("prompt_checksum <> SHA2(@tpl, 256)"));
    }
}
