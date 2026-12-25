package cn.aslight.workhub.model.ai;

import java.time.LocalDateTime;

/**
 * 个人 AI 密钥（REQ-d3447596）：一人至多一行。删除后密文与掩码清空、行保留，重新登记时复用；明文不落库。
 */
public class AiPersonalKeyEntity {

    private Long id;
    private Long userId;
    private String secretEncrypted;
    private String secretMask;
    private LocalDateTime lastUsedAt;
    private Integer version;
    private LocalDateTime createTime;
    private String createBy;
    private LocalDateTime modifyTime;
    private String modifyBy;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getSecretEncrypted() { return secretEncrypted; }
    public void setSecretEncrypted(String secretEncrypted) { this.secretEncrypted = secretEncrypted; }
    public String getSecretMask() { return secretMask; }
    public void setSecretMask(String secretMask) { this.secretMask = secretMask; }
    public LocalDateTime getLastUsedAt() { return lastUsedAt; }
    public void setLastUsedAt(LocalDateTime lastUsedAt) { this.lastUsedAt = lastUsedAt; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
    public LocalDateTime getCreateTime() { return createTime; }
    public void setCreateTime(LocalDateTime createTime) { this.createTime = createTime; }
    public String getCreateBy() { return createBy; }
    public void setCreateBy(String createBy) { this.createBy = createBy; }
    public LocalDateTime getModifyTime() { return modifyTime; }
    public void setModifyTime(LocalDateTime modifyTime) { this.modifyTime = modifyTime; }
    public String getModifyBy() { return modifyBy; }
    public void setModifyBy(String modifyBy) { this.modifyBy = modifyBy; }

    /** 实体可能带着密文进出日志，统一只报行号与版本。 */
    @Override
    public String toString() { return "AiPersonalKeyEntity{id=" + id + ", userId=" + userId + ", version=" + version + "}"; }
}
