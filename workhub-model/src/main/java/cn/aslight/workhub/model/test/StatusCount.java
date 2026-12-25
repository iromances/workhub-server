package cn.aslight.workhub.model.test;

/** 按状态分组计数的结果行（列别名 {@code status}、{@code total}）。 */
public class StatusCount {
    private String status;
    private Long total;

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Long getTotal() { return total; }
    public void setTotal(Long total) { this.total = total; }
}
