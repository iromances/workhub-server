package cn.aslight.workhub.service.ai;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-f92878e9：供应商标识是各机器 ZCode 自己登记的；写全的标识在本机不存在、而本机恰好一个供应商提供该模型时改用它。 */
class AiCliTypeTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void providerSavedOnAnotherMachineYieldsToTheOnlyLocalProviderOfThatModel() {
        var config = personal(providers("mac-provider", "glm-5.3", "GLM-5.3-Flash", "glm-5.4"));
        assertEquals(Map.of("providerId", "mac-provider", "modelId", "glm-5.4", "options", Map.of("reasoningLevel", "max")),
                AiCliType.selection("new-provider/glm-5.4", "max", config));
        // 模型名不分大小写，用本机登记的写法
        var selection = AiCliType.selection("new-provider/GLM-5.4", "high", config);
        assertEquals("mac-provider", selection.get("providerId"));
        assertEquals("glm-5.4", selection.get("modelId"));
    }

    @Test void explicitProviderIsNeverRequalifiedOtherwise() {
        // 本机登记了这个供应商：原样使用，即使别的供应商也提供同名模型
        var both = providers("new-provider", "glm-5.4");
        both.put("mac-provider", List.of("glm-5.4"));
        assertEquals(Map.of("providerId", "new-provider", "modelId", "glm-5.4", "options", Map.of("reasoningLevel", "max")),
                AiCliType.selection("new-provider/glm-5.4", "max", personal(both)));
        // 本机没有这个供应商，也没有或不止一个供应商提供该模型：同样原样使用，由后续预检说明原因
        assertEquals("new-provider", AiCliType.selection("new-provider/glm-5.4", "max", personal(providers("mac-provider", "glm-5.3"))).get("providerId"));
        assertEquals("new-provider", AiCliType.selection("new-provider/glm-5.4", "max", null).get("providerId"));
        var several = providers("vendor-a", "glm-5.4");
        several.put("vendor-b", List.of("GLM-5.4"));
        assertEquals("new-provider", AiCliType.selection("new-provider/glm-5.4", "max", personal(several)).get("providerId"));
    }

    @Test void unregisteredReasonNamesTheProviderAndWhatThisMachineOffers() {
        assertEquals("模型 new-provider/glm-5.4 指向的供应商 new-provider 不在本机 ZCode 配置的供应商规则里，本机没有供应商提供 glm-5.4",
                AiCliType.unregisteredReason("new-provider/glm-5.4", personal(providers("mac-provider", "glm-5.3"))));
        var several = providers("vendor-a", "glm-5.4");
        several.put("vendor-b", List.of("GLM-5.4"));
        assertEquals("模型 new-provider/glm-5.4 指向的供应商 new-provider 不在本机 ZCode 配置的供应商规则里，"
                        + "本机提供 glm-5.4 的供应商有（vendor-a、vendor-b），无法确定用哪个",
                AiCliType.unregisteredReason("new-provider/glm-5.4", personal(several)));
    }

    @Test void bareModelNameKeepsItsExistingRules() {
        var one = personal(providers("mac-provider", "glm-5.4"));
        assertEquals(Map.of("providerId", "mac-provider", "modelId", "glm-5.4", "options", Map.of("reasoningLevel", "high")),
                AiCliType.selection("GLM-5.4", "high", one));
        var both = providers("vendor-a", "glm-5.4");
        both.put("vendor-b", List.of("glm-5.4"));
        var ambiguous = assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("glm-5.4", "high", personal(both)));
        assertEquals("模型 glm-5.4 由本机 ZCode 的多个供应商提供（vendor-a、vendor-b），请写全 Provider/Model", ambiguous.getMessage());
        var missing = assertThrows(IllegalArgumentException.class, () -> AiCliType.selection("glm-9", "high", one));
        assertEquals("模型 glm-9 不在本机 ZCode 配置中；本机可用：mac-provider/glm-5.4", missing.getMessage());
    }

    private static LinkedHashMap<String, List<String>> providers(String id, String... models) {
        var providers = new LinkedHashMap<String, List<String>>();
        providers.put(id, List.of(models));
        return providers;
    }

    /** 本机 ZCode 个人配置里的供应商与模型清单，按登记顺序；不含任何密钥。 */
    private JsonNode personal(LinkedHashMap<String, List<String>> providers) {
        var root = json.createObjectNode().put("schemaVersion", 1);
        var rules = root.putObject("config").putObject("providerConfigRules").putArray("providerRules");
        providers.forEach((id, models) -> {
            var rule = rules.addObject();
            rule.put("providerId", id);
            var list = rule.putObject("config").putArray("personalModelIds");
            models.forEach(list::add);
        });
        return root;
    }
}
