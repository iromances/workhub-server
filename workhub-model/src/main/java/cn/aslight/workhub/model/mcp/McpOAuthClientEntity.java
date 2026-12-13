package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * OAuth 2.1 客户端登记实体（含预置、DCR 动态注册与 CIMD 记录）。
 */
public class McpOAuthClientEntity {

    private Long id;
    private String clientId;
    private String clientName;
    private String clientSecretHash;
    private String redirectUrisJson;
    private String grantTypesJson;
    private String tokenEndpointAuthMethod;
    private String clientTier;
    private String registrationSource;
    private Boolean enabled;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public String getClientName() { return clientName; }
    public void setClientName(String clientName) { this.clientName = clientName; }
    public String getClientSecretHash() { return clientSecretHash; }
    public void setClientSecretHash(String clientSecretHash) { this.clientSecretHash = clientSecretHash; }
    public String getRedirectUrisJson() { return redirectUrisJson; }
    public void setRedirectUrisJson(String redirectUrisJson) { this.redirectUrisJson = redirectUrisJson; }
    public String getGrantTypesJson() { return grantTypesJson; }
    public void setGrantTypesJson(String grantTypesJson) { this.grantTypesJson = grantTypesJson; }
    public String getTokenEndpointAuthMethod() { return tokenEndpointAuthMethod; }
    public void setTokenEndpointAuthMethod(String tokenEndpointAuthMethod) { this.tokenEndpointAuthMethod = tokenEndpointAuthMethod; }
    public String getClientTier() { return clientTier; }
    public void setClientTier(String clientTier) { this.clientTier = clientTier; }
    public String getRegistrationSource() { return registrationSource; }
    public void setRegistrationSource(String registrationSource) { this.registrationSource = registrationSource; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
