package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.CodexModelCatalogResponse.Model;
import cn.aslight.workhub.model.ai.CodexModelCatalogResponse.ReasoningEffort;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 按 ZCode v1 配置规则本地解析可用模型与推理档位：合并内置规则（zcode-builtin.json）与个人配置（provider_config.json），
 * 不拉起 CLI 子进程、不访问网络，也不保留或暴露任何密钥正文。
 */
final class ZCodeModelCatalogParser {
    private static final int MAX_MODEL_KEY_LENGTH = 128;
    private static final int MAX_EFFORT_LENGTH = 32;

    private ZCodeModelCatalogParser() { }

    static List<Model> parse(JsonNode builtin, JsonNode personal, Set<String> entitledAccountProviders) {
        Set<String> entitled = entitledAccountProviders == null ? Set.of() : entitledAccountProviders;
        JsonNode builtinConfig = builtin.path("config");
        JsonNode personalConfig = personal.path("config");

        Map<String, ProviderState> templates = parseTemplates(builtinConfig.path("providerConfigRules").path("templateRules"));
        Map<String, ProviderState> builtinProviders = parseBuiltinProviders(
                builtinConfig.path("providerConfigRules").path("providerRules"), templates, entitled);
        Map<String, ProviderState> personalProviders = parsePersonalProviders(
                personalConfig.path("providerConfigRules").path("providerRules"));

        Map<String, ProviderState> effectiveProviders = mergeProviders(builtinProviders, personalProviders, templates);
        List<String> providerOrder = orderProviders(
                builtinProviders, personalProviders, effectiveProviders, stringList(personalConfig.path("providerOrder")));
        List<ModelRule> rules = compileRules(builtinConfig.path("modelConfigRules"), personalConfig.path("modelConfigRules"));

        List<Model> models = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (String providerId : providerOrder) {
            ProviderState provider = effectiveProviders.get(providerId);
            if (!isSelectableProvider(provider, templates)) continue;
            String normalizedBaseUrl = normalizeBaseUrl(provider.baseUrl);
            if (normalizedBaseUrl == null) continue;
            List<String> candidateModels = resolveOwnedOrder(
                    nonNullList(provider.builtinModelIds),
                    nonNullList(provider.personalModelIds),
                    nonNullList(provider.modelOrder));
            for (String modelId : candidateModels) {
                ResolvedModel resolved = resolveModel(rules, provider, normalizedBaseUrl, modelId);
                if (!resolved.enabled) continue;
                String key = providerId + "/" + modelId;
                if (providerId.contains("/") || key.length() > MAX_MODEL_KEY_LENGTH || !seenKeys.add(key)) continue;
                List<ReasoningEffort> efforts = resolved.reasoningValues.stream()
                        .map(value -> new ReasoningEffort(value, value))
                        .toList();
                String defaultEffort = resolved.reasoningValues.isEmpty() ? "" : resolved.reasoningValues.getLast();
                models.add(new Model(key, modelId, models.isEmpty(), defaultEffort, efforts));
            }
        }
        if (models.isEmpty()) {
            throw new IllegalStateException("本机 ZCode 配置中未找到可用模型，请检查 ZCode 供应商与模型配置");
        }
        return List.copyOf(models);
    }

    private static Map<String, ProviderState> parseTemplates(JsonNode nodes) {
        Map<String, ProviderState> templates = new LinkedHashMap<>();
        if (!nodes.isArray()) return templates;
        for (JsonNode item : nodes) {
            String templateId = nonBlankText(item.get("templateId"));
            if (templateId == null) continue;
            templates.put(templateId, ProviderState.fromTemplate(item.path("config")));
        }
        return templates;
    }

    private static Map<String, ProviderState> parseBuiltinProviders(JsonNode nodes, Map<String, ProviderState> templates,
                                                                    Set<String> entitled) {
        Map<String, ProviderState> result = new LinkedHashMap<>();
        if (!nodes.isArray()) return result;
        for (JsonNode item : nodes) {
            String providerId = nonBlankText(item.get("providerId"));
            if (providerId == null) continue;
            ProviderState state = ProviderState.fromRule(providerId, item);
            if ("zhipu-account".equals(state.accessType)) {
                state = state.withEntitled(entitled.contains(providerId));
            }
            if (state.templateId != null && templates.containsKey(state.templateId)) {
                state = templates.get(state.templateId).overlay(state, false);
            }
            result.put(providerId, state);
        }
        return result;
    }

