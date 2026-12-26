package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ai.AiProviderConfigMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse;
import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse.Model;
import cn.aslight.workhub.model.agent.AgentModelOptionsResponse;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.AiCliType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 配置表单按显示名合并模型，保存时仍按每个接入的完整模型标识和档位校验。 */
@Service
public class AgentConfigurationModelService {
    private static final Logger log = LoggerFactory.getLogger(AgentConfigurationModelService.class);
    private final AgentAccessService access;
    private final AgentMapper agents;
    private final AiProviderConfigMapper providers;
    private final AgentOptionsService options;
    private final ObjectMapper json;

    public AgentConfigurationModelService(AgentAccessService access, AgentMapper agents, AiProviderConfigMapper providers,
                                          AgentOptionsService options, ObjectMapper json) {
        this.access = access;
        this.agents = agents;
        this.providers = providers;
        this.options = options;
        this.json = json;
    }

    public AgentConfigurationModelsResponse options(String agentId, boolean forceRefresh, String user) {
        var actor = access.actor(user);
        actor.require("agent:view");
        AgentConfiguration existing = null;
        if (agentId != null && !agentId.isBlank()) {
            var agent = agents.findAgent(agentId);
            access.requireAgentManage(actor, agent);
            existing = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        }
        var catalog = catalog(existing, forceRefresh);
        var models = catalog.groups().entrySet().stream().map(entry -> {
            List<Candidate> candidates = entry.getValue();
            var levels = candidates.stream().flatMap(item -> item.levels().stream()).distinct().toList();
            String preferred = candidates.stream().map(Candidate::defaultLevel)
                    .filter(Objects::nonNull).findFirst().orElse(null);
            return new Model(entry.getKey(), levels, preferred);
        }).toList();
        return new AgentConfigurationModelsResponse(models, catalog.partial(), catalog.currentName(),
                catalog.currentLevel(), catalog.currentAvailable());
    }

    /** 只能在同一条候选上同时满足模型和档位。无可调档位时才接受空值。 */
    public Selection resolve(String model, String reasoningLevel, AgentConfiguration existing) {
        String name = clean(model);
        if (name == null) throw new IllegalArgumentException("请选择模型");
        String level = clean(reasoningLevel);
        var candidates = catalog(existing, false).groups().getOrDefault(name, List.of());
        if (level == null && candidates.stream().anyMatch(item -> !item.levels().isEmpty())) {
            throw new IllegalArgumentException("请选择推理强度");
        }
        for (var candidate : candidates) {
            if (level == null || candidate.levels().contains(level)) {
                return new Selection(candidate.providerId(), candidate.key(), level);
            }
        }
        throw new IllegalArgumentException("所选模型或推理强度不可用，请刷新模型列表后重新选择");
    }

    private Catalog catalog(AgentConfiguration existing, boolean refresh) {
        // 一次取得配置及其版本，避免逐个接入查库。目录缓存和响应均不保留接入实体。
        var all = providers.findAll();
        Long currentId = existing == null ? null : existing.providerConfigId();
        var bound = all.stream().filter(p -> p.getId().equals(currentId)).findFirst().orElse(null);
        String key = existing == null ? null : clean(existing.model());
        String level = existing == null ? null : clean(existing.reasoningLevel());
        if (bound != null) {
            if (key == null) key = clean(bound.getDefaultModel());
            if (level == null) level = clean(bound.getDefaultReasoningLevel());
            if ("API".equalsIgnoreCase(bound.getChannelType())) level = apiLevel(level);
        }
        // 原接入被停用、删除或目录读取失败时，也不能把 ZCode 的供应商前缀显示在表单里。
        String name = key;
        if (key != null && (bound == null || AiCliType.is(bound, "ZCODE"))) {
            name = key.substring(key.indexOf('/') + 1);
        }
        boolean available = false;
        boolean partial = false;
        Map<String, List<Candidate>> groups = new LinkedHashMap<>();
        var enabled = all.stream().filter(p -> Boolean.TRUE.equals(p.getEnabled())).toList();
        var results = loadCandidates(enabled, refresh);
        for (int i = 0; i < enabled.size(); i++) {
            var provider = enabled.get(i);
            var result = results.get(i);
            if (result.state() != Future.State.SUCCESS) {
                // 异常原文可能包含本地路径或命令，不能透传到界面或日志。
                var failure = result.isCancelled() ? null : result.exceptionNow();
                if (failure instanceof Error error) throw error;
                log.warn("数字员工模型目录读取失败，配置编号={}，原因={}", provider.getId(),
                        failure == null ? "超时" : failure.getClass().getSimpleName());
                partial = true;
                continue;
            }
            int currentMatches = 0;
            var candidates = result.resultNow();
            for (var candidate : candidates) {
                groups.computeIfAbsent(candidate.name(), ignored -> new ArrayList<>()).add(candidate);
            }
            if (!provider.getId().equals(currentId)) continue;
            // 本机目录里有完全相同的完整标识时只认它；没有（在另一台机器上保存的）才按模型名匹配。
            String currentKey = key;
            boolean registeredHere = currentKey != null && candidates.stream().anyMatch(candidate -> candidate.key().equals(currentKey));
            for (var candidate : candidates) {
                if (candidate.matches(key, registeredHere)) {
                    name = candidate.name();
                    // 只存模型名（旧版 ZCode）或另一台机器的标识，而多个供应商都提供这个模型时，运行无法确定用哪个，提示主动重选。
                    currentMatches++;
                    available = currentMatches == 1 && (candidate.levels().isEmpty()
                            || (level != null && candidate.levels().contains(level)));
                }
            }
        }
        // 稳定排序保留同一接入内的目录顺序，原有的完整模型标识优先于同名的其它供应商。
        String originalKey = key;
        var priority = Comparator.comparing((Candidate c) -> !c.providerId().equals(currentId))
                .thenComparing(Candidate::providerId)
                .thenComparing(c -> !c.providerId().equals(currentId) || !c.key().equals(originalKey));
        groups.values().forEach(items -> items.sort(priority));
        return new Catalog(groups, partial, name, level, available);
    }

