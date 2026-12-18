package cn.aslight.workhub.model.system;

import java.time.LocalDateTime;

/**
 * 企微成员镜像行（sys_wecom_member），主键即企微 userid。active 为 false 表示最近一轮同步没有返回这个成员。
 */
public class WecomMemberEntity {

    private String wecomUserid;
    private String name;
    private String position;
    /** 企微成员状态：1 已激活，2 已禁用，4 未激活，5 退出企业。 */
    private Integer wecomStatus;
    private Long mainDepartmentId;
    private Boolean active;
    private LocalDateTime firstSeenAt;
    private LocalDateTime lastSeenAt;

    public String getWecomUserid() {
        return wecomUserid;
    }

    public void setWecomUserid(String wecomUserid) {
        this.wecomUserid = wecomUserid;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPosition() {
        return position;
    }

    public void setPosition(String position) {
        this.position = position;
    }

    public Integer getWecomStatus() {
        return wecomStatus;
    }

    public void setWecomStatus(Integer wecomStatus) {
        this.wecomStatus = wecomStatus;
    }

    public Long getMainDepartmentId() {
        return mainDepartmentId;
    }

    public void setMainDepartmentId(Long mainDepartmentId) {
        this.mainDepartmentId = mainDepartmentId;
    }

    public Boolean getActive() {
        return active;
    }

    public void setActive(Boolean active) {
        this.active = active;
    }

    public LocalDateTime getFirstSeenAt() {
        return firstSeenAt;
    }

    public void setFirstSeenAt(LocalDateTime firstSeenAt) {
        this.firstSeenAt = firstSeenAt;
    }

    public LocalDateTime getLastSeenAt() {
        return lastSeenAt;
    }

    public void setLastSeenAt(LocalDateTime lastSeenAt) {
        this.lastSeenAt = lastSeenAt;
    }
}
