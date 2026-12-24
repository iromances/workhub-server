package cn.aslight.workhub.model.ops;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.List;

public class SystemAlertScopeSaveRequest {

    @NotBlank(message = "业务线不能为空")
    private String businessLineCode;

    @NotBlank(message = "环境不能为空")
    private String environmentCode;

    @NotBlank(message = "关注范围不能为空")
    private String watchMode;

    /** 日志来源：ELK 或 LTS。不传时新建按 ELK，更新保持原值（REQ-ac608c0d）。 */
    @Size(max = 16, message = "日志来源长度不能超过16")
    private String sourceType;

    @Valid
    @Size(max = 100, message = "关注子系统最多配置100个")
    private List<SystemAlertScopeServiceRequest> services = new ArrayList<>();

    /** ELK 来源必填、LTS 来源可以为空；非空是否必填由来源决定，在服务里校验。 */
    @Size(max = 20, message = "日志索引模式最多配置20个")
    private List<@NotBlank(message = "日志索引模式不能为空")
                 @Size(max = 255, message = "日志索引模式长度不能超过255") String> indexPatterns;

    /** LTS 来源的读取目标；ELK 来源下可以为空。 */
    @Valid
    @Size(max = 20, message = "日志流最多配置20个")
    private List<SystemAlertScopeStreamRequest> logStreams;

    private Boolean enabled;

    @Size(max = 255, message = "备注长度不能超过255")
    private String remark;

    public String getBusinessLineCode() {
        return businessLineCode;
    }

    public void setBusinessLineCode(String businessLineCode) {
        this.businessLineCode = businessLineCode;
    }

    public String getEnvironmentCode() {
        return environmentCode;
    }

    public void setEnvironmentCode(String environmentCode) {
        this.environmentCode = environmentCode;
    }

    public String getWatchMode() {
        return watchMode;
    }

    public void setWatchMode(String watchMode) {
        this.watchMode = watchMode;
    }

    public String getSourceType() {
        return sourceType;
    }

    public void setSourceType(String sourceType) {
        this.sourceType = sourceType;
    }

    public List<SystemAlertScopeServiceRequest> getServices() {
        return services;
    }

    public void setServices(List<SystemAlertScopeServiceRequest> services) {
        this.services = services == null ? new ArrayList<>() : services;
    }

    public List<String> getIndexPatterns() {
        return indexPatterns;
    }

    public void setIndexPatterns(List<String> indexPatterns) {
        this.indexPatterns = indexPatterns;
    }

    public List<SystemAlertScopeStreamRequest> getLogStreams() {
        return logStreams;
    }

    public void setLogStreams(List<SystemAlertScopeStreamRequest> logStreams) {
        this.logStreams = logStreams;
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
