package cn.aslight.workhub.model.ai;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 个人 AI 密钥的当前状态（REQ-d3447596）：只有掩码、时间与功能开关，不含密钥。
 * privateEmployees 是归属人为本人的私有员工及各自当前使用的密钥来源（PUBLIC / HOST / PROVIDER / OWNER）。
 */
public record AiPersonalKeyResponse(boolean featureEnabled, boolean configured, String mask,
                                    LocalDateTime updatedAt, LocalDateTime lastUsedAt, long version,
                                    boolean publicKeyConfigured, List<PrivateKeyEmployee> privateEmployees) {
    public record PrivateKeyEmployee(String id, String name, boolean enabled, String aiKeySource) {
    }
}
