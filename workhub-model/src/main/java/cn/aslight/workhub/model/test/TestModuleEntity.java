package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;

/**
 * 测试模块树的一个节点（REQ-e28a2785）。模块树按「业务线 + 系统」各自一棵，最多四层。
 *
 * <p>{@code path} 是祖孙链，含自己，形如 {@code /1/15/22/}；顶层节点的 {@code parentId} 是 0。</p>
 */
public class TestModuleEntity {
    public static final String ENABLED = "ENABLED";
    public static final String DISABLED = "DISABLED";
    /** 最多四层。 */
    public static final int MAX_DEPTH = 4;
    /** 顶层节点的父编号。 */
    public static final long ROOT_PARENT_ID = 0L;

    private Long id;
    private String businessLineCode;
    private String systemName;
    private Long parentId;
    private String moduleName;
    private String path;
    private Integer depth;
    private Integer sortOrder;
    private String status;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private Long version;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getSystemName() { return systemName; }
    public void setSystemName(String systemName) { this.systemName = systemName; }
    public Long getParentId() { return parentId; }
    public void setParentId(Long parentId) { this.parentId = parentId; }
    public String getModuleName() { return moduleName; }
    public void setModuleName(String moduleName) { this.moduleName = moduleName; }
    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }
    public Integer getDepth() { return depth; }
    public void setDepth(Integer depth) { this.depth = depth; }
    public Integer getSortOrder() { return sortOrder; }
    public void setSortOrder(Integer sortOrder) { this.sortOrder = sortOrder; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
