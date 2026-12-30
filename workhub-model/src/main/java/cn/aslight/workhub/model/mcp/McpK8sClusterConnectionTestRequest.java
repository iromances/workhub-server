package cn.aslight.workhub.model.mcp;

import jakarta.validation.constraints.NotBlank;

/** 保存前测试集群连通性。id 与 token 都为空时不能测试；id 存在而 token 为空时沿用已保存的令牌。 */
public class McpK8sClusterConnectionTestRequest {

    private Long id;

    @NotBlank
    private String apiBaseUrl;

    private String caCertPem;
    private String token;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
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

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }
}
