package cn.aslight.workhub.service.ai;

/**
 * 接入、模型和推理强度来自轮次快照。旧快照缺少强度时沿用接入默认值。
 * apiKeyOverride 非空时用它替换接入配置的密钥（REQ-d3447596：来源为归属人的个人 AI 密钥时），只在本次调用的内存里存在。
 */
public record AiAgentApiRequest(Long providerConfigId, String model, String prompt, int timeoutSeconds,
                                int expectedProviderVersion, String expectedApiProtocol, String reasoningLevel,
                                String apiKeyOverride) {
    public AiAgentApiRequest(Long providerConfigId, String model, String prompt, int timeoutSeconds,
                             int expectedProviderVersion, String expectedApiProtocol, String reasoningLevel) {
        this(providerConfigId, model, prompt, timeoutSeconds, expectedProviderVersion, expectedApiProtocol, reasoningLevel, null);
    }

    public AiAgentApiRequest(Long providerConfigId, String model, String prompt, int timeoutSeconds,
                             int expectedProviderVersion, String expectedApiProtocol) {
        this(providerConfigId, model, prompt, timeoutSeconds, expectedProviderVersion, expectedApiProtocol, null, null);
    }
}
