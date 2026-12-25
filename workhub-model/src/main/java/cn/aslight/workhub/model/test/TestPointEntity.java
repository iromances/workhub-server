package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;

/**
 * 挂在需求上的一个测试点（REQ-e28a2785）。测试点先于用例：先列要验证什么，确认后再写用例。
 *
 * <p>已确认的测试点生成用例后带 {@code caseId}，用来算「测试点被用例覆盖的情况」。</p>
 */
public class TestPointEntity {
    public static final String PENDING = "PENDING";
    public static final String CONFIRMED = "CONFIRMED";
    public static final String IGNORED = "IGNORED";

    public static final String SCENE_NORMAL = "NORMAL";
    public static final String SCENE_ABNORMAL = "ABNORMAL";
    public static final String SCENE_BOUNDARY = "BOUNDARY";

    public static final String RISK_HIGH = "HIGH";
    public static final String RISK_MEDIUM = "MEDIUM";
    public static final String RISK_LOW = "LOW";
    public static final String RISK_UNKNOWN = "UNKNOWN";

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_AI = "AI";

    private Long id;
    private Long intakeId;
    private String title;
    private String description;
    private String moduleName;
    private String requirementSource;
    private String sceneType;
    private String riskLevel;
    private String status;
    private Long caseId;
    private String source;
    private String origin;
    private Integer sortOrder;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public boolean confirmed() {
        return CONFIRMED.equals(status);
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getIntakeId() { return intakeId; }
    public void setIntakeId(Long intakeId) { this.intakeId = intakeId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getModuleName() { return moduleName; }
    public void setModuleName(String moduleName) { this.moduleName = moduleName; }
    public String getRequirementSource() { return requirementSource; }
    public void setRequirementSource(String requirementSource) { this.requirementSource = requirementSource; }
    public String getSceneType() { return sceneType; }
    public void setSceneType(String sceneType) { this.sceneType = sceneType; }
    public String getRiskLevel() { return riskLevel; }
    public void setRiskLevel(String riskLevel) { this.riskLevel = riskLevel; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Long getCaseId() { return caseId; }
    public void setCaseId(Long caseId) { this.caseId = caseId; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getOrigin() { return origin; }
    public void setOrigin(String origin) { this.origin = origin; }
    public Integer getSortOrder() { return sortOrder; }
    public void setSortOrder(Integer sortOrder) { this.sortOrder = sortOrder; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
