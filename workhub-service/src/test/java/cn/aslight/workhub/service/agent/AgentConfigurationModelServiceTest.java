package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ai.AiProviderConfigMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse.Model;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.ai.CodexModelCatalogResponse;
import cn.aslight.workhub.model.ai.CodexModelCatalogResponse.ReasoningEffort;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService.Selection;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.CodexModelCatalogService;
import cn.aslight.workhub.service.ai.ZCodeModelCatalogService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.DictService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentConfigurationModelServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AgentMapper agents = mock(AgentMapper.class);
    private final AiProviderConfigMapper providers = mock(AiProviderConfigMapper.class);
    private final AiProviderConfigService providerService = mock(AiProviderConfigService.class);
    private final CodexModelCatalogService codex = mock(CodexModelCatalogService.class);
    private final ZCodeModelCatalogService zcode = mock(ZCodeModelCatalogService.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private AgentOptionsService options;
    private AgentConfigurationModelService service;

    @BeforeEach
    void setup() {
        var lines = mock(BusinessLineMapper.class);
        var access = new AgentAccessService(permissions, lines, agents, json);
        options = new AgentOptionsService(access, agents, providerService, lines, mock(DictService.class), zcode, codex, json);
        service = new AgentConfigurationModelService(access, agents, providers, options, json);
        var user = new SysUserEntity();
        user.setUserName("owner");
        user.setId(1L);
        when(permissions.requireActiveUser("owner")).thenReturn(user);
        when(permissions.permissionCodes(1L)).thenReturn(List.of("agent:view"));
    }

    @Test
    void mergesDisplayNamesButResolvesOnlyAnExactPairAndKeepsTheQualifiedKey() {
        var cli = provider(20, "ZCODE", "private-a/glm", "low");
        var api = provider(5, null, "glm", "HIGH");
        var disabled = provider(1, "CODEX", "glm", "high");
        disabled.setEnabled(false);
        when(providers.findAll()).thenReturn(List.of(cli, disabled, api));
        when(zcode.query(any())).thenReturn(catalog(
                model("private-a/glm", " glm ", "low", "high"),
                model("private-b/glm", "glm", "max", "high")));

        var result = service.options(null, false, "owner");
        assertEquals(List.of(new Model("glm", List.of("high", "low", "max"), "high")), result.models());
        assertFalse(result.partial());
        assertNull(result.currentModel());
        assertNull(result.currentReasoningLevel());
        assertFalse(json.writeValueAsString(result).contains("private"));
        assertEquals(new Selection(5L, "glm", "high"), service.resolve("glm", "high", null));
        assertEquals(new Selection(20L, "private-b/glm", "max"), service.resolve("glm", "max", null));
        assertThrows(IllegalArgumentException.class, () -> service.resolve("glm", "medium", null));
        assertThrows(IllegalArgumentException.class, () -> service.resolve("glm", null, null));
        assertThrows(IllegalArgumentException.class, () -> service.resolve("private-a/glm", "low", null));
        employee(5, null, null);
        var edited = service.options("a1", false, "owner");
        assertTrue(edited.currentAvailable());
        assertEquals("high", edited.currentReasoningLevel());
        employee(20, "glm", "high");
        assertFalse(service.options("a1", false, "owner").currentAvailable());
        verify(zcode).query(any());
        verifyNoInteractions(codex);
    }

    @Test
    void keepsTheCurrentBindingAndSharesTheCatalogAndDefaultEffortWithChat() {
        var cli = provider(20, "ZCODE", "private-a/glm", "low");
        var api = provider(5, null, "glm", "high");
        var current = employee(20, "private-b/glm", "max");
        when(providers.findAll()).thenReturn(List.of(api, cli));
        when(providerService.requireExisting(20L)).thenReturn(cli);
        when(permissions.permissionCodes(1L)).thenReturn(List.of("agent:view", "agent:task:view"));
        when(zcode.query(any())).thenReturn(catalog(
                model("private-a/glm", "glm", "low", "high"),
                model("private-b/glm", "glm", "max", "high")));
        var result = service.options("a1", false, "owner");
        assertEquals("glm", result.currentModel());
        assertEquals("max", result.currentReasoningLevel());
        assertTrue(result.currentAvailable());
        assertEquals(new Selection(20L, "private-b/glm", "high"), service.resolve("glm", "high", current));
        assertEquals(new Selection(20L, "private-a/glm", "low"), service.resolve("glm", "low", current));
        var chat = options.modelOptions("a1", false, "owner");
        assertEquals("private-b/glm", chat.defaultModel());
        assertEquals("max", chat.defaultReasoningLevel());
        verify(zcode).query(any());
        service.options("a1", true, "owner");
        verify(zcode, times(2)).query(any());

        cli.setEnabled(false);
        var inactive = service.options("a1", false, "owner");
        assertFalse(inactive.currentAvailable());
        assertEquals("glm", inactive.currentModel());
        assertEquals("max", inactive.currentReasoningLevel());
        assertThrows(IllegalArgumentException.class, () -> service.resolve("glm", "max", current));
        assertEquals(new Selection(5L, "glm", "high"), service.resolve("glm", "high", current));
    }

    /** REQ-f92878e9：另一台机器保存的员工带着那台机器的供应商标识，在本机按模型名视为同一项；多个供应商提供时仍提示重选。 */
    @Test
    void treatsAModelSavedOnAnotherMachineAsAvailableWhenOnlyOneLocalProviderOffersIt() {
        var cli = provider(20, "ZCODE", "private-a/glm", "low");
        var current = employee(20, "other-machine/glm", "high");
        when(providers.findAll()).thenReturn(List.of(cli));
        when(zcode.query(any())).thenReturn(catalog(model("private-a/glm", "glm", "low", "high")));
        var result = service.options("a1", false, "owner");
        assertTrue(result.currentAvailable());
        assertEquals("glm", result.currentModel());
        assertEquals("high", result.currentReasoningLevel());
        assertEquals(new Selection(20L, "private-a/glm", "high"), service.resolve("glm", "high", current));

        // 目录有缓存，第二个场景要强制刷新
        when(zcode.query(any())).thenReturn(catalog(
                model("private-a/glm", "glm", "low", "high"),
                model("private-b/glm", "glm", "max", "high")));
        assertFalse(service.options("a1", true, "owner").currentAvailable());
    }

    @Test
    void isolatesUnavailableDirectoriesAndNeverExposesPathsOrReplacesHistoricalValues() {
        var cli = provider(20, "ZCODE", "private-a/glm", "high");
        var api = provider(5, null, "other", "low");
        employee(20, null, null);
        when(providers.findAll()).thenReturn(List.of(api, cli));
        when(zcode.query(any())).thenThrow(new IllegalStateException("private/secret/path"));
        var result = service.options("a1", false, "owner");
        assertTrue(result.partial());
        assertFalse(result.currentAvailable());
        assertEquals("glm", result.currentModel());
        assertEquals("high", result.currentReasoningLevel());
        assertEquals(List.of(new Model("other", List.of("low"), "low")), result.models());
        assertFalse(json.writeValueAsString(result).contains("private"));
        when(providers.findAll()).thenReturn(List.of(cli));
        assertTrue(service.options(null, false, "owner").models().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> service.resolve("glm", "high", null));
    }

    @Test
    void acceptsAnEmptyEffortOnlyWhenThereAreNoLevels() {
        var cli = provider(4, "ZCODE", "private-a/glm", "high");
        when(providers.findAll()).thenReturn(List.of(cli));
        when(zcode.query(any())).thenReturn(catalog(model("private-a/auto", "auto")));
        assertEquals(List.of(new Model("auto", List.of(), null)), service.options(null, false, "owner").models());
        assertEquals(new Selection(4L, "private-a/auto", null), service.resolve("auto", null, null));
        assertThrows(IllegalArgumentException.class, () -> service.resolve("auto", "high", null));
    }

    @Test
    void loadsIndependentCatalogsTogetherAndKeepsWorkingModelsWhenOneFails() {
        var slow = provider(1, "CODEX", "first", "high");
        var available = provider(2, "ZCODE", "vendor/second", "low");
        when(providers.findAll()).thenReturn(List.of(slow, available));
        var secondStarted = new CountDownLatch(1);
        when(codex.query(any())).thenAnswer(call -> {
            assertTrue(secondStarted.await(3, TimeUnit.SECONDS), "第二个目录不应等待第一个目录完成");
            throw new IllegalStateException("目录不可用");
        });
        when(zcode.query(any())).thenAnswer(call -> {
            secondStarted.countDown();
            return catalog(model("vendor/second", "second", "low"));
        });
        var result = service.options(null, false, "owner");
        assertTrue(result.partial());
        assertEquals(List.of(new Model("second", List.of("low"), "low")), result.models());
    }

    @Test
    void checksViewAndOwnershipBeforeLoadingAnyCatalog() {
        when(permissions.permissionCodes(1L)).thenReturn(List.of());
        assertThrows(AccessDeniedException.class, () -> service.options(null, true, "owner"));
        when(permissions.permissionCodes(1L)).thenReturn(List.of("agent:view"));
        when(agents.findAgent("a1")).thenReturn(new AgentDefinitionEntity("a1", "测试", "{}", true, "other", 1, null, null));
        assertThrows(AccessDeniedException.class, () -> service.options("a1", true, "owner"));
        verifyNoInteractions(providers, zcode, codex);
    }

    private AgentConfiguration employee(long id, String model, String level) {
        var cfg = new AgentConfiguration("测试", "职责", id, model, List.of(), null, level);
        when(agents.findAgent("a1")).thenReturn(new AgentDefinitionEntity("a1", "测试", json.writeValueAsString(cfg),
                true, "owner", 1, null, null));
        return cfg;
    }

    private static AiProviderConfigEntity provider(long id, String cliType, String model, String level) {
        var provider = new AiProviderConfigEntity();
        provider.setId(id);
        provider.setProviderName("private name");
        provider.setCliCommand("private command");
        provider.setChannelType(cliType == null ? "API" : "CLI");
        provider.setCliType(cliType);
        provider.setDefaultModel(model);
        provider.setDefaultReasoningLevel(level);
        provider.setEnabled(true);
        provider.setVersion(1);
        return provider;
    }

    private static CodexModelCatalogResponse catalog(CodexModelCatalogResponse.Model... models) {
        return new CodexModelCatalogResponse(List.of(models), Instant.EPOCH, false);
    }

    private static CodexModelCatalogResponse.Model model(String key, String name, String... levels) {
        return new CodexModelCatalogResponse.Model(key, name, false, levels.length == 0 ? "" : levels[0],
                Arrays.stream(levels).map(level -> new ReasoningEffort(level, level)).toList());
    }
}
