package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/**
 * 阶段处理人配置（REQ-d4ba7da5）：一种需求类型的某个阶段动作由谁处理。
 * handlerRole 取 APPLICANT（需求提出人）、DEV_OWNER（研发负责人）、TEST_OWNER（测试负责人）、ANY（任何有阶段操作权限的人）。
 */
public class IntakeStageHandlerEntity {
    public static final String ROLE_APPLICANT = "APPLICANT";
    public static final String ROLE_DEV_OWNER = "DEV_OWNER";
    public static final String ROLE_TEST_OWNER = "TEST_OWNER";
    public static final String ROLE_ANY = "ANY";

    private Long id;
    private String requirementType;
    private String actionCode;
    private String handlerRole;
    private String updatedBy;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getRequirementType() {
        return requirementType;
    }

    public void setRequirementType(String requirementType) {
        this.requirementType = requirementType;
    }

    public String getActionCode() {
        return actionCode;
    }

    public void setActionCode(String actionCode) {
        this.actionCode = actionCode;
    }

    public String getHandlerRole() {
        return handlerRole;
    }

    public void setHandlerRole(String handlerRole) {
        this.handlerRole = handlerRole;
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
