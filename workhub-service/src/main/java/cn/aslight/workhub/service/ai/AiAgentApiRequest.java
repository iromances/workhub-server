package cn.aslight.workhub.service.ai;

/** 接入、模型和推理强度来自轮次快照。旧快照缺少强度时沿用接入默认值。 */
public record AiAgentApiRequest(Long providerConfigId, String model, String prompt, int timeoutSeconds,
                                int expectedProviderVersion, String expectedApiProtocol, String reasoningLevel) {
    public AiAgentApiRequest(Long providerConfigId, String model, String prompt, int timeoutSeconds,
                             int expectedProviderVersion, String expectedApiProtocol) {
        this(providerConfigId, model, prompt, timeoutSeconds, expectedProviderVersion, expectedApiProtocol, null);
    }
}
