package cn.aslight.workhub.model.system;

/**
 * 成员及其部门的联查行：成员没有部门时只有一行，部门列全为空；成员在部门表里查不到时 departmentName 为空。
 */
public class WecomMemberDepartmentRow {

    private String wecomUserid;
    private String name;
    private String position;
    private Integer wecomStatus;
    private Long mainDepartmentId;
    private Boolean active;
    private Long departmentId;
    private String departmentName;
    private Integer departmentSortOrder;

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

    public Long getDepartmentId() {
        return departmentId;
    }

    public void setDepartmentId(Long departmentId) {
        this.departmentId = departmentId;
    }

    public String getDepartmentName() {
        return departmentName;
    }

    public void setDepartmentName(String departmentName) {
        this.departmentName = departmentName;
    }

    public Integer getDepartmentSortOrder() {
        return departmentSortOrder;
    }

    public void setDepartmentSortOrder(Integer departmentSortOrder) {
        this.departmentSortOrder = departmentSortOrder;
    }
}
