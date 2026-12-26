package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/** CLI 协议与模型厂商分开；GLM 也可以由其他 CLI 调用。 */
public final class AiCliType {
    private AiCliType() { }

    public static String resolve(String configured, String command) {
        if (configured != null && !configured.isBlank()) {
            String type = configured.trim().toUpperCase(Locale.ROOT);
            if (!Set.of("CODEX", "ZCODE").contains(type)) throw new IllegalArgumentException("CLI 类型只支持 CODEX 或 ZCODE");
            return type;
        }
        String file = command == null || command.isBlank() ? "" : Path.of(command).getFileName().toString().toLowerCase(Locale.ROOT);
        if (file.equals("zcode") || file.equals("zcode.exe") || file.equals("zcode.cjs") || file.startsWith("zcode-")) return "ZCODE";
        if (file.equals("codex") || file.equals("codex.exe") || file.startsWith("codex-")) return "CODEX";
        throw new IllegalArgumentException("请明确选择 CLI 类型，不将其他 CLI 当作 Codex 执行");
    }

    public static boolean is(AiProviderConfigEntity provider, String type) {
        if (!"CLI".equalsIgnoreCase(provider.getChannelType())) return false;
        try { return type.equals(resolve(provider.getCliType(), provider.getCliCommand())); }
        catch (IllegalArgumentException ex) { return false; }
    }

    public static void validate(AiProviderConfigEntity provider) {
        String type = resolve(provider.getCliType(), provider.getCliCommand());
        if (!"ZCODE".equals(type)) return;
        requireSelection(provider.getDefaultModel(), provider.getDefaultReasoningLevel());
        if (!"STANDARD".equalsIgnoreCase(provider.getDefaultSpeedMode())) throw new IllegalArgumentException("ZCode CLI 速度使用 STANDARD；不套用其他 CLI 的速度参数");
        for (String value : new String[]{provider.getCliRuntimeCommand(), provider.getCliBuiltinConfigPath(), provider.getCliPersonalConfigPath()}) {
            if (value != null && (value.length() > 1000 || value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0)) throw new IllegalArgumentException("ZCode 运行路径无效");
        }
    }

    /** 保存前校验模型与推理档位：模型可写全 Provider/Model，也可只写模型名，供应商由运行机器解析。 */
    public static void requireSelection(String model, String reasoning) {
        if (model == null || model.length() > 128 || !model.equals(model.trim()) || model.chars().anyMatch(Character::isWhitespace)
                || model.contains("$") || model.indexOf('/') == 0 || model.endsWith("/")) throw new IllegalArgumentException("ZCode 模型必须填写 Provider/Model 标识或模型名，推理档位单独填写");
        if (reasoning == null || reasoning.isBlank() || reasoning.length() > 32 || !reasoning.equals(reasoning.trim())) throw new IllegalArgumentException("ZCode 推理档位不能为空，须使用其模型配置中的值");
    }

    public static java.util.Map<String, Object> selection(String model, String reasoning) {
        requireSelection(model, reasoning);
        if (model.indexOf('/') <= 0) throw new IllegalArgumentException("ZCode 模型必须填写 Provider/Model 标识，推理档位单独填写");
        int split = model.indexOf('/');
        return java.util.Map.of("providerId", model.substring(0, split), "modelId", model.substring(split + 1), "options", java.util.Map.of("reasoningLevel", reasoning));
    }

    /**
     * 模型只写了模型名时，按运行机器的 ZCode 个人配置补全供应商标识；写全供应商标识时原样使用（显式指定不重新限定）。
     * 例外只有一种：本机没有这个供应商，而本机恰好一个供应商提供该模型，这时改用它——供应商标识是各机器自己登记的
     * （Mac 与 Windows 不同），员工配置与运行库却跨机器共用。其余情况保持原样，由后续预检说明原因。
     */
    public static java.util.Map<String, Object> selection(String model, String reasoning, tools.jackson.databind.JsonNode personalConfig) {
        requireSelection(model, reasoning);
        if (model.indexOf('/') <= 0) return selection(qualifiedModel(model, personalConfig), reasoning);
        String local = localEquivalent(model, personalConfig);
        return selection(local == null ? model : local, reasoning);
    }

    /** 写全的供应商标识不在本机、且本机恰好一个供应商提供该模型时，返回本机的「供应商标识/模型名」；其余返回 null。 */
    static String localEquivalent(String model, tools.jackson.databind.JsonNode personalConfig) {
        if (registered(model.substring(0, model.indexOf('/')), personalConfig)) return null;
        var matches = localProviders(model.substring(model.indexOf('/') + 1), personalConfig);
        return matches.size() == 1 ? matches.keySet().iterator().next() + "/" + matches.values().iterator().next() : null;
    }

