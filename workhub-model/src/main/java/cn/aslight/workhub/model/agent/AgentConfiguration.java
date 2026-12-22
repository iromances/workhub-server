package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;

/** 工作台 Agent 的配置；凭据始终留在既有 AI 接入配置中。AI 能力由员工描述引导、经平台 MCP 自行选择。 */
public record AgentConfiguration(
        @NotBlank @Size(max = 128) String name,
        /** 员工描述：说明该员工是谁、主要职责是什么；对话轮次与任务运行的提示词均据此行动。 */
        @NotBlank @Size(max = 12000) String description,
        /** 保存时传空表示按模型和推理强度匹配，入库前必须解析为具体接入。 */
        @Positive Long providerConfigId,
        /** 自动匹配请求使用目录显示名，保存和执行使用完整模型标识。 */
        @Size(max = 256) String model,
        /** 员工负责的业务线与环境；空列表表示不限。 */
        @NotNull @Size(max = 100) List<@Valid AgentScope> scopes,
        /**
         * 岗位字典 agentPosition 的编码；可选，空表示未设置。
         * REQ-33693caf：预警级别、预警方式与并行轮次不再是数字员工的配置（通报由巡检的通报策略决定）；
         * 存量 JSON 里的旧键读取时被忽略，由迁移清掉。
         */
        @Size(max = 64) String position,
        /** 员工默认推理强度。旧配置未设置时沿用接入默认值。 */
        @Size(max = 32) String reasoningLevel) {
    public AgentConfiguration {
        scopes = scopes == null ? null : List.copyOf(scopes);
        position = position == null || position.isBlank() ? null : position.trim();
        reasoningLevel = reasoningLevel == null || reasoningLevel.isBlank() ? null : reasoningLevel.trim();
    }

    public AgentConfiguration(String name, String description, Long providerConfigId, String model,
                              List<AgentScope> scopes, String position) {
        this(name, description, providerConfigId, model, scopes, position, null);
    }

    public AgentConfiguration withModel(Long providerId, String modelId, String reasoning) {
        return new AgentConfiguration(name, description, providerId, modelId, scopes, position, reasoning);
    }

    public boolean allowsScope(AgentScope scope) {
        return scopes != null && (scopes.isEmpty() || scopes.contains(scope));
    }
}
