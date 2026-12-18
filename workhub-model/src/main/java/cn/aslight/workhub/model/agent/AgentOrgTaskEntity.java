package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 组织任务（REQ-2f35ccc2）：上级派发（ASSIGN）或下属汇报（REPORT），轮次都在接收方运行。
 * 一个任务对应一个会话与它的首条轮次；终态由该轮次的终态推出。reported 只对派发任务有意义：
 * SENT 已回报、SKIPPED 未能回报、OFF 派发时关闭回报，未到回报时为 null。
 */
public record AgentOrgTaskEntity(String id, String kind, String relationId, String fromAgentId, String toAgentId,
                                 String lineCode, String envCode, String title, String content, LocalDateTime dueAt,
                                 boolean reportBack, String originTaskId, String originRunId, int hop, String status,
                                 String resultText, String reported, String conversationId, String runId,
                                 String requestedBy, LocalDateTime createdAt, LocalDateTime updatedAt) {
    public static final String ASSIGN = "ASSIGN";
    public static final String REPORT = "REPORT";
    public static final String OPEN = "OPEN";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    public boolean open() { return OPEN.equals(status); }
    public boolean assignment() { return ASSIGN.equals(kind); }
}
