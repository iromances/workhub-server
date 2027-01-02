package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.AccountingMonitorConfigEntity;
import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.service.ai.TestPromptTemplates;
import cn.aslight.workhub.service.ops.AccountingMonitorService;
import cn.aslight.workhub.service.ops.AccountingRuleInitializer;
import cn.aslight.workhub.service.ops.grading.PatrolGradingSettings;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 临时目录下验证工位目录的创建/重建、AGENTS.md 渲染与按需写入、删除清理（REQ-5e0a9e11 T-03）。 */
class AgentWorkspaceServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    @TempDir
    Path root;
    private AgentWorkspaceService service;
    private AgentDefinitionEntity agent;
    private SysConfigService configs;
    private AgentPlatformGuide guide;

    @BeforeEach
    void setUp() {
        configs = mock(SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        var access = mock(AgentAccessService.class);
        when(access.allEnabledScopes()).thenReturn(List.of(new AgentScope("BL000012", "TEST"), new AgentScope("BL000012", "PROD")));
        guide = new AgentPlatformGuide(configs);
        service = new AgentWorkspaceService(TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                guide, access, json, root.toString());
        agent = new AgentDefinitionEntity("agent-1", "叉车运维员", json.writeValueAsString(
                new AgentConfiguration("叉车运维员", "叉车业务线的运维数字员工，负责巡检并输出报告", 1L, "model",
                        List.of(new AgentScope("BL000012", "TEST")), null)),
                true, "owner", 0, LocalDateTime.of(2026, 11, 28, 9, 0), LocalDateTime.of(2026, 11, 28, 9, 0));
    }

    @Test
    void livePatrolReadsTheActiveStandardAndBindsEachClaimToItsOwnEvidence() {
        assertFalse(service.renderAgentsMd(agent).contains("risk.ruleEvidence"));
        var settings = new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, "BL000012/TEST");
        ReflectionTestUtils.setField(service, "grading", settings);
        String text = service.renderAgentsMd(agent);
        assertTrue(text.contains("read_workhub_guide") && text.contains("patrol/severity-standard"));
        assertTrue(text.contains("risk.standardRevision") && text.contains("risk.ruleEvidence"));
        assertTrue(text.contains("automatic.computedOnly") && text.contains("排除情形"));
    }

    @Test
    void workspaceDirectoriesAreCreatedAndRebuiltWhenMissing() {
        Path workspace = service.ensureWorkspace(agent.id());
        assertTrue(Files.isDirectory(workspace.resolve("work")));
        assertTrue(Files.isDirectory(workspace.resolve("storage")));
        assertTrue(Files.isDirectory(workspace.resolve("logs")));
        // 目录被外部删除后下一次访问能重建
        assertTrue(service.deleteWorkspace(agent.id()).startsWith("已删除"));
        assertFalse(Files.exists(workspace));
        service.ensureWorkspace(agent.id());
        assertTrue(Files.isDirectory(workspace.resolve("work")));
    }

    @Test
    void agentsMdRendersAllWhitelistedVariablesForRestrictedAndUnrestrictedAgents() {
        String rendered = service.renderAgentsMd(agent);
        assertTrue(rendered.contains("叉车运维员"), rendered);
        // REQ-e9ff9caf：员工描述直接进入工位指引；REQ-33693caf：未设置岗位时不出现岗位段
        assertTrue(rendered.contains("员工描述"), rendered);
        assertTrue(rendered.contains("叉车业务线的运维数字员工，负责巡检并输出报告"), rendered);
        assertFalse(rendered.contains("岗位"), rendered);
        assertTrue(rendered.contains("BL000012/TEST"), rendered);
        assertTrue(rendered.contains("未配置平台数据指南"), rendered);
        assertFalse(rendered.contains("${"), "渲染后不允许残留占位");
        // 未限定范围的员工：范围摘要回落为“全部启用业务线”口径（平台数据指南按全部启用范围取数）
        var unrestricted = new AgentDefinitionEntity(agent.id(), agent.name(), json.writeValueAsString(
                new AgentConfiguration("不限范围", "不限范围的巡检数字员工", 1L, null, List.of(), null)),
                true, "owner", 0, agent.createdAt(), agent.updatedAt());
        String unrestrictedRendered = service.renderAgentsMd(unrestricted);
        assertTrue(unrestrictedRendered.contains("未限定（全部启用业务线及其环境）"), unrestrictedRendered);
        assertFalse(unrestrictedRendered.contains("${"), "渲染后不允许残留占位");
    }

    private AgentDefinitionEntity positioned(String position) {
        return new AgentDefinitionEntity("agent-positioned", "运维值班员", json.writeValueAsString(
                new AgentConfiguration("运维值班员", "负责巡检", 1L, "model",
                        List.of(new AgentScope("BL000012", "TEST")), position)),
                true, "owner", 0, agent.createdAt(), agent.updatedAt());
    }

    /** REQ-33693caf：设置了岗位的员工，工位指引在身份句之后渲染出岗位说明段，岗位名取字典。 */
    @Test
    void positionSectionIsRenderedAfterTheIdentitySentenceWhenPositionIsSet() {
        var dicts = mock(cn.aslight.workhub.service.system.DictService.class);
        when(dicts.query(any())).thenReturn(List.of(
                new cn.aslight.workhub.model.system.DictResponse(7L, "agentPosition", "数字员工岗位", "OPS", "运维")));
        service.setDicts(dicts);

        String rendered = service.renderAgentsMd(positioned("OPS"));

        assertTrue(rendered.startsWith("你是 WorkHub 上的数字员工「运维值班员」，按下述描述确定身份并开展工作。\n"
                + "岗位：运维。按该岗位的常规职责口径判断该做什么、怎么交付；与员工描述不一致时以员工描述为准。\n\n"
                + "员工描述（说明你是谁、主要职责是什么，行动以此为准）：\n负责巡检"), rendered);
        assertFalse(rendered.contains("${"), "渲染后不允许残留占位");
        verify(dicts).query(org.mockito.ArgumentMatchers.argThat(query ->
                "agentPosition".equals(query.getDictType()) && List.of("OPS").equals(query.getEnumCodeList())));
    }

    /** 未设置岗位：岗位段为空串，渲染结果与 v5 模板逐字相同（岗位段之外 v6 与 v5 完全一致）。 */
    @Test
    void positionSectionIsEmptyAndRenderingMatchesV5WhenPositionIsUnset() {
        String unset = service.renderAgentsMd(positioned(null));
        assertFalse(unset.contains("岗位"), unset);
        assertTrue(unset.startsWith("你是 WorkHub 上的数字员工「运维值班员」，按下述描述确定身份并开展工作。\n员工描述（"), unset);

        var definition = cn.aslight.workhub.service.ai.AiUseCaseDefinitions.require(
                cn.aslight.workhub.service.ai.AiUseCaseDefinitions.AGENT_CHAT_CONTEXT);
        Map<String, Object> variables = Map.of("agentName", "甲", "agentInstructions", "描述", "scopeSummary", "范围",
                "platformGuide", "指南", "positionSection", "");
        var renderer = new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json);
        String v5Sql = TestPromptTemplates.migrationSql("V20261219_120000__patrol_signal_prompt.sql");
        var block = java.util.regex.Pattern.compile("SET @tpl := '([\\s\\S]*?)';").matcher(v5Sql);
        assertTrue(block.find(), "v5 迁移里有模板");
        String v5 = renderer.render(block.group(1), variables, definition);
        String v6 = renderer.render(TestPromptTemplates.template(cn.aslight.workhub.service.ai.AiUseCaseDefinitions.AGENT_CHAT_CONTEXT),
                variables, definition);
        assertEquals(v5, v6, "未设置岗位时 v6 的渲染结果与 v5 逐字相同");
        assertFalse(v6.contains("${"), "渲染后没有残留占位");
    }

    /** 字典里查不到岗位名（已停用/删除）或未装配字典时，岗位段回退用编码，渲染不失败。 */
    @Test
    void positionSectionFallsBackToTheCodeWhenTheNameIsUnavailable() {
        var dicts = mock(cn.aslight.workhub.service.system.DictService.class);
        when(dicts.query(any())).thenReturn(List.of());
        service.setDicts(dicts);
        assertTrue(service.renderAgentsMd(positioned("OPS")).contains("\n岗位：OPS。按该岗位的常规职责口径"), "字典查不到时用编码");

        service.setDicts(null);
        assertTrue(service.renderAgentsMd(positioned("OPS")).contains("\n岗位：OPS。按该岗位的常规职责口径"), "未装配字典时用编码");
    }

    @Test
    void unavailableToolsSkipScenarioReadsWithoutDroppingAdministratorGuidanceOrScope() {
        var monitors = mock(AccountingMonitorService.class);
        guide.setMonitors(monitors);
        when(configs.findPlainValue(AgentPlatformGuide.CONFIG_GROUP, AgentPlatformGuide.CONFIG_KEY))
                .thenReturn("管理员要求核实口径");
        var configuration = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        var context = new AgentToolContext("run", agent.id(), "owner", configuration,
                new AgentRunSpec("如何查看监测报告", configuration.scopes()));
        String api = service.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.API);
        String cli = service.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.CLI);
        assertTrue(api.contains("本轮 API 无工具"));
        assertTrue(cli.contains("本轮未接入 WorkHub MCP"));
        for (var rendered : List.of(api, cli)) {
            assertTrue(rendered.contains("管理员要求核实口径"));
            assertTrue(rendered.contains("BL000012/TEST"));
            assertTrue(rendered.contains("SKIPPED") && rendered.contains("不得判正常"));
            assertFalse(rendered.contains("ops_account_monitor_family"));
        }
        verifyNoInteractions(monitors);
    }

    @Test
    void mcpGuideQueriesOncePerBusinessLineAndFiltersCurrentAndQueuedScopesBeforeStatistics() {
        var monitors = mock(AccountingMonitorService.class);
        var rules = mock(AccountingRuleInitializer.class);
        guide.setMonitors(monitors);
        guide.setRuleInitializer(rules);
        var testA = new AgentScope("A", "TEST");
        var prodA = new AgentScope("A", "PROD");
        var prodB = new AgentScope("B", "PROD");
        var testB = new AgentScope("B", "TEST");
        var current = new AgentConfiguration("员工", "按职责回答", 1L, "model",
                List.of(testA, prodA, prodB, new AgentScope("C", "TEST")), null);
        var updated = new AgentDefinitionEntity(agent.id(), current.name(), json.writeValueAsString(current),
                true, "owner", 1, agent.createdAt(), agent.updatedAt());
        var queued = new AgentConfiguration("员工", "按职责回答", 1L, "model",
                List.of(testA, prodA, prodB, testB), null);
        var context = new AgentToolContext("run", updated.id(), "owner", queued, new AgentRunSpec("查询", queued.scopes()));
        when(monitors.listConfigs("A", false)).thenReturn(List.of(scenario(1L, testA), scenario(2L, prodA)));
        when(monitors.listConfigs("B", false)).thenReturn(List.of(scenario(3L, prodB), scenario(4L, testB)));
        when(rules.stats(any())).thenReturn(new AccountingRuleInitializer.RuleStats(8, 4, 5, 1));
        String rendered = service.prepareAgentsMd(updated, context, AgentPlatformGuide.Channel.CLI_WITH_MCP);
        assertTrue(rendered.contains("A/TEST") && rendered.contains("A/PROD") && rendered.contains("B/PROD"));
        assertFalse(rendered.contains("B/TEST") || rendered.contains("C/TEST"));
        assertTrue(rendered.contains("生效规则=8") && rendered.contains("run_business_monitor"));
        assertTrue(rendered.contains("场景1") && rendered.contains("场景2") && rendered.contains("场景3"));
        assertFalse(rendered.contains("场景4"));
        verify(monitors).listConfigs("A", false);
        verify(monitors).listConfigs("B", false);
        verify(rules).stats(1L);
        verify(rules).stats(2L);
        verify(rules).stats(3L);
        verifyNoMoreInteractions(monitors, rules);
    }

    private static AccountingMonitorConfigEntity scenario(Long id, AgentScope scope) {
        return new AccountingMonitorConfigEntity(id, scope.businessLineCode(), null, scope.environmentCode(), null,
                "场景" + id, "ACCOUNTING_INTEGRITY", null, null, null, null, null, null, null, false, true, null, null, null);
    }

    @Test
    void agentsMdIsNotRewrittenWhenUnchangedAndRestoredWhenDrifted() throws Exception {
        Path target = service.writeAgentsMd(agent);
        String rendered = service.renderAgentsMd(agent);
        assertEquals(rendered, Files.readString(target));
        // 内容未变化时不重写（固定修改时间验证）
        var pinned = FileTime.fromMillis(java.time.Instant.parse("2026-11-01T00:00:00Z").toEpochMilli());
        Files.setLastModifiedTime(target, pinned);
        service.writeAgentsMd(agent);
        assertEquals(pinned, Files.getLastModifiedTime(target), "内容未变化时不得重写 AGENTS.md");
        // 外部篡改后重新写入恢复渲染内容
        Files.writeString(target, "被外部篡改的内容", java.nio.charset.StandardCharsets.UTF_8);
        service.writeAgentsMd(agent);
        assertEquals(rendered, Files.readString(target));
    }

    @Test
    void organizationSectionIsAppendedAfterTheTemplateAndBeforeTheChannelNote() throws Exception {
        var configuration = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        var context = new AgentToolContext("run-1", agent.id(), "owner", configuration, new AgentRunSpec("巡检", configuration.scopes()));
        String bare = service.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.CLI_WITH_MCP);
        // REQ-2f35ccc2：组织关系段在模板渲染之后追加。没有关系（或未装配）时输出与原来逐字一致
        var organization = mock(AgentOrganizationService.class);
        when(organization.guideSection(any(), any(), any())).thenReturn("");
        service.setOrganization(organization);
        assertEquals(bare, service.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.CLI_WITH_MCP));
        assertFalse(Files.exists(service.workspaceRoot(agent.id()).resolve("AGENTS.md")));
        verify(organization).guideSection("agent-1", "run-1", AgentPlatformGuide.Channel.CLI_WITH_MCP);

        // 有关系时：段落在模板之后、通道说明之前，并写进工位文件
        String section = "## 组织关系\n你负责以下数字员工的工作：\n- 「保费巡检员」：范围 BL000012/PROD\n";
        when(organization.guideSection("agent-1", "run-1", AgentPlatformGuide.Channel.API)).thenReturn(section + "\n\n");
        String api = service.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.API);
        int templateEnd = api.indexOf("未配置平台数据指南");
        int sectionAt = api.indexOf("## 组织关系");
        int noteAt = api.indexOf("本轮 API 无工具");
        assertTrue(templateEnd > 0 && templateEnd < sectionAt && sectionAt < noteAt, api);
        assertTrue(api.contains("## 组织关系\n你负责以下数字员工的工作：\n- 「保费巡检员」：范围 BL000012/PROD\n\n本轮 API 无工具"), api);
        assertFalse(Files.exists(service.workspaceRoot(agent.id()).resolve("AGENTS.md")));
        // 带工具的通道没有通道说明：段落在末尾；不带轮次标识的渲染（配置回显）同样带上
        when(organization.guideSection("agent-1", "run-1", AgentPlatformGuide.Channel.CLI_WITH_MCP)).thenReturn(section);
        assertEquals(bare + "\n\n" + section.stripTrailing(), service.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.CLI_WITH_MCP));
        when(organization.guideSection(any(), any(), any())).thenReturn(section);
        assertTrue(service.renderAgentsMd(agent).endsWith(section.stripTrailing()));
        // 管理员模板里的占位与组织关系段互不影响
        assertFalse(service.renderAgentsMd(agent).contains("${"));
    }

    @Test
    void deleteWorkspaceIsBestEffortAndToleratesMissingDirectory() throws Exception {
        Path workspace = service.ensureWorkspace(agent.id());
        Files.writeString(workspace.resolve("work").resolve("scratch.txt"), "临时文件", java.nio.charset.StandardCharsets.UTF_8);
        Files.createDirectories(workspace.resolve("storage").resolve("cli").resolve("memories"));
        assertEquals("已删除", service.deleteWorkspace(agent.id()));
        assertFalse(Files.exists(workspace));
        assertEquals("目录不存在，无需清理", service.deleteWorkspace(agent.id()));
    }

    @Test
    void theScopeSummaryAndTheMonitorLinesNameTheBusinessLineAsNameAndCode() throws Exception {
        service.setBusinessLineNames(BusinessLineNames.fixed(Map.of("BL000012", "测试业务线")));
        var monitors = mock(AccountingMonitorService.class);
        guide.setMonitors(monitors);
        var context = new AgentToolContext("run", agent.id(), "owner",
                json.readValue(agent.configurationJson(), AgentConfiguration.class),
                new AgentRunSpec("巡检", List.of(new AgentScope("BL000012", "TEST"))));
        when(monitors.listConfigs("BL000012", false)).thenReturn(List.of(
                new AccountingMonitorConfigEntity(5L, "BL000012", "叉车", "TEST", null, "场景5", "ACCOUNTING_INTEGRITY",
                        null, null, null, null, null, null, null, false, true, null, null, null)));

        String rendered = service.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.CLI_WITH_MCP);

        assertTrue(rendered.contains("测试业务线（BL000012）/TEST"), rendered);
        assertTrue(rendered.contains("业务监测配置 5 / 场景5 / 叉车（BL000012）/TEST / 类型=ACCOUNTING_INTEGRITY"), rendered);
    }
}
