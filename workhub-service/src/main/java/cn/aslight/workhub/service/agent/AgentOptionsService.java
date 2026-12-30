package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentModelOptionsResponse;
import cn.aslight.workhub.model.agent.AgentOptionsResponse;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.ai.CodexModelCatalogRequest;
import cn.aslight.workhub.model.ai.CodexModelCatalogResponse;
import cn.aslight.workhub.model.ai.ZCodeModelCatalogRequest;
import cn.aslight.workhub.model.system.DictQueryRequest;
import cn.aslight.workhub.service.ai.AiCliType;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.CodexModelCatalogService;
import cn.aslight.workhub.service.ai.ZCodeModelCatalogService;
import cn.aslight.workhub.service.system.DictService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
public class AgentOptionsService {
    private static final Duration CATALOG_TTL = Duration.ofMinutes(5);
    private static final int CATALOG_CACHE_LIMIT = 32;

    private final AgentAccessService access;
    private final AgentMapper mapper;
    private final AiProviderConfigService providers;
    private final BusinessLineMapper businessLines;
    private final DictService dicts;
    private final ZCodeModelCatalogService zcodeCatalog;
    private final CodexModelCatalogService codexCatalog;
    private final ObjectMapper json;
    private final Clock clock;
    /** 纯模型与推理档位清单的短时缓存（不含认证材料或本机路径），按 AI 接入 ID 与版本隔离。 */
    private final Map<CatalogKey, CachedCatalog> catalogCache = new LinkedHashMap<>();
    private final Map<CatalogKey, CompletableFuture<List<AgentModelOptionsResponse.ModelOption>>> inFlight = new HashMap<>();

    @Autowired
    public AgentOptionsService(AgentAccessService access, AgentMapper mapper, AiProviderConfigService providers,
                               BusinessLineMapper businessLines, DictService dicts, ZCodeModelCatalogService zcodeCatalog,
                               CodexModelCatalogService codexCatalog, ObjectMapper json) {
        this(access, mapper, providers, businessLines, dicts, zcodeCatalog, codexCatalog, json, Clock.systemUTC());
    }

    AgentOptionsService(AgentAccessService access, AgentMapper mapper, AiProviderConfigService providers,
                        BusinessLineMapper businessLines, DictService dicts, ZCodeModelCatalogService zcodeCatalog,
                        CodexModelCatalogService codexCatalog, ObjectMapper json, Clock clock) {
        this.access = access;
        this.mapper = mapper;
        this.providers = providers;
        this.businessLines = businessLines;
        this.dicts = dicts;
        this.zcodeCatalog = zcodeCatalog;
        this.codexCatalog = codexCatalog;
        this.json = json;
        this.clock = clock;
    }

    public AgentOptionsResponse options(String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        var providerOptions = providers.list().stream().map(p -> new AgentOptionsResponse.Provider(p.id(), p.providerCode(),
                p.providerName(), p.channelType(), p.defaultModel(), p.defaultReasoningLevel(), Boolean.TRUE.equals(p.enabled()))).toList();
        var scopes = businessLines.findAll(null).stream().filter(line -> Boolean.TRUE.equals(line.getEnabled()))
                .map(line -> new AgentOptionsResponse.Scope(line.getBusinessLineCode(), line.getBusinessLineName(),
                        line.getSupportedEnvironments() == null ? List.of() : Arrays.stream(line.getSupportedEnvironments().split(","))
                                .map(String::trim).filter(value -> !value.isEmpty()).toList())).toList();
        return new AgentOptionsResponse(providerOptions, scopes, positions());
    }

    /** 岗位选项：字典 agentPosition 的在用项，按字典排序（REQ-33693caf）。 */
    private List<AgentOptionsResponse.Position> positions() {
        return dicts.query(positionQuery(null)).stream()
                .map(item -> new AgentOptionsResponse.Position(item.code(), item.name())).toList();
    }

    static DictQueryRequest positionQuery(String enumCode) {
        var query = new DictQueryRequest();
        query.setDictType(AgentWorkbenchService.POSITION_DICT_TYPE);
        if (enumCode != null) query.setEnumCodeList(List.of(enumCode));
        return query;
    }