    /** 单次 CLI 查询可等待 35 秒。并行加载，按原顺序汇总，在前端请求超时前返回可用部分。 */
    private List<Future<List<Candidate>>> loadCandidates(List<AiProviderConfigEntity> enabled, boolean refresh) {
        if (enabled.isEmpty()) return List.of();
        var tasks = enabled.stream().<Callable<List<Candidate>>>map(p -> () -> candidates(p, refresh)).toList();
        try (var pool = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory())) {
            return pool.invokeAll(tasks, 40, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型查询已中断", ex);
        }
    }

    private List<Candidate> candidates(AiProviderConfigEntity provider, boolean refresh) {
        String model = clean(provider.getDefaultModel());
        String level = clean(provider.getDefaultReasoningLevel());
        if ("API".equalsIgnoreCase(provider.getChannelType())) {
            // API 没有逐模型能力目录，只能承诺已配置的组合。
            if (model == null || model.length() > 128 || (level != null && level.length() > 32)) return List.of();
            level = apiLevel(level);
            return List.of(new Candidate(provider.getId(), model, model, level == null ? List.of() : List.of(level), level, false));
        }
        if (!"CLI".equalsIgnoreCase(provider.getChannelType())) return List.of();
        String cliType = AiCliType.resolve(provider.getCliType(), provider.getCliCommand());
        var result = new ArrayList<Candidate>();
        for (var option : options.loadCliModels(provider, cliType, refresh)) {
            String key = clean(option.model());
            String name = clean(option.displayName());
            if (key == null || key.length() > 128 || name == null || name.length() > 256) continue;
            var levels = option.supportedReasoningEfforts().stream()
                    .map(AgentModelOptionsResponse.ReasoningOption::value)
                    .map(AgentConfigurationModelService::clean).filter(Objects::nonNull)
                    .filter(value -> value.length() <= 32).distinct().toList();
            if (levels.isEmpty() && !option.supportedReasoningEfforts().isEmpty()) continue;
            String preferred = key.equals(model) && level != null && levels.contains(level)
                    ? level : clean(option.defaultReasoningEffort());
            if (preferred == null || !levels.contains(preferred)) preferred = levels.isEmpty() ? null : levels.getFirst();
            result.add(new Candidate(provider.getId(), key, name, levels, preferred, "ZCODE".equals(cliType)));
        }
        return result;
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** API 字典使用大写，实际请求和 CLI 目录使用小写，避免同一个模型出现 HIGH 和 high 两个档位。 */
    private static String apiLevel(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    public record Selection(Long providerConfigId, String model, String reasoningLevel) { }

    private record Catalog(Map<String, List<Candidate>> groups, boolean partial, String currentName,
                           String currentLevel, boolean currentAvailable) { }

    private record Candidate(Long providerId, String key, String name, List<String> levels,
                             String defaultLevel, boolean zcode) {
        /** registeredHere：本机目录里有与存储标识完全相同的候选，此时只认完全相同；否则 ZCode 按模型名（/ 之后，不分大小写）比较。 */
        boolean matches(String current, boolean registeredHere) {
            if (key.equals(current)) return true;
            return !registeredHere && zcode && current != null
                    && key.substring(key.indexOf('/') + 1).equalsIgnoreCase(current.substring(current.indexOf('/') + 1));
        }
    }
}
