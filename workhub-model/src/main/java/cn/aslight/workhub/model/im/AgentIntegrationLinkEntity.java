package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 云端分身与其他 Agent 的关联（REQ-f28567e3 T-23a，Design 3.12）。一个云端分身可以关联多个对方 Agent，
 * 同一个对方 Agent 对一个云端分身只有一条：解除后这一行保留，重新关联时在原行上启用。
 * peerType 取 LOCAL、PLATFORM、EXTERNAL；status 取 ACTIVE、REVOKED。
 * 两把凭据都不存明文：WorkHub 发给对方的关联凭据只存摘要 credentialHash，对方给的凭据只存密文 peerTokenEncrypted，
 * 接口和页面都不回显。version 做乐观锁，每次变更加 1。
 */
public class AgentIntegrationLinkEntity {

    public static final String PEER_LOCAL = "LOCAL";
    public static final String PEER_PLATFORM = "PLATFORM";
    public static final String PEER_EXTERNAL = "EXTERNAL";

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_REVOKED = "REVOKED";

    private Long id;
    private String agentId;
    private String peerType;
    private String peerAgentId;
    private String peerAgentName;
    private String peerEndpoint;
    private String peerTokenEncrypted;
    private String credentialHash;
    private String peerUsername;
    private String status;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private Long version;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getPeerType() {
        return peerType;
    }

    public void setPeerType(String peerType) {
        this.peerType = peerType;
    }

    public String getPeerAgentId() {
        return peerAgentId;
    }

    public void setPeerAgentId(String peerAgentId) {
        this.peerAgentId = peerAgentId;
    }

    public String getPeerAgentName() {
        return peerAgentName;
    }

    public void setPeerAgentName(String peerAgentName) {
        this.peerAgentName = peerAgentName;
    }

    public String getPeerEndpoint() {
        return peerEndpoint;
    }

    public void setPeerEndpoint(String peerEndpoint) {
        this.peerEndpoint = peerEndpoint;
    }

    public String getPeerTokenEncrypted() {
        return peerTokenEncrypted;
    }

    public void setPeerTokenEncrypted(String peerTokenEncrypted) {
        this.peerTokenEncrypted = peerTokenEncrypted;
    }

    public String getCredentialHash() {
        return credentialHash;
    }

    public void setCredentialHash(String credentialHash) {
        this.credentialHash = credentialHash;
    }

    public String getPeerUsername() {
        return peerUsername;
    }

    public void setPeerUsername(String peerUsername) {
        this.peerUsername = peerUsername;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Long getVersion() {
        return version;
    }

    public void setVersion(Long version) {
        this.version = version;
    }
}
