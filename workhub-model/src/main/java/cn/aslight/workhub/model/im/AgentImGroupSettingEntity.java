package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/** 群内模型设置（REQ-f28567e3）：某个绑定在一个会话里用的模型，由分身主人在群里用「/模型 名称」切换。同一个绑定在一个群里只有一行。 */
public class AgentImGroupSettingEntity {

    private Long id;
    private Long bindingId;
    private String platformGroupId;
    private String model;
    private String reasoningLevel;
    private String updatedBy;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getBindingId() {
        return bindingId;
    }

    public void setBindingId(Long bindingId) {
        this.bindingId = bindingId;
    }

    public String getImGroupId() {
        return platformGroupId;
    }

    public void setImGroupId(String imGroupId) {
        this.platformGroupId = imGroupId;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getReasoningLevel() {
        return reasoningLevel;
    }

    public void setReasoningLevel(String reasoningLevel) {
        this.reasoningLevel = reasoningLevel;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
