package cn.aslight.workhub.model.ai;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 个人 AI 密钥的当前状态（REQ-d3447596）：只有掩码与时间，不含密钥。
 * privateEmployees 是归属人为本人的私有员工及各自当前使用的密钥来源（PUBLIC / HOST / PROVIDER / OWNER）。
 * publicKeyConfigured / publicKeyMask 是系统配置里公共 AI 密钥的状态与掩码：已保存的密钥在页面上看得到、验证得了，明文仍不出接口。
 */
public record AiPersonalKeyResponse(boolean configured, String mask,
                                    LocalDateTime updatedAt, LocalDateTime lastUsedAt, long version,
                                    boolean publicKeyConfigured, String publicKeyMask,
                                    List<PrivateKeyEmployee> privateEmployees) {
    public record PrivateKeyEmployee(String id, String name, boolean enabled, String aiKeySource) {
    }
}
