package cn.aslight.workhub.model.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 验证草稿密钥（REQ-d3447596）：不保存。providerConfigId 为空时取第一个能直达 AIServer 的启用接入配置。
 */
public record AiPersonalKeyTestRequest(@NotBlank @Size(max = 512) String apiKey, Long providerConfigId) {
    public AiPersonalKeyTestRequest(String apiKey) {
        this(apiKey, null);
    }
}