    /** 运行机器的 ZCode 个人配置里是否登记了这个供应商标识。 */
    static boolean registered(String providerId, tools.jackson.databind.JsonNode personalConfig) {
        if (personalConfig == null) return false;
        for (var rule : personalConfig.path("config").path("providerConfigRules").path("providerRules")) {
            if (providerId.equals(rule.path("providerId").asText())) return true;
        }
        return false;
    }

    /** 写全的供应商标识在本机没有可用的供应商规则时的原因，只给日志用：只有供应商标识与模型名，不含密钥和路径。 */
    public static String unregisteredReason(String model, tools.jackson.databind.JsonNode personalConfig) {
        int split = model.indexOf('/');
        String providerId = split > 0 ? model.substring(0, split) : "";
        String modelId = split > 0 ? model.substring(split + 1) : model;
        String providers = String.join("、", localProviders(modelId, personalConfig).keySet());
        return "模型 " + model + " 指向的供应商 " + providerId + " 不在本机 ZCode 配置的供应商规则里"
                + (providers.isEmpty() ? "，本机没有供应商提供 " + modelId
                : "，本机提供 " + modelId + " 的供应商有（" + providers + "），无法确定用哪个");
    }

    /** 恰好一个供应商提供该模型才通过；模型名不分大小写，调用时使用本机登记的写法。 */
    static String qualifiedModel(String model, tools.jackson.databind.JsonNode personalConfig) {
        var matches = localProviders(model, personalConfig);
        if (matches.size() == 1) return matches.keySet().iterator().next() + "/" + matches.values().iterator().next();
        java.util.List<OfferedModel> offered = offeredModels(personalConfig);
        String available = offered.stream().limit(12).map(OfferedModel::qualified).collect(java.util.stream.Collectors.joining("、"));
        if (offered.size() > 12) available += " 等 " + offered.size() + " 个";
        throw new IllegalArgumentException(matches.isEmpty()
                ? "模型 " + model + " 不在本机 ZCode 配置中；本机可用：" + (available.isEmpty() ? "无" : available)
                : "模型 " + model + " 由本机 ZCode 的多个供应商提供（" + String.join("、", matches.keySet()) + "），请写全 Provider/Model");
    }

    /** 按配置顺序列出本机提供该模型的供应商：供应商标识 → 本机登记的模型名写法。 */
    private static java.util.LinkedHashMap<String, String> localProviders(String model, tools.jackson.databind.JsonNode personalConfig) {
        var matches = new java.util.LinkedHashMap<String, String>();
        for (OfferedModel item : offeredModels(personalConfig)) {
            if (item.modelId().equalsIgnoreCase(model)) matches.putIfAbsent(item.providerId(), item.modelId());
        }
        return matches;
    }

    /** 本机 ZCode 个人配置声明的模型：供应商配置里的模型清单，以及未停用的模型规则。 */
    static java.util.List<OfferedModel> offeredModels(tools.jackson.databind.JsonNode personalConfig) {
        var offered = new java.util.ArrayList<OfferedModel>();
        if (personalConfig == null) return offered;
        var config = personalConfig.path("config");
        for (var rule : config.path("providerConfigRules").path("providerRules")) {
            for (String list : java.util.List.of("builtinModelIds", "personalModelIds")) {
                for (var id : rule.path("config").path(list)) offer(offered, rule.path("providerId").asText(), id.asText());
            }
        }
        for (String rules : java.util.List.of("providerModelRules", "manualProviderModelRules")) {
            for (var rule : config.path("modelConfigRules").path(rules)) {
                if (rule.path("config").path("enabled").asBoolean(true)) offer(offered, rule.path("providerId").asText(), rule.path("modelId").asText());
            }
        }
        return offered;
    }

    private static void offer(java.util.List<OfferedModel> offered, String providerId, String modelId) {
        boolean duplicate = offered.stream().anyMatch(item -> item.providerId().equals(providerId) && item.modelId().equals(modelId));
        if (!providerId.isBlank() && !modelId.isBlank() && !duplicate) offered.add(new OfferedModel(providerId, modelId));
    }

    private record OfferedModel(String providerId, String modelId) {
        String qualified() { return providerId + "/" + modelId; }
    }
}
