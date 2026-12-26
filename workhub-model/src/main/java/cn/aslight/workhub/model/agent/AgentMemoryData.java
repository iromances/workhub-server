package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 记忆元数据。正文仅在正式版本中保存，运行记录与操作回执只引用版本。 */
public final class AgentMemoryData {
    private AgentMemoryData() {}

    public record Head(String agentId, String storeId, String currentVersionId, long generation,
                       String state, LocalDateTime updatedAt) {}

    public record Version(String versionId, String agentId, String parentId, String manifestSha256,
                          int entryCount, String origin, String actor, String runId, LocalDateTime createdAt) {}

    public record Grant(String grantId, String kind, String sourceAgentId, String entryId,
                        String entryRevision, String targetAgentId, long ownerId, String lineCode,
                        String envCode, String status, Long reviewerId, LocalDateTime expiresAt,
                        long version, String reason, LocalDateTime createdAt) {
        public AgentScope scope() { return pair(lineCode, envCode); }
    }

    public record Binding(String conversationId, String agentId, String lineCode, String envCode,
                          String lastRunId, String boundaryHash, int safeFromOrdinal,
                          String sessionStore, long version) {
        public AgentScope scope() { return pair(lineCode, envCode); }
    }

    public enum Mode { PRIVATE, SCOPED, CONTROLLED, NONE }

    public record Context(String runId, String conversationId, String agentId, long actorId,
                          String source, String sourceRef, Mode memoryMode, String lineCode, String envCode,
                          String boundaryHash, String consumedRefs, int safeFromOrdinal, long generation,
                          String status, String executionId, String leaseHash) {
        public AgentScope scope() { return pair(lineCode, envCode); }
        public boolean canRead() { return memoryMode == Mode.PRIVATE || memoryMode == Mode.SCOPED; }
        public Context consumed(String refs) {
            return new Context(runId, conversationId, agentId, actorId, source, sourceRef, memoryMode, lineCode, envCode,
                    boundaryHash, refs, safeFromOrdinal, generation, status, executionId, leaseHash);
        }
        /** 存储核验不过时降级：本轮不读不写记忆，其余授权依据不变。 */
        public Context withoutMemory() {
            return new Context(runId, conversationId, agentId, actorId, source, sourceRef, Mode.NONE, lineCode, envCode,
                    boundaryHash, consumedRefs, 0, 0, status, executionId, leaseHash);
        }
    }

    public record Operation(String operationId, String agentId, long actorId, String operation,
                            String requestKey, String payloadHash, long expectedGeneration, String state,
                            String versionId, String planRef, String resultRef, LocalDateTime createdAt) {}

    private static AgentScope pair(String line, String environment) {
        if (line == null && environment == null) return null;
        if (line == null || line.isBlank() || environment == null || environment.isBlank()) {
            throw new IllegalStateException("记忆范围记录不完整");
        }
        return new AgentScope(line, environment);
    }
}
