package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 数字员工与 IM 分身的绑定（REQ-f28567e3）。一个数字员工只绑一个 IM Agent，反过来也是。
 * runMode 取 SERVER、LOCAL；status 取 ACTIVE、TOKEN_INVALID（密钥失效，停心跳和轮询）、REMOVED（已删除）。
 * 密钥只存密文 imTokenEncrypted，接口和页面都不回显。version 做乐观锁，每次变更加 1。
 */
public class AgentImBindingEntity {

    public static final String RUN_MODE_SERVER = "SERVER";
    public static final String RUN_MODE_LOCAL = "LOCAL";

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_TOKEN_INVALID = "TOKEN_INVALID";
    public static final String STATUS_REMOVED = "REMOVED";

    private Long id;
    private String agentId;
    private String imAgentId;
    private String imAgentName;
    private String imGateway;
    private String imTokenEncrypted;
    private String runMode;
    private String status;
    private Boolean imOnline;
    private LocalDateTime lastHeartbeatAt;
    private LocalDateTime nextPollAt;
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

    public String getImAgentId() {
        return imAgentId;
    }

    public void setImAgentId(String imAgentId) {
        this.imAgentId = imAgentId;
    }

    public String getImAgentName() {
        return imAgentName;
    }

    public void setImAgentName(String imAgentName) {
        this.imAgentName = imAgentName;
    }

    public String getImGateway() {
        return imGateway;
    }

    public void setImGateway(String imGateway) {
        this.imGateway = imGateway;
    }

    public String getImTokenEncrypted() {
        return imTokenEncrypted;
    }

    public void setImTokenEncrypted(String imTokenEncrypted) {
        this.imTokenEncrypted = imTokenEncrypted;
    }

    public String getRunMode() {
        return runMode;
    }

    public void setRunMode(String runMode) {
        this.runMode = runMode;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Boolean getImOnline() {
        return imOnline;
    }

    public void setImOnline(Boolean imOnline) {
        this.imOnline = imOnline;
    }

    public LocalDateTime getLastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    public void setLastHeartbeatAt(LocalDateTime lastHeartbeatAt) {
        this.lastHeartbeatAt = lastHeartbeatAt;
    }

    public LocalDateTime getNextPollAt() {
        return nextPollAt;
    }

    public void setNextPollAt(LocalDateTime nextPollAt) {
        this.nextPollAt = nextPollAt;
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
