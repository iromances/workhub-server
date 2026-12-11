package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 轮次执行范围快照（REQ-c051a911）：objective 是本轮的使用者消息（系统发起的轮次为平台写入的首条消息），
 * scopes 是入队时员工的授权范围。运行只以这份快照做范围校验，后续修改员工配置不影响已入队的轮次。
 */
public record AgentRunSpec(@Size(max = 12000) String objective,
                           @NotNull @Size(max = 100) List<@Valid AgentScope> scopes) {
    public AgentRunSpec {
        objective = objective == null ? "" : objective;
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }
}
