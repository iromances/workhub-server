package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用例库里的一条用例（REQ-e28a2785）。一条用例只验证一个检查点。
 *
 * <p>归属三选一：{@code moduleId > 0} 是模块级；{@code moduleId = 0} 且 {@code systemName} 非空是系统级；否则是业务线级。</p>
 */
public class TestCaseEntity {
    public static final String DRAFT = "DRAFT";
    public static final String IN_REVIEW = "IN_REVIEW";
    public static final String REVIEWED = "REVIEWED";
    public static final String DEPRECATED = "DEPRECATED";

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_IMPORT = "IMPORT";
    public static final String SOURCE_AI = "AI";

    public static final String LINK_NEW = "NEW";
    public static final String LINK_REUSE = "REUSE";

    public static final List<String> PRIORITIES = List.of("P0", "P1", "P2", "P3");
    public static final List<String> STATUSES = List.of(DRAFT, IN_REVIEW, REVIEWED, DEPRECATED);
    public static final List<String> CASE_TYPES = List.of("FUNCTION", "API", "UI", "PERFORMANCE", "SECURITY");
    /** 回归集只看这两个优先级。 */
    public static final List<String> REGRESSION_PRIORITIES = List.of("P0", "P1");

    /** 各状态的显示名。 */
    public static final Map<String, String> STATUS_LABELS = labels(
            DRAFT, "草稿", IN_REVIEW, "评审中", REVIEWED, "已评审", DEPRECATED, "废弃");
    /** 各类型的显示名；Excel 导入导出用这里的文字。 */
    public static final Map<String, String> TYPE_LABELS = labels(
            "FUNCTION", "功能测试", "API", "API测试", "UI", "UI测试", "PERFORMANCE", "性能测试", "SECURITY", "安全测试");
    /** Excel 里的优先级写法，和 TestHub 的导入模板一致。 */
    public static final Map<String, String> PRIORITY_LABELS = labels("P0", "紧急", "P1", "高", "P2", "中", "P3", "低");

    private Long id;
    private String caseNo;
    private String businessLineCode;
    private String systemName;
    private Long moduleId;
    private String title;
    private String preconditions;
    private String stepsJson;
    private String expectedResult;
    private String dataRequirements;
    private String priority;
    private String caseType;
    private String status;
    private String source;
    private String origin;
    private String ownerUserName;
    private String createdBy;
    private LocalDateTime createdAt;
    private String updatedBy;
    private LocalDateTime updatedAt;
    private Long version;

    public boolean deprecated() {
        return DEPRECATED.equals(status);
    }

    public static String statusLabel(String status) {
        return STATUS_LABELS.getOrDefault(status, status);
    }

    public static String typeLabel(String caseType) {
        return TYPE_LABELS.getOrDefault(caseType, caseType);
    }

    public static String priorityLabel(String priority) {
        return PRIORITY_LABELS.getOrDefault(priority, priority);
    }

    private static Map<String, String> labels(String... pairs) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (int index = 0; index + 1 < pairs.length; index += 2) {
            labels.put(pairs[index], pairs[index + 1]);
        }
        return Map.copyOf(labels);
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getCaseNo() { return caseNo; }
    public void setCaseNo(String caseNo) { this.caseNo = caseNo; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getSystemName() { return systemName; }
    public void setSystemName(String systemName) { this.systemName = systemName; }
    public Long getModuleId() { return moduleId; }
    public void setModuleId(Long moduleId) { this.moduleId = moduleId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getPreconditions() { return preconditions; }
    public void setPreconditions(String preconditions) { this.preconditions = preconditions; }
    public String getStepsJson() { return stepsJson; }
    public void setStepsJson(String stepsJson) { this.stepsJson = stepsJson; }
    public String getExpectedResult() { return expectedResult; }
    public void setExpectedResult(String expectedResult) { this.expectedResult = expectedResult; }
    public String getDataRequirements() { return dataRequirements; }
    public void setDataRequirements(String dataRequirements) { this.dataRequirements = dataRequirements; }
    public String getPriority() { return priority; }
    public void setPriority(String priority) { this.priority = priority; }
    public String getCaseType() { return caseType; }
    public void setCaseType(String caseType) { this.caseType = caseType; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getOrigin() { return origin; }
    public void setOrigin(String origin) { this.origin = origin; }
    public String getOwnerUserName() { return ownerUserName; }
    public void setOwnerUserName(String ownerUserName) { this.ownerUserName = ownerUserName; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
