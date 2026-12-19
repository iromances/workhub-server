package cn.aslight.workhub.model.ops;

import java.time.LocalDateTime;

/** 值班与责任表视图（REQ-8537152e）。 */
public record OncallRosterResponse(
        Long id,
        String businessLineCode,
        String businessLineName,
        String environmentCode,
        String role,
        String roleLabel,
        String userName,
        String displayName,
        boolean enabled,
        String remark,
        String createdBy,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
