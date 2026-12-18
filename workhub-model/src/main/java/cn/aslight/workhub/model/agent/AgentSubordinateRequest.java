package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 给员工添加下属（REQ-2f35ccc2）：路径员工为上级，agentId 为下属。
 * businessLineCode 为空表示不限业务线；duty 是写给双方看的职责说明。
 */
public record AgentSubordinateRequest(@NotBlank @Size(max = 64) String agentId,
                                      @Size(max = 32) String businessLineCode,
                                      @Size(max = 200) String duty) {
}
