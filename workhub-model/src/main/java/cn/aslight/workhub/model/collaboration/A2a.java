package cn.aslight.workhub.model.collaboration;

import cn.aslight.workhub.model.agent.AgentScope;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * REQ-79894896：数字员工 A2A 双向接入的记录与管理请求。
 * 入站任务与员工委派各用专用记录，对应数字员工的普通轮次，不建协作事项。调用方身份永远来自认证或有效轮次，不从请求体反序列化。
 */
public final class A2a {
    private A2a() {}

    /** 任务模式：自然语言文本、结构化数据。 */
    public static final String TEXT = "TEXT";
    public static final String DATA = "DATA";
    /** Agent Card 里代表文本任务的技能标识，结构化技能不能占用。 */
    public static final String TASK_SKILL = "task";

    /** 入站任务状态，对应 A2A 的五种任务状态。 */
    public static final String SUBMITTED = "SUBMITTED";
    public static final String WORKING = "WORKING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";
    public static final String CANCELED = "CANCELED";
    public static final Set<String> TASK_TERMINAL = Set.of(COMPLETED, FAILED, CANCELED);

    /** 入站任务的失败原因，协议只返回原因代码，不返回错误详情。 */
    public static final String RUN_FAILED = "RUN_FAILED";
    public static final String EMPTY_RESULT = "EMPTY_RESULT";
    public static final String INVALID_RESULT = "INVALID_RESULT";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String SERVICE_DISABLED = "SERVICE_DISABLED";

    /** 员工委派的状态。SENDING 是已落库尚未发送，SENT 是已拿到对端任务号并在回查。 */
    public static final String SENDING = "SENDING";
    public static final String SENT = "SENT";
    public static final String INPUT_REQUIRED = "INPUT_REQUIRED";
    public static final String REJECTED = "REJECTED";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String MANUAL = "MANUAL";
    public static final Set<String> DELEGATION_TERMINAL = Set.of(COMPLETED, FAILED, CANCELED, REJECTED, UNKNOWN, MANUAL);

    /** 对外入口认证通过的调用方：凭据及其可访问的服务。任务按凭据隔离，跨凭据查询不可见。 */
    public record Caller(String credentialId, String name, Set<String> serviceIds, int dailyQuota) {}

    /** 与协作管理接口同一套请求键约定，写入经 {@link CollaborationCommands#run} 幂等。 */
    public interface Command extends Collaboration.Command {}

    public record VersionInput(String requestKey, @NotNull Long expectedVersion, @Size(max = 500) String reason) implements Command {}

    /** 只按请求键幂等的写入（吊销凭据、确认授权），没有可比较的版本。 */
    public record KeyInput(@NotBlank @Size(max = 100) String requestKey) implements Command {
        @Override public Long expectedVersion() { return null; }
    }

    public record ServiceInput(String requestKey, Long expectedVersion, @NotBlank @Size(max = 100) String operatorUser,
                               @Valid @NotNull AgentScope scope, boolean allowText, boolean allowData,
                               @NotNull List<@NotBlank @Size(max = 100) String> allowedTools,
                               @Min(1) @Max(60) int blockingWaitSeconds, @Size(max = 500) String reason) implements Command {}

    public record SkillInput(String requestKey, Long expectedVersion,
                             @NotBlank @Pattern(regexp = "[a-z0-9_-]{1,64}") String skillId,
                             @NotBlank @Size(max = 100) String name, @NotNull @Size(max = 1000) String description,
                             @NotNull Map<String, Object> inputSchema, @NotNull Map<String, Object> outputSchema,
                             @Min(1024) @Max(262144) Integer maxInputBytes, Boolean enabled) implements Command {}

    public record CredentialInput(String requestKey, @NotBlank @Size(max = 100) String name,
                                  @Min(1) @Max(365) Integer expireDays, @Min(1) @Max(10000) Integer dailyQuota,
                                  @NotEmpty List<@NotBlank String> serviceIds) implements Command {
        /** 新建凭据没有可比较的版本。 */
        @Override public Long expectedVersion() { return null; }
    }

    public record GrantInput(String requestKey, Long expectedVersion, @NotBlank @Size(max = 64) String agentId,
                             boolean allowText, boolean allowData, @NotNull List<@NotBlank @Size(max = 64) String> skills,
                             @Min(1) @Max(1000) int dailyLimit, @NotNull Instant validUntil, Boolean enabled,
                             @Size(max = 500) String reason) implements Command {}

    public record RecoverInput(String requestKey, @NotBlank @Size(max = 100) String taskId) {}

    public record Service(String id, String agentId, String serviceCode, boolean enabled, String operatorUser,
                          String lineCode, String envCode, boolean allowText, boolean allowData,
                          String allowedToolsJson, int blockingWaitSeconds, long version,
                          String createdBy, String updatedBy, LocalDateTime createdAt, LocalDateTime updatedAt) {
        public AgentScope scope() { return new AgentScope(lineCode, envCode); }
    }

    public record Skill(String id, String serviceId, String skillId, String name, String description,
                        String inputSchema, String outputSchema, int maxInputBytes, boolean enabled, long version,
                        String createdBy, String updatedBy, LocalDateTime createdAt, LocalDateTime updatedAt) {}

    public record Credential(String id, String name, String tokenPrefix, String tokenHash, int dailyQuota,
                             LocalDateTime expiresAt, LocalDateTime revokedAt, String revokedBy,
                             LocalDateTime lastUsedAt, String createdBy, LocalDateTime createdAt) {}

