package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 轮次执行范围快照（REQ-c051a911，REQ-a94537c5 增推理档位快照）：objective 是本轮的使用者消息（系统发起的轮次为平台写入的首条消息），
 * scopes 是入队时员工的授权范围，reasoningLevel 是入队时解析的 CLI 推理档位（API 通道或存量轮次可空）。
 * 运行只以这份快照做范围与参数校验，后续修改员工或会话配置不影响已入队的轮次。
 */
public record AgentRunSpec(@Size(max = 12000) String objective,
                           @NotNull @Size(max = 100) List<@Valid AgentScope> scopes,
                           @Size(max = 32) String reasoningLevel) {
    public AgentRunSpec {
        objective = objective == null ? "" : objective;
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }

    public AgentRunSpec(String objective, List<AgentScope> scopes) {
        this(objective, scopes, null);
    }
}
