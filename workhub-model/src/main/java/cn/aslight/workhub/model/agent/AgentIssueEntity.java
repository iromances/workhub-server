package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 巡检问题即工单：同一员工内按签名跨轮聚合（REQ-c051a911 起以 agent_id + signature 唯一），状态机见 AgentIssueService。 */
public record AgentIssueEntity(
        String id, String agentId, String businessLineCode, String environmentCode,
        String domain, String signature, String title, String severity, String status,
        String analysisJson, String evidenceJson, String fixJson, String reviewJson, String deployJson,
        String firstRunId, String lastRunId, LocalDateTime firstSeenAt, LocalDateTime lastSeenAt,
        int occurrenceCount, int unseenRounds, int reopenCount, long version,
        LocalDateTime createdAt, LocalDateTime updatedAt) {
}
