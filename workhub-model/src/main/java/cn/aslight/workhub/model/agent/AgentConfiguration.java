package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;

/** 工作台 Agent 的配置；凭据始终留在既有 AI 接入配置中。AI 能力由员工描述引导、经平台 MCP 自行选择。 */
public record AgentConfiguration(
        @NotBlank @Size(max = 128) String name,
        /** 员工描述：说明该员工是谁、主要职责是什么；对话轮次与任务运行的提示词均据此行动。 */
        @NotBlank @Size(max = 12000) String description,
        @NotNull @Positive Long providerConfigId,
        @Size(max = 128) String model,
        /** 员工负责的业务线与环境；空列表表示不限。 */
        @NotNull @Size(max = 100) List<@Valid AgentScope> scopes,
        /**
         * 岗位字典 agentPosition 的编码；可选，空表示未设置。
         * REQ-33693caf：预警级别、预警方式与并行轮次不再是数字员工的配置（通报由巡检的通报策略决定）；
         * 存量 JSON 里的旧键读取时被忽略，由迁移清掉。
         */
        @Size(max = 64) String position) {
    public AgentConfiguration {
        scopes = scopes == null ? null : List.copyOf(scopes);
        position = position == null || position.isBlank() ? null : position.trim();
    }

    public boolean allowsScope(AgentScope scope) {
        return scopes != null && (scopes.isEmpty() || scopes.contains(scope));
    }
}