    public record CredentialService(String credentialId, String serviceId, String grantedBy, LocalDateTime grantedAt) {}

    public record Task(String id, String serviceId, String credentialId, String mode, String skillId,
                       String messageId, String contentHash, String inputText, String status, String conversationId,
                       String runId, String retryRunId, String result, String errorReason, String errorText,
                       boolean cancelRequested, boolean timedOut, int retries, LocalDateTime acceptedAt,
                       LocalDateTime startedAt, LocalDateTime finishedAt, LocalDateTime updatedAt) {
        /** 本轮应关注的运行号：有重试运行后看重试运行。 */
        public String activeRunId() { return retryRunId != null ? retryRunId : runId; }
        /** 按运行的实际状态显示：收尾前显示为 WORKING 时不落库。 */
        public Task as(String next, LocalDateTime at) {
            return new Task(id, serviceId, credentialId, mode, skillId, messageId, contentHash, inputText, next, conversationId,
                    runId, retryRunId, result, errorReason, errorText, cancelRequested, timedOut, retries, acceptedAt,
                    WORKING.equals(next) && startedAt == null ? at : startedAt, finishedAt, at);
        }
        public boolean terminal() { return TASK_TERMINAL.contains(status); }
    }

    public record Grant(String id, String peerId, String agentId, boolean allowText, boolean allowData,
                        String skillsJson, int dailyLimit, String textConfirmedBy, LocalDateTime textConfirmedAt,
                        LocalDateTime validUntil, boolean enabled, long version, String createdBy, String updatedBy,
                        LocalDateTime createdAt, LocalDateTime updatedAt) {}

    public record Delegation(String id, String peerId, String grantId, String agentId, String sourceRunId,
                             String sourceConversationId, String requestedBy, String messageId, String mode, String skillId,
                             String inputText, String contentHash, String remoteTaskId, String remoteContextId,
                             String remoteStatus, String status, String result, String errorText,
                             LocalDateTime nextCheckAt, int failures, String reportRunId, LocalDateTime reportedAt,
                             LocalDateTime createdAt, LocalDateTime updatedAt, LocalDateTime finishedAt) {
        public boolean terminal() { return DELEGATION_TERMINAL.contains(status); }
        /** 仍在等对端结束的委派：已登记回查或等待补交输入。 */
        public boolean open() { return !terminal(); }
    }

    public record Event(String id, String targetType, String targetId, String eventType, String actorRef, String detail,
                        LocalDateTime createdAt) {}

    // ---- 管理接口的视图 ----

    public record ToolOption(String name, String description) {}

    /** 保存与开启时的可选项：范围的候选项和可放行的只读工具清单都由服务端给出。 */
    public record ServiceOptions(List<AgentScope> scopes, List<ToolOption> tools, boolean entryEnabled,
                                 boolean delegationEnabled) {}

    /** 未建立服务时只有 agentId、agentName、configured=false、enabled=false 与 options。serviceId 与调用凭据的 serviceIds 是同一写法。 */
    public record ServiceView(String agentId, String agentName, boolean configured, boolean enabled, String serviceCode,
                              String serviceId, String serviceUrl, Map<String, Object> card, String operatorUser,
                              AgentScope scope, boolean allowText, boolean allowData, List<String> allowedTools,
                              int blockingWaitSeconds, Long version, String updatedBy, LocalDateTime updatedAt,
                              ServiceOptions options) {}

    public record SkillView(String skillId, String name, String description, Map<String, Object> inputSchema,
                            Map<String, Object> outputSchema, int maxInputBytes, boolean enabled, long version,
                            String updatedBy, LocalDateTime updatedAt) {}

    public record CredentialView(String id, String name, String tokenPrefix, List<String> serviceIds, int dailyQuota,
                                 long usedToday, LocalDateTime expiresAt, LocalDateTime revokedAt, String revokedBy,
                                 LocalDateTime lastUsedAt, LocalDateTime createdAt) {}

    /** 明文令牌只在创建响应里出现一次，之后只能看到前缀。 */
    public record CredentialCreated(CredentialView credential, String token) {}

    /** direction 固定 INBOUND；列表里的 inputText 与 result 是前 500 字的摘要。 */
    public record TaskView(String id, String direction, String mode, String skillId, String status, String messageId,
                           String credentialName, String conversationId, String runId, String runStatus, int retries,
                           boolean cancelRequested, String errorReason, String errorText, String inputText, String result,
                           LocalDateTime acceptedAt, LocalDateTime startedAt, LocalDateTime finishedAt,
                           LocalDateTime updatedAt) {}

    public record GrantView(String id, String peerId, String agentId, String agentName, boolean allowText, boolean allowData,
                            List<String> skills, int dailyLimit, boolean textConfirmed, String textConfirmedBy,
                            LocalDateTime textConfirmedAt, LocalDateTime validUntil, boolean enabled, long version,
                            String createdBy, String updatedBy, LocalDateTime updatedAt) {}

    /** 员工委派记录。列表里的 result 是前 500 字的摘要。 */
    public record DelegationView(String id, String peerId, String peerName, String agentId, String agentName,
                                 String messageId, String mode, String skillId, String remoteTaskId, String remoteStatus,
                                 String status, String errorText, String result, int failures, LocalDateTime nextCheckAt,
                                 String sourceRunId, String sourceConversationId, LocalDateTime createdAt,
                                 LocalDateTime updatedAt, LocalDateTime finishedAt, boolean reported) {}
}
