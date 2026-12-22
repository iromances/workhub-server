package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentOptionsResponse;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.ai.AiProviderConfigResponse;
import cn.aslight.workhub.model.ai.CodexModelCatalogResponse;
import cn.aslight.workhub.model.ai.CodexModelCatalogResponse.Model;
import cn.aslight.workhub.model.ai.CodexModelCatalogResponse.ReasoningEffort;
import cn.aslight.workhub.model.system.DictQueryRequest;
import cn.aslight.workhub.model.system.DictResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.CodexModelCatalogService;
import cn.aslight.workhub.service.ai.ZCodeModelCatalogService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.DictService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** REQ-a94537c5：数字员工对话页可选模型与推理强度目录查询（仅 CLI 接入、按接入版本缓存、强制刷新、权限隔离）。 */
class AgentOptionsServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Instant base = Instant.parse("2026-12-12T03:00:00Z");
    private Instant currentTime = base;
    private AgentMapper mapper;
    private AiProviderConfigService providers;
    private BusinessLineMapper businessLines;
    private ZCodeModelCatalogService zcodeCatalog;
    private CodexModelCatalogService codexCatalog;
    private DictService dicts;
    private AgentOptionsService service;

    @BeforeEach
    void setUp() {
        mapper = mock(AgentMapper.class);
        providers = mock(AiProviderConfigService.class);
        businessLines = mock(BusinessLineMapper.class);
        zcodeCatalog = mock(ZCodeModelCatalogService.class);
        codexCatalog = mock(CodexModelCatalogService.class);
        dicts = mock(DictService.class);
        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            user.setId("owner".equals(name) ? 1L : 2L);
            user.setUserName(name);
            return user;
        });
        when(permissions.permissionCodes(1L)).thenReturn(List.of("agent:view", "agent:task:view"));
        when(permissions.permissionCodes(2L)).thenReturn(List.of("agent:view", "agent:task:view"));
        var access = new AgentAccessService(permissions, businessLines, mapper, json);
        var clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return currentTime; }
        };
        service = new AgentOptionsService(access, mapper, providers, businessLines, dicts, zcodeCatalog, codexCatalog, json, clock);
    }

    /** REQ-33693caf：配置表单的岗位选项取字典 agentPosition 的在用项，与接入配置、业务范围一起返回。 */
    @Test
    void optionsIncludePositionsFromTheAgentPositionDictionary() {
        when(providers.list()).thenReturn(List.of());
        when(businessLines.findAll(null)).thenReturn(List.of());
        when(dicts.query(any())).thenReturn(List.of(
                new DictResponse(1L, "agentPosition", "数字员工岗位", "OPS", "运维"),
                new DictResponse(2L, "agentPosition", "数字员工岗位", "TEST", "测试")));

        var result = service.options("owner");

        assertEquals(List.of(new AgentOptionsResponse.Position("OPS", "运维"),
                new AgentOptionsResponse.Position("TEST", "测试")), result.positions());
        var query = ArgumentCaptor.forClass(DictQueryRequest.class);
        verify(dicts).query(query.capture());
        assertEquals("agentPosition", query.getValue().getDictType());
        assertNull(query.getValue().getEnumCodeList());
    }

    @Test
    void apiProviderReturnsNonSelectableWithoutCallingCliCatalog() {
        var agent = agent("agent-1", "owner", 10L, "gpt-4o");
        var provider = provider(10L, "API", null, "gpt-4o", null, true, 1);
        when(mapper.findAgent("agent-1")).thenReturn(agent);
        when(providers.requireExisting(10L)).thenReturn(provider);

        var result = service.modelOptions("agent-1", false, "owner");
        assertFalse(result.selectable());
        assertEquals("API", result.channelType());
        assertNull(result.cliType());
        assertEquals("gpt-4o", result.defaultModel());
        assertTrue(result.models().isEmpty());
        verifyNoInteractions(zcodeCatalog, codexCatalog);
    }

    @Test
    void zcodeProviderQueriesCatalogCachesWithinTtlAndRespectsForceRefreshAndVersion() {
        var agent = agent("agent-2", "owner", 20L, null);
        var provider = provider(20L, "CLI", "ZCODE", "new-provider/glm-5.3", "medium", true, 3);
        when(mapper.findAgent("agent-2")).thenReturn(agent);
        when(providers.requireExisting(20L)).thenReturn(provider);
        when(zcodeCatalog.query(any())).thenReturn(new CodexModelCatalogResponse(List.of(
                new Model("new-provider/glm-5.4", "GLM-5.4", true, "high", List.of(
                        new ReasoningEffort("low", "低"), new ReasoningEffort("high", "高")))
        ), base, false));

        var first = service.modelOptions("agent-2", false, "owner");
        assertTrue(first.selectable());
        assertEquals("ZCODE", first.cliType());
        assertEquals("new-provider/glm-5.3", first.defaultModel());
        assertEquals("medium", first.defaultReasoningLevel());
        assertEquals(1, first.models().size());
        assertEquals("new-provider/glm-5.4", first.models().getFirst().model());
        assertEquals("GLM-5.4", first.models().getFirst().displayName());
        assertEquals(2, first.models().getFirst().supportedReasoningEfforts().size());

        // TTL 内命中缓存，不重复拉起 CLI
        currentTime = base.plusSeconds(120);
        var cached = service.modelOptions("agent-2", false, "owner");
        assertEquals(1, cached.models().size());
        verify(zcodeCatalog, times(1)).query(any());

        // forceRefresh 绕过缓存
        service.modelOptions("agent-2", true, "owner");
        verify(zcodeCatalog, times(2)).query(any());

        // 接入配置版本变化自动失效缓存
        provider.setVersion(4);
        service.modelOptions("agent-2", false, "owner");
        verify(zcodeCatalog, times(3)).query(any());

        // 停用的 CLI 接入直接不可选且不拉起子进程
        provider.setEnabled(false);
        var disabled = service.modelOptions("agent-2", false, "owner");
        assertFalse(disabled.selectable());
        assertTrue(disabled.models().isEmpty());
        verify(zcodeCatalog, times(3)).query(any());
    }

    @Test
    void codexProviderQueriesCodexCatalogAndRejectsUnauthorizedUser() {
        var agent = agent("agent-3", "owner", 30L, "gpt-5");
        var provider = provider(30L, "CLI", "CODEX", "gpt-5", "medium", true, 1);
        provider.setCliCommand("codex");
        when(mapper.findAgent("agent-3")).thenReturn(agent);
        when(providers.requireExisting(30L)).thenReturn(provider);
        when(codexCatalog.query(any())).thenReturn(new CodexModelCatalogResponse(List.of(
                new Model("gpt-5", "GPT-5", true, "medium", List.of(new ReasoningEffort("medium", "Medium")))
        ), base, false));

        var result = service.modelOptions("agent-3", false, "owner");
        assertTrue(result.selectable());
        assertEquals("CODEX", result.cliType());
        assertEquals("gpt-5", result.models().getFirst().model());
        verify(codexCatalog, times(1)).query(any());
        verifyNoInteractions(zcodeCatalog);

        assertThrows(AccessDeniedException.class, () -> service.modelOptions("agent-3", false, "other"));
    }

    @Test
    void optionsIncludesProviderDefaultReasoningLevel() {
        when(providers.list()).thenReturn(List.of(new AiProviderConfigResponse(
                1L, "zcode", "ZCode", "CLI", null, null, "new-provider/glm-5.3", "high", "STANDARD",
                null, null, null, "zcode", "ZCODE", null, null, null, null, null, null, null, null, null, true, null)));
        when(businessLines.findAll(null)).thenReturn(List.of());

        var response = service.options("owner");
        assertEquals(1, response.providers().size());
        assertEquals("high", response.providers().getFirst().defaultReasoningLevel());
    }

    private AgentDefinitionEntity agent(String id, String owner, Long providerId, String model) {
        var cfg = new AgentConfiguration("测试员工", "职责", providerId, model,
                List.of(new AgentScope("BL000012", "TEST")), null);
        var now = LocalDateTime.ofInstant(base, ZoneOffset.UTC);
        return new AgentDefinitionEntity(id, "测试员工", json.writeValueAsString(cfg), true, owner, 0, now, now,
                "MANUAL", null, "Asia/Shanghai", "SKIP", false, null, null, null, 0);
    }

    private static AiProviderConfigEntity provider(Long id, String channelType, String cliType, String defaultModel,
                                                   String defaultReasoning, boolean enabled, int version) {
        var entity = new AiProviderConfigEntity();
        entity.setId(id);
        entity.setChannelType(channelType);
        entity.setCliType(cliType);
        entity.setDefaultModel(defaultModel);
        entity.setDefaultReasoningLevel(defaultReasoning);
        entity.setEnabled(enabled);
        entity.setVersion(version);
        return entity;
    }
}
