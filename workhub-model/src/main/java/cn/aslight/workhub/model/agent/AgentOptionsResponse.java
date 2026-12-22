package cn.aslight.workhub.model.agent;

import java.util.List;

/** 配置表单只获得选择所需信息，不返回执行命令、工作目录、API 地址或凭据。 */
public record AgentOptionsResponse(List<Provider> providers, List<Scope> scopes, List<Position> positions) {
    public record Provider(Long id, String code, String name, String channelType, String defaultModel,
                           String defaultReasoningLevel, boolean enabled) { }
    public record Scope(String businessLineCode, String businessLineName, List<String> environments) { }
    /** 岗位字典 agentPosition 的在用项（REQ-33693caf）。 */
    public record Position(String code, String name) { }
}
