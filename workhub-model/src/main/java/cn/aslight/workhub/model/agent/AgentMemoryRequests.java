package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;

/** 写操作不接收员工归属人、运行令牌或宿主文件位置。 */
public final class AgentMemoryRequests {
    private AgentMemoryRequests() {}

    public record Save(@NotBlank String messageId, @NotBlank String name, @Size(max = 500) String description,
                       @Size(max = 64) String type, @NotBlank String content,
                       @NotNull @PositiveOrZero Long expectedGeneration, @NotBlank @Size(max = 64) String requestKey) {}

    public record Receipt(String operationId, String entryId, String entryRevision, long generation,
                          String versionId, String status) {}

    public record Restore(@NotBlank String entryRevision, @NotBlank @Size(max = 500) String reason,
                          @NotNull @PositiveOrZero Long expectedGeneration, @NotBlank @Size(max = 64) String requestKey) {}

    public record Share(@NotBlank String kind, @NotBlank String entryId, @NotBlank String entryRevision,
                        @NotBlank String targetAgentId, @Valid AgentScope scope, Instant expiresAt,
                        @NotBlank @Size(max = 500) String reason, @NotNull @PositiveOrZero Long expectedGeneration,
                        @NotBlank @Size(max = 64) String requestKey) {}

    public record Decision(String decision, @NotBlank @Size(max = 500) String reason,
                           @NotNull @PositiveOrZero Long expectedGrantVersion, @NotBlank @Size(max = 64) String requestKey) {}

    public record GrantReceipt(String grantId, long grantVersion, String status) {}

    public record Preview(@NotEmpty @Size(max = 32) List<@NotBlank String> sourceIds,
                          @NotNull @PositiveOrZero Long expectedGeneration, @NotBlank @Size(max = 64) String requestKey) {}

    public record Classification(@NotBlank String itemId, @NotBlank String action, @Valid AgentScope scope,
                                 @Size(max = 100) String newName) {}

    public record Classify(@NotBlank String planHash, @NotEmpty List<@Valid @NotNull Classification> decisions,
                           @NotNull @PositiveOrZero Long expectedGeneration, @NotBlank @Size(max = 64) String requestKey) {}

    public record Apply(@NotBlank String planHash, @NotNull @PositiveOrZero Long expectedGeneration,
                        @NotBlank @Size(max = 64) String requestKey) {}

    public record Rollback(@NotBlank @Size(max = 500) String reason, @NotNull @PositiveOrZero Long expectedGeneration,
                           @NotBlank @Size(max = 64) String requestKey) {}
}
