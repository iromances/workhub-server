package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 接入平台查询绑定状态的返回（REQ-f28567e3，Design 3.2）：GET /api/agent/integration/agents/{platformAgentId}。
 * lastHeartbeatAt 是最近一次心跳成功的时间；groups 取自平台此刻的 /me，平台调不通时为空列表。
 */
public record ImAgentStatusResponse(String workhubAgentId, String runMode, String status, LocalDateTime lastHeartbeatAt,
                                    List<ImGroupView> groups) {
}
