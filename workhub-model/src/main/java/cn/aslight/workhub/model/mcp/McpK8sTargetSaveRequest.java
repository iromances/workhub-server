package cn.aslight.workhub.model.mcp;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;

/** K8s 目标保存请求。targetKey 留空时按业务线、环境、命名空间生成；name 留空时同样自动生成。 */
public class McpK8sTargetSaveRequest {

    private String targetKey;

    @NotNull
    private Long clusterId;

    private String name;

    private List<String> businessLineCodes;

    @NotBlank
    private String environmentCode;

    @NotBlank
    private String namespace;

    /** 允许读取的 Deployment 名称；至少一个，不支持通配。 */
    private List<String> workloads;

    private List<McpK8sProfile> profiles;
    private Boolean enabled;
    private String remark;

    public String getTargetKey() {
        return targetKey;
    }

    public void setTargetKey(String targetKey) {
        this.targetKey = targetKey;
    }

    public Long getClusterId() {
        return clusterId;
    }

    public void setClusterId(Long clusterId) {
        this.clusterId = clusterId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public List<String> getBusinessLineCodes() {
        return businessLineCodes;
    }

    public void setBusinessLineCodes(List<String> businessLineCodes) {
        this.businessLineCodes = businessLineCodes;
    }

    public String getEnvironmentCode() {
        return environmentCode;
    }

    public void setEnvironmentCode(String environmentCode) {
        this.environmentCode = environmentCode;
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public List<String> getWorkloads() {
        return workloads;
    }

    public void setWorkloads(List<String> workloads) {
        this.workloads = workloads;
    }

    public List<McpK8sProfile> getProfiles() {
        return profiles;
    }

    public void setProfiles(List<McpK8sProfile> profiles) {
        this.profiles = profiles;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
