package cn.aslight.workhub.model.skill;

import java.time.LocalDateTime;

/**
 * 技能（REQ-e28a2785）。格式和 ZCode 的技能一致：目录名（{@code skillCode}）加一份 SKILL.md。
 *
 * <p>文件头里的 {@code name}、{@code description} 由 {@code skillCode}、{@code name}、{@code description} 三列生成，
 * 正文在版本表里。公司技能的 {@code ownerKey} 是空串，私人技能的 {@code ownerKey} 是作者账号。</p>
 */
public class SkillEntity {
    public static final String SCOPE_COMPANY = "COMPANY";
    public static final String SCOPE_PERSONAL = "PERSONAL";

    public static final String ENABLED = "ENABLED";
    public static final String DISABLED = "DISABLED";

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_TESTHUB = "TESTHUB";
    public static final String SOURCE_SKILL_MD = "SKILL_MD";

    public static final String REF_AI_SCENE = "AI_SCENE";
    public static final String REF_AGENT = "AGENT";

    private Long id;
    private String skillCode;
    private String name;
    private String description;
    private String scope;
    private String ownerKey;
    private String status;
    private Long currentVersionId;
    private Integer currentVersionNo;
    private String source;
    private String sourceOrigin;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private Long version;

    public boolean enabled() {
        return ENABLED.equals(status);
    }

    public boolean company() {
        return SCOPE_COMPANY.equals(scope);
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getSkillCode() { return skillCode; }
    public void setSkillCode(String skillCode) { this.skillCode = skillCode; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
    public String getOwnerKey() { return ownerKey; }
    public void setOwnerKey(String ownerKey) { this.ownerKey = ownerKey; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Long getCurrentVersionId() { return currentVersionId; }
    public void setCurrentVersionId(Long currentVersionId) { this.currentVersionId = currentVersionId; }
    public Integer getCurrentVersionNo() { return currentVersionNo; }
    public void setCurrentVersionNo(Integer currentVersionNo) { this.currentVersionNo = currentVersionNo; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getSourceOrigin() { return sourceOrigin; }
    public void setSourceOrigin(String sourceOrigin) { this.sourceOrigin = sourceOrigin; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
