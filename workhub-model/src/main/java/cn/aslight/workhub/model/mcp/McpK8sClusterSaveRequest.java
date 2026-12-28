package cn.aslight.workhub.model.mcp;

import jakarta.validation.constraints.NotBlank;

/** 集群保存请求。token、caCertPem 留空表示沿用已保存的值（新建时 token 必须提供）；要改成不校验服务端证书用 clearCaCert。 */
public class McpK8sClusterSaveRequest {

    @NotBlank
    private String name;

    @NotBlank
    private String apiBaseUrl;

    private String caCertPem;
    private Boolean clearCaCert;
    private String token;
    private Boolean enabled;
    private String remark;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getApiBaseUrl() {
        return apiBaseUrl;
    }

    public void setApiBaseUrl(String apiBaseUrl) {
        this.apiBaseUrl = apiBaseUrl;
    }

    public String getCaCertPem() {
        return caCertPem;
    }

    public void setCaCertPem(String caCertPem) {
        this.caCertPem = caCertPem;
    }

    public Boolean getClearCaCert() {
        return clearCaCert;
    }

    public void setClearCaCert(Boolean clearCaCert) {
        this.clearCaCert = clearCaCert;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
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
