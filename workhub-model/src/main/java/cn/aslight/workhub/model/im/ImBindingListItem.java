package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * Agent 接入管理页的绑定列表里的一项（REQ-f28567e3，Design 3.4）：GET /api/agents/integration/bindings。
 * agentEnabled 是数字员工自己的启停（停用的员工不会被连接器拉到的任务运行）；ownerUserName 在数字员工已被删除时为空；
 * online 以 45 秒内有心跳为准。
 */
public record ImBindingListItem(String agentId, String agentName, boolean agentEnabled, String ownerUserName,
                                String ownerDisplayName, String platformAgentId, String platformAgentName, String runMode,
                                String status, boolean online, LocalDateTime lastHeartbeatAt, boolean shared,
                                LocalDateTime updatedAt) {
}
