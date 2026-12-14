package cn.aslight.workhub.model.agent;

import java.util.List;

/**
 * 数字员工对话页可选模型与推理强度清单（REQ-a94537c5）：只返回模型与档位，不泄露 CLI 路径、命令或认证材料。
 * 仅 CLI 接入的员工 selectable=true；API 接入返回 selectable=false 与空列表。
 */
public record AgentModelOptionsResponse(boolean selectable,
                                        String channelType,
                                        String cliType,
                                        String defaultModel,
                                        String defaultReasoningLevel,
                                        List<ModelOption> models) {
    public record ModelOption(String model,
                              String displayName,
                              boolean isDefault,
                              String defaultReasoningEffort,
                              List<ReasoningOption> supportedReasoningEfforts) {
    }

    public record ReasoningOption(String value, String label) {
    }
}
