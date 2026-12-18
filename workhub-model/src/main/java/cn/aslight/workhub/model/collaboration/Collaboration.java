package cn.aslight.workhub.model.collaboration;

import cn.aslight.workhub.model.agent.AgentScope;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.List;

/** 公共请求契约。调用方身份永远来自认证或有效轮次，不从请求体反序列化。 */
public final class Collaboration {
    private Collaboration() {}

    public record Subject(String user, String agentId, String teamId, AgentScope scope) {
        public static Subject human(String user) { return new Subject(user, null, null, null); }
        public boolean delegated() { return agentId != null; }
        public String type() { return delegated() ? "AGENT" : "USER"; }
        public String id() { return delegated() ? agentId : user; }
        public String ref() { return delegated() ? "agent/" + agentId + "/by/" + user : "user/" + user; }
    }

    public interface Command {
        String requestKey();
        Long expectedVersion();
    }
    public record Result(String id, long version, String status, String traceId, String reviewState,
                         String attemptId, String approvalId) {
        public Result(String id, long version, String status, String traceId) {
            this(id, version, status, traceId, null, null, null);
        }
    }
    public record Page<T>(List<T> items, long total, int page, int size) {}
    public record Grant(@NotBlank String subjectType, @NotBlank @Size(max=100) String subjectId,
                        @Valid @NotNull AgentScope scope, @NotEmpty List<@NotBlank String> actions,
                        Instant validUntil) {}
    public record TeamInput(String requestKey, Long expectedVersion, @NotBlank @Size(max=120) String name,
                            @NotBlank String kind, @NotBlank String leaderAgentId, @NotBlank String takeoverUser,
                            @NotNull Instant validUntil, boolean enabled, boolean autoReview, String parentId,
                            @Size(max=500) @NotNull List<@Valid @NotNull Grant> grants,@Size(max=500) String reason) implements Command {
        public TeamInput(String requestKey,Long expectedVersion,String name,String kind,String leaderAgentId,
                         String takeoverUser,Instant validUntil,boolean enabled,boolean autoReview,String parentId,List<Grant> grants) {
            this(requestKey,expectedVersion,name,kind,leaderAgentId,takeoverUser,validUntil,enabled,autoReview,parentId,grants,null);
        }
    }
    public record PlanInput(String requestKey, Long expectedVersion, @NotBlank String teamId,
                            @NotBlank String agentId, @Valid @NotNull AgentScope scope,
                            @NotEmpty List<@NotBlank String> requiredChecks, @NotBlank String zoneId,
                            @Min(1) @Max(10080) int deadlineMinutes, boolean enabled,
                            @NotNull Instant initialFrom, @NotNull Long scheduleVersion) implements Command {}
    public record Window(@NotNull Instant from, @NotNull Instant to) {}
    public record NewItem(String requestKey, Long expectedVersion, @NotBlank String teamId,
                          @NotBlank String kind, @NotNull @Valid AgentScope scope, @NotNull @Valid Window window,
                          @NotBlank String assigneeAgentId, @NotBlank String reviewerAgentId,
                          @NotBlank @Size(max=4000) String objective, @NotEmpty List<@NotBlank String> requiredChecks,
                          String priority, @NotNull Instant dueAt) implements Command {}
    public record Action(String requestKey, Long expectedVersion, String reason, String assigneeAgentId,
                         Instant dueAt, String artifactId, Integer artifactVersion, String decision,
                         List<String> missingEvidence) implements Command {}
    public record DigestInput(String requestKey, Long expectedVersion, @NotBlank String teamId,
                              @NotNull Instant cutoffAt, @NotBlank @Size(max=1000) String reason) implements Command {}

    public record Team(String id, String name, String kind, String leaderAgentId, String takeoverUser,
                       boolean enabled, boolean autoReview, String parentId, LocalDateTime validUntil,
                       long version, String createdBy, LocalDateTime updatedAt) {}
    public record Plan(String id, String teamId, String agentId, String lineCode, String envCode, String checksJson,
                       String zoneId, String cronExpr, int deadlineMinutes, LocalDateTime initialFrom,
                       LocalDateTime nextTrigger, long scheduleVersion, String scheduleHash,
                       boolean enabled, long version, String createdBy, LocalDateTime updatedAt) {
        public AgentScope scope() { return new AgentScope(lineCode, envCode); }
    }
    public record Item(String id, String teamId, String parentId, String dueId, String kind, String lineCode,
                       String envCode, LocalDateTime windowFrom, LocalDateTime windowTo, String checksJson,
                       String objective, String priority, String assigneeAgentId, String reviewerAgentId,
                       String status, String reviewState, LocalDateTime originalDueAt, LocalDateTime dueAt,
                       LocalDateTime firstDeliveredAt, String attemptId, String activeArtifactId, String takenBy,
                       int returnsCount, long version, String createdBy, LocalDateTime createdAt,
                       LocalDateTime updatedAt, LocalDateTime closedAt, boolean holdEvidence) {
        public AgentScope scope() { return new AgentScope(lineCode, envCode); }
        public boolean closed() { return closedAt != null; }
    }
    public record Attempt(String id, String itemId, int sequenceNo, String purpose, String agentId,
                          String requestedBy, String viaAgent, String status, String reason, LocalDateTime dueAt,
                          String artifactId, LocalDateTime startedAt, LocalDateTime finishedAt,
                          LocalDateTime createdAt, LocalDateTime updatedAt) {
        public boolean terminal() { return finishedAt != null; }
    }
    public record Artifact(String id, String itemId, String attemptId, int versionNo, String previousId,
                           String purpose, String authorAgentId, String sourceRef, String contentHash,
                           String snapshot, String gapsJson, String state, LocalDateTime createdAt,
                           LocalDateTime deliveredAt, LocalDateTime purgedAt) {}
    public record Event(String id, String eventType, int schemaVersion, String aggregateId, long aggregateVersion,
                        String teamId, String itemId, String actorRef, String traceId, String payload,
                        int attempts, LocalDateTime createdAt) {}
}