    private static Map<String, ProviderState> parsePersonalProviders(JsonNode nodes) {
        Map<String, ProviderState> result = new LinkedHashMap<>();
        if (!nodes.isArray()) return result;
        for (JsonNode item : nodes) {
            String providerId = nonBlankText(item.get("providerId"));
            if (providerId == null) continue;
            result.put(providerId, ProviderState.fromRule(providerId, item));
        }
        return result;
    }

    private static Map<String, ProviderState> mergeProviders(Map<String, ProviderState> builtinProviders,
                                                             Map<String, ProviderState> personalProviders,
                                                             Map<String, ProviderState> templates) {
        Map<String, ProviderState> effective = new LinkedHashMap<>(builtinProviders);
        for (var entry : personalProviders.entrySet()) {
            String providerId = entry.getKey();
            ProviderState personal = entry.getValue();
            ProviderState base = effective.get(providerId);
            if (base != null) {
                effective.put(providerId, base.overlay(personal, true));
                continue;
            }
            if (personal.templateId != null && templates.containsKey(personal.templateId)) {
                effective.put(providerId, templates.get(personal.templateId).overlay(personal, false));
            } else {
                effective.put(providerId, personal);
            }
        }
        return effective;
    }

    /** 对齐 ZCode resolveProviderOrder：官方 family 置顶，其余按内置/个人与 providerOrder 合并排序。 */
    private static List<String> orderProviders(Map<String, ProviderState> builtinProviders,
                                               Map<String, ProviderState> personalProviders,
                                               Map<String, ProviderState> effectiveProviders,
                                               List<String> personalOrder) {
        List<String> family = new ArrayList<>();
        Set<String> familySet = new HashSet<>();
        for (var entry : effectiveProviders.entrySet()) {
            String group = entry.getValue().group;
            if ("zai-family".equals(group) || "bigmodel-family".equals(group)) {
                family.add(entry.getKey());
                familySet.add(entry.getKey());
            }
        }
        List<String> remainingBuiltin = builtinProviders.keySet().stream().filter(id -> !familySet.contains(id)).toList();
        Set<String> builtinSet = new HashSet<>(remainingBuiltin);
        List<String> remainingPersonal = personalProviders.keySet().stream()
                .filter(id -> !familySet.contains(id) && !builtinSet.contains(id))
                .toList();
        List<String> ordered = new ArrayList<>(family);
        ordered.addAll(resolveOwnedOrder(remainingBuiltin, remainingPersonal, personalOrder));
        return ordered;
    }

    /** 对齐 ZCode resolveOwnedOrder（Cye）：先未排入 order 的 base，再 order 中有效项，最后未排入 order 的 extra。 */
    static List<String> resolveOwnedOrder(List<String> base, List<String> extra, List<String> order) {
        List<String> uniqueBase = unique(base);
        Set<String> baseSet = new HashSet<>(uniqueBase);
        List<String> uniqueExtra = unique(extra).stream().filter(item -> !baseSet.contains(item)).toList();
        Set<String> all = new HashSet<>(uniqueBase);
        all.addAll(uniqueExtra);
        List<String> validOrder = unique(order).stream().filter(all::contains).toList();
        Set<String> orderedSet = new HashSet<>(validOrder);

        List<String> result = new ArrayList<>(all.size());
        for (String item : uniqueBase) if (!orderedSet.contains(item)) result.add(item);
        result.addAll(validOrder);
        for (String item : uniqueExtra) if (!orderedSet.contains(item)) result.add(item);
        return result;
    }

    private static boolean isSelectableProvider(ProviderState provider, Map<String, ProviderState> templates) {
        if (provider == null || "hidden".equals(provider.visibility)) return false;
        if (provider.templateId != null && !templates.containsKey(provider.templateId)) return false;
        boolean accountProvider = "zhipu-account".equals(provider.accessType);
        boolean enabled = accountProvider || !Boolean.FALSE.equals(provider.enabled);
        if (!enabled) return false;
        if (provider.apiType == null || provider.baseUrl == null) return false;
        if (accountProvider) return Boolean.TRUE.equals(provider.entitled);
        return Boolean.TRUE.equals(provider.hasApiKey);
    }

    private static List<ModelRule> compileRules(JsonNode builtinRules, JsonNode personalRules) {
        List<ModelRule> rules = new ArrayList<>();
        appendRules(rules, builtinRules.path("modelRules"), RuleKind.MODEL);
        appendRules(rules, builtinRules.path("modelApiRules"), RuleKind.MODEL_API);
        appendRules(rules, builtinRules.path("providerSiteRules"), RuleKind.PROVIDER_SITE);
        appendRules(rules, builtinRules.path("templateModelRules"), RuleKind.TEMPLATE_MODEL);
        appendRules(rules, builtinRules.path("builtinProviderModelRules"), RuleKind.PROVIDER_MODEL);
        appendRules(rules, personalRules.path("providerModelRules"), RuleKind.PROVIDER_MODEL);
        appendRules(rules, personalRules.path("manualProviderModelRules"), RuleKind.MANUAL_PROVIDER_MODEL);
        return rules;
    }

