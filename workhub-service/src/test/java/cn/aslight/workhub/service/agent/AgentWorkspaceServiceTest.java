package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.system.DictResponse;
import cn.aslight.workhub.service.ai.TestPromptTemplates;
import cn.aslight.workhub.service.system.DictService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 临时目录下验证工位目录的创建/重建、AGENTS.md 渲染与按需写入、删除清理（REQ-5e0a9e11 T-03）。 */
class AgentWorkspaceServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    @TempDir
    Path root;
    private AgentWorkspaceService service;
    private AgentDefinitionEntity agent;

    @BeforeEach
    void setUp() {
        var configs = mock(SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        var dicts = mock(DictService.class);
        when(dicts.query(any())).thenReturn(List.of(new DictResponse(1L, "agentPosition", "运维", "OPS", "叉车运维员")));
        var access = mock(AgentAccessService.class);
        when(access.allEnabledScopes()).thenReturn(List.of(new AgentScope("BL000012", "TEST"), new AgentScope("BL000012", "PROD")));
        service = new AgentWorkspaceService(TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, dicts, json, root.toString());
        agent = new AgentDefinitionEntity("agent-1", "叉车运维员", json.writeValueAsString(
                new AgentConfiguration("叉车运维员", "OPS", "按职责巡检并输出报告", 1L, "model",
                        List.of(new AgentScope("BL000012", "TEST")), 20, 60, 1)),
                true, "owner", 0, LocalDateTime.of(2026, 11, 28, 9, 0), LocalDateTime.of(2026, 11, 28, 9, 0));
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
        assertTrue(rendered.contains("按职责巡检并输出报告"), rendered);
        assertTrue(rendered.contains("BL000012/TEST"), rendered);
        assertTrue(rendered.contains("未配置平台数据指南"), rendered);
        assertFalse(rendered.contains("${"), "渲染后不允许残留占位");
        // 未限定范围的员工：范围摘要回落为“全部启用业务线”口径（平台数据指南按全部启用范围取数）
        var unrestricted = new AgentDefinitionEntity(agent.id(), agent.name(), json.writeValueAsString(
                new AgentConfiguration("不限范围", "OPS", "职责", 1L, null, List.of(), 20, 60, 1)),
                true, "owner", 0, agent.createdAt(), agent.updatedAt());
        String unrestrictedRendered = service.renderAgentsMd(unrestricted);
        assertTrue(unrestrictedRendered.contains("未限定（全部启用业务线及其环境）"), unrestrictedRendered);
        assertFalse(unrestrictedRendered.contains("${"), "渲染后不允许残留占位");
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
    void deleteWorkspaceIsBestEffortAndToleratesMissingDirectory() throws Exception {
        Path workspace = service.ensureWorkspace(agent.id());
        Files.writeString(workspace.resolve("work").resolve("scratch.txt"), "临时文件", java.nio.charset.StandardCharsets.UTF_8);
        Files.createDirectories(workspace.resolve("storage").resolve("cli").resolve("memories"));
        assertEquals("已删除", service.deleteWorkspace(agent.id()));
        assertFalse(Files.exists(workspace));
        assertEquals("目录不存在，无需清理", service.deleteWorkspace(agent.id()));
    }
}