    /**
     * 对话页可选模型与推理强度（REQ-a94537c5）：仅 CLI 接入返回可选列表；API 接入或停用接入返回 selectable=false 且不拉起 CLI 子进程。
     * 不返回 CLI 路径、命令或认证材料。平台数字员工对全员开放，其他使用者也照常可以切换模型与推理强度（REQ-d3447596）。
     */
    public AgentModelOptionsResponse modelOptions(String agentId, boolean forceRefresh, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgentUse(actor, agent);
        var configuration = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        var provider = providers.requireExisting(configuration.providerConfigId());
        String defaultModel = configuration.model() == null || configuration.model().isBlank()
                ? provider.getDefaultModel() : configuration.model();
        String defaultReasoning = configuration.reasoningLevel() == null || configuration.reasoningLevel().isBlank()
                ? provider.getDefaultReasoningLevel() : configuration.reasoningLevel();
        if (!Boolean.TRUE.equals(provider.getEnabled()) || !"CLI".equalsIgnoreCase(provider.getChannelType())) {
            return new AgentModelOptionsResponse(false, provider.getChannelType(), null, defaultModel, defaultReasoning, List.of());
        }
        String cliType = AiCliType.resolve(provider.getCliType(), provider.getCliCommand());
        var models = loadCliModels(provider, cliType, forceRefresh);
        return new AgentModelOptionsResponse(true, provider.getChannelType(), cliType, defaultModel, defaultReasoning, models);
    }

    /** 对话和员工配置共用同一个按接入版本隔离的缓存及进行中的查询。 */
    List<AgentModelOptionsResponse.ModelOption> loadCliModels(AiProviderConfigEntity provider, String cliType, boolean forceRefresh) {
        var key = new CatalogKey(provider.getId(), provider.getVersion(), cliType);
        CompletableFuture<List<AgentModelOptionsResponse.ModelOption>> pending;
        boolean owner;
        synchronized (catalogCache) {
            CachedCatalog saved = catalogCache.get(key);
            if (!forceRefresh && saved != null && clock.instant().isBefore(saved.fetchedAt().plus(CATALOG_TTL))) {
                return saved.models();
            }
            pending = inFlight.get(key);
            owner = pending == null;
            if (owner) {
                pending = new CompletableFuture<>();
                inFlight.put(key, pending);
                if (forceRefresh) catalogCache.remove(key);
            }
        }
        if (!owner) return awaitCatalog(pending);
        try {
            CodexModelCatalogResponse raw = "ZCODE".equals(cliType)
                    ? zcodeCatalog.query(new ZCodeModelCatalogRequest(
                            provider.getCliCommand(), provider.getCliRuntimeCommand(),
                            provider.getCliBuiltinConfigPath(), provider.getCliPersonalConfigPath(), forceRefresh))
                    : codexCatalog.query(new CodexModelCatalogRequest(
                            provider.getCliCommand(), provider.getCliWorkingDirectory(), forceRefresh));
            List<AgentModelOptionsResponse.ModelOption> mapped = raw.models().stream()
                    .map(item -> new AgentModelOptionsResponse.ModelOption(
                            item.model(),
                            item.displayName() == null || item.displayName().isBlank() ? item.model() : item.displayName(),
                            item.isDefault(),
                            item.defaultReasoningEffort(),
                            item.supportedReasoningEfforts() == null ? List.of()
                                    : item.supportedReasoningEfforts().stream()
                                            .map(effort -> new AgentModelOptionsResponse.ReasoningOption(
                                                    effort.reasoningEffort(), effort.description()))
                                            .toList()))
                    .toList();
            synchronized (catalogCache) {
                if (catalogCache.size() >= CATALOG_CACHE_LIMIT) catalogCache.remove(catalogCache.keySet().iterator().next());
                catalogCache.put(key, new CachedCatalog(mapped, clock.instant()));
            }
            pending.complete(mapped);
            return mapped;
        } catch (RuntimeException ex) {
            pending.completeExceptionally(ex);
            throw ex;
        } finally {
            synchronized (catalogCache) {
                inFlight.remove(key);
            }
        }
    }

    private static List<AgentModelOptionsResponse.ModelOption> awaitCatalog(
            CompletableFuture<List<AgentModelOptionsResponse.ModelOption>> pending) {
        try {
            return pending.get(35, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("查询可选模型已中断");
        } catch (TimeoutException ex) {
            throw new IllegalStateException("查询可选模型超时，请重试");
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException failure) throw failure;
            throw new IllegalStateException("查询可选模型失败");
        }
    }

    private record CatalogKey(Long providerId, Integer providerVersion, String cliType) { }
    private record CachedCatalog(List<AgentModelOptionsResponse.ModelOption> models, Instant fetchedAt) { }
}