    private static void appendRules(List<ModelRule> target, JsonNode array, RuleKind kind) {
        if (!array.isArray()) return;
        for (JsonNode item : array) {
            ModelRule compiled = ModelRule.compile(kind, item);
            if (compiled != null) target.add(compiled);
        }
    }

    private static ResolvedModel resolveModel(List<ModelRule> rules, ProviderState provider,
                                              String normalizedBaseUrl, String modelId) {
        Boolean enabled = null;
        List<String> reasoningValues = null;
        for (ModelRule rule : rules) {
            if (!rule.matches(provider, normalizedBaseUrl, modelId)) continue;
            // 手动模型配置覆盖前清空前面智能规则叠加的 reasoningLevel（对齐 ZCode LAr）。
            if (rule.kind == RuleKind.MANUAL_PROVIDER_MODEL) reasoningValues = null;
            if (rule.enabled != null) enabled = rule.enabled;
            if (rule.clearsReasoning) reasoningValues = null;
            else if (rule.reasoningValues != null) reasoningValues = rule.reasoningValues;
        }
        return new ResolvedModel(Boolean.TRUE.equals(enabled), reasoningValues == null ? List.of() : reasoningValues);
    }

    /** 对齐 ZCode normalizeBaseURLForRuleMatch：校验合法 http/https URL 并去掉 query/fragment 前的路径尾斜杠。 */
    static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            URI uri = URI.create(raw.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) return null;
            if (uri.getHost() == null || uri.getHost().isBlank()) return null;
            String full = uri.toString();
            int queryIndex = full.indexOf('?');
            int hashIndex = full.indexOf('#');
            int suffixStart = queryIndex >= 0 && hashIndex >= 0
                    ? Math.min(queryIndex, hashIndex)
                    : Math.max(queryIndex, hashIndex);
            String prefix = suffixStart >= 0 ? full.substring(0, suffixStart) : full;
            String suffix = suffixStart >= 0 ? full.substring(suffixStart) : "";
            while (prefix.endsWith("/")) prefix = prefix.substring(0, prefix.length() - 1);
            return prefix + suffix;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static List<String> stringList(JsonNode node) {
        if (!node.isArray()) return List.of();
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            String text = nonBlankText(item);
            if (text != null) values.add(text);
        }
        return List.copyOf(values);
    }

    private static List<String> unique(List<String> items) {
        List<String> out = new ArrayList<>(items.size());
        Set<String> seen = new HashSet<>();
        for (String item : items) {
            if (item != null && !item.isBlank() && seen.add(item)) out.add(item);
        }
        return out;
    }

    private static List<String> nonNullList(List<String> items) {
        return items == null ? List.of() : items;
    }

    private static String nonBlankText(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }

    private enum RuleKind {
        MODEL, MODEL_API, PROVIDER_SITE, TEMPLATE_MODEL, PROVIDER_MODEL, MANUAL_PROVIDER_MODEL
    }

    private record ResolvedModel(boolean enabled, List<String> reasoningValues) { }

    private record ProviderState(
            String providerId,
            String templateId,
            Boolean enabled,
            String group,
            String visibility,
            boolean accessExplicitNull,
            String accessType,
            Boolean hasApiKey,
            Boolean entitled,
            boolean apiExplicitNull,
            String apiType,
            String baseUrl,
            List<String> builtinModelIds,
            List<String> personalModelIds,
            List<String> modelOrder) {

        static ProviderState fromTemplate(JsonNode config) {
            return fromConfig(null, null, null, config);
        }

        static ProviderState fromRule(String providerId, JsonNode rule) {
            String templateId = nonBlankText(rule.get("templateId"));
            Boolean enabled = rule.has("enabled") && rule.get("enabled").isBoolean() ? rule.get("enabled").asBoolean() : null;
            return fromConfig(providerId, templateId, enabled, rule.path("config"));
        }

        private static ProviderState fromConfig(String providerId, String templateId, Boolean enabled, JsonNode config) {
            String group = nonBlankText(config.get("group"));
            String visibility = nonBlankText(config.get("visibility"));

            boolean accessExplicitNull = config.has("access") && config.get("access").isNull();
            JsonNode access = config.path("access");
            String accessType = access.isObject() ? nonBlankText(access.get("type")) : null;
            Boolean hasApiKey = null;
            if (access.isObject() && access.has("apiKey")) {
                hasApiKey = nonBlankText(access.get("apiKey")) != null;
            }
            Boolean entitled = null;
            if (access.isObject() && access.has("entitled") && access.get("entitled").isBoolean()) {
                entitled = access.get("entitled").asBoolean();
            }

            boolean apiExplicitNull = config.has("api") && config.get("api").isNull();
            JsonNode api = config.path("api");
            String apiType = api.isObject() ? nonBlankText(api.get("type")) : null;
            String baseUrl = api.isObject() ? nonBlankText(api.get("baseUrl")) : null;

            List<String> builtinModels = config.has("builtinModelIds") && config.get("builtinModelIds").isArray()
                    ? stringList(config.get("builtinModelIds")) : null;
            List<String> personalModels = config.has("personalModelIds") && config.get("personalModelIds").isArray()
                    ? stringList(config.get("personalModelIds")) : null;
            List<String> modelOrder = config.has("modelOrder") && config.get("modelOrder").isArray()
                    ? stringList(config.get("modelOrder")) : null;

            return new ProviderState(providerId, templateId, enabled, group, visibility,
                    accessExplicitNull, accessType, hasApiKey, entitled,
                    apiExplicitNull, apiType, baseUrl, builtinModels, personalModels, modelOrder);
        }

        ProviderState withEntitled(boolean value) {
            return new ProviderState(providerId, templateId, enabled, group, visibility,
                    accessExplicitNull, accessType, hasApiKey, value,
                    apiExplicitNull, apiType, baseUrl, builtinModelIds, personalModelIds, modelOrder);
        }

        ProviderState overlay(ProviderState top, boolean preserveGroup) {
            String nextId = top.providerId != null ? top.providerId : this.providerId;
            String nextTemplate = top.templateId != null ? top.templateId : this.templateId;
            Boolean nextEnabled = top.enabled != null ? top.enabled : this.enabled;
            String nextGroup = preserveGroup ? this.group : (top.group != null ? top.group : this.group);
            String nextVisibility = top.visibility != null ? top.visibility : this.visibility;

            String nextAccessType;
            Boolean nextHasApiKey;
            Boolean nextEntitled;
            if (top.accessExplicitNull) {
                nextAccessType = null;
                nextHasApiKey = null;
                nextEntitled = null;
            } else if (top.accessType == null) {
                nextAccessType = this.accessType;
                nextHasApiKey = this.hasApiKey;
                nextEntitled = this.entitled;
            } else if (Objects.equals(this.accessType, top.accessType)) {
                nextAccessType = this.accessType;
                nextHasApiKey = top.hasApiKey != null ? top.hasApiKey : this.hasApiKey;
                nextEntitled = top.entitled != null ? top.entitled : this.entitled;
            } else {
                nextAccessType = top.accessType;
                nextHasApiKey = top.hasApiKey;
                nextEntitled = top.entitled;
            }

            String nextApiType;
            String nextBaseUrl;
            if (top.apiExplicitNull) {
                nextApiType = null;
                nextBaseUrl = null;
            } else {
                nextApiType = top.apiType != null ? top.apiType : this.apiType;
                nextBaseUrl = top.baseUrl != null ? top.baseUrl : this.baseUrl;
            }

            return new ProviderState(
                    nextId,
                    nextTemplate,
                    nextEnabled,
                    nextGroup,
                    nextVisibility,
                    false,
                    nextAccessType,
                    nextHasApiKey,
                    nextEntitled,
                    false,
                    nextApiType,
                    nextBaseUrl,
                    top.builtinModelIds != null ? top.builtinModelIds : this.builtinModelIds,
                    top.personalModelIds != null ? top.personalModelIds : this.personalModelIds,
                    top.modelOrder != null ? top.modelOrder : this.modelOrder);
        }
    }

    private record ModelRule(
            RuleKind kind,
            Pattern modelPattern,
            Pattern apiTypePattern,
            Pattern baseUrlPattern,
            String exactProviderId,
            String exactTemplateId,
            String exactModelId,
            Boolean enabled,
            boolean clearsReasoning,
            List<String> reasoningValues) {

        static ModelRule compile(RuleKind kind, JsonNode node) {
            if (node == null || !node.isObject()) return null;
            Pattern modelPattern = null;
            Pattern apiTypePattern = null;
            Pattern baseUrlPattern = null;
            String exactProviderId = null;
            String exactTemplateId = null;
            String exactModelId = null;

            switch (kind) {
                case MODEL -> {
                    modelPattern = anchoredPattern(nonBlankText(node.get("modelMatch")), true);
                    if (modelPattern == null) return null;
                }
                case MODEL_API -> {
                    modelPattern = anchoredPattern(nonBlankText(node.get("modelMatch")), true);
                    if (modelPattern == null) return null;
                    String apiMatch = nonBlankText(node.get("apiTypeMatch"));
                    if (apiMatch != null) {
                        apiTypePattern = anchoredPattern(apiMatch, false);
                        if (apiTypePattern == null) return null;
                    }
                }
                case PROVIDER_SITE -> {
                    modelPattern = anchoredPattern(nonBlankText(node.get("modelMatch")), true);
                    baseUrlPattern = anchoredPattern(nonBlankText(node.get("baseUrlMatch")), false);
                    if (modelPattern == null || baseUrlPattern == null) return null;
                    String apiMatch = nonBlankText(node.get("apiTypeMatch"));
                    if (apiMatch != null) {
                        apiTypePattern = anchoredPattern(apiMatch, false);
                        if (apiTypePattern == null) return null;
                    }
                }
                case TEMPLATE_MODEL -> {
                    exactTemplateId = nonBlankText(node.get("templateId"));
                    exactModelId = nonBlankText(node.get("modelId"));
                    if (exactTemplateId == null || exactModelId == null) return null;
                }
                case PROVIDER_MODEL, MANUAL_PROVIDER_MODEL -> {
                    exactProviderId = nonBlankText(node.get("providerId"));
                    exactModelId = nonBlankText(node.get("modelId"));
                    if (exactProviderId == null || exactModelId == null) return null;
                }
            }

            JsonNode config = node.path("config");
            Boolean enabled = config.has("enabled") && config.get("enabled").isBoolean()
                    ? config.get("enabled").asBoolean() : null;

            boolean clearsReasoning = false;
            List<String> reasoningValues = null;
            if (config.has("optionSpecs")) {
                JsonNode optionSpecs = config.get("optionSpecs");
                if (optionSpecs.isNull()) {
                    clearsReasoning = true;
                } else if (optionSpecs.isObject() && optionSpecs.has("reasoningLevel")) {
                    JsonNode reasoning = optionSpecs.get("reasoningLevel");
                    if (reasoning.isNull()) {
                        clearsReasoning = true;
                    } else if (reasoning.isObject() && reasoning.has("values")) {
                        JsonNode valuesNode = reasoning.get("values");
                        if (valuesNode.isNull()) {
                            clearsReasoning = true;
                        } else if (valuesNode.isArray()) {
                            List<String> parsed = unique(stringList(valuesNode)).stream()
                                    .filter(v -> v.length() <= MAX_EFFORT_LENGTH)
                                    .toList();
                            reasoningValues = List.copyOf(parsed);
                        }
                    }
                }
            }
            return new ModelRule(kind, modelPattern, apiTypePattern, baseUrlPattern,
                    exactProviderId, exactTemplateId, exactModelId, enabled, clearsReasoning, reasoningValues);
        }

        boolean matches(ProviderState provider, String normalizedBaseUrl, String modelId) {
            return switch (kind) {
                case PROVIDER_MODEL, MANUAL_PROVIDER_MODEL ->
                        exactProviderId.equals(provider.providerId) && exactModelId.equals(modelId);
                case TEMPLATE_MODEL ->
                        exactTemplateId.equals(provider.templateId) && exactModelId.equals(modelId);
                case MODEL ->
                        modelPattern.matcher(modelId).matches();
                case MODEL_API ->
                        modelPattern.matcher(modelId).matches()
                                && (apiTypePattern == null
                                || (provider.apiType != null && apiTypePattern.matcher(provider.apiType).matches()));
                case PROVIDER_SITE ->
                        modelPattern.matcher(modelId).matches()
                                && (apiTypePattern == null
                                || (provider.apiType != null && apiTypePattern.matcher(provider.apiType).matches()))
                                && normalizedBaseUrl != null && baseUrlPattern.matcher(normalizedBaseUrl).matches();
            };
        }

        private static Pattern anchoredPattern(String regex, boolean ignoreCase) {
            if (regex == null) return null;
            try {
                int flags = ignoreCase ? (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE) : 0;
                return Pattern.compile("^(?:" + regex + ")$", flags);
            } catch (PatternSyntaxException ex) {
                return null;
            }
        }
    }
}
