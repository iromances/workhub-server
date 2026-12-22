package cn.aslight.workhub.model.agent;

import java.util.List;

/** 创建和编辑数字员工共用的模型目录。只展示模型名和推理档位，实际绑定由服务端解析。 */
public record AgentConfigurationModelsResponse(List<Model> models, boolean partial,
                                               String currentModel, String currentReasoningLevel,
                                               boolean currentAvailable) {
    public record Model(String name, List<String> reasoningLevels, String defaultReasoningLevel) { }
}
