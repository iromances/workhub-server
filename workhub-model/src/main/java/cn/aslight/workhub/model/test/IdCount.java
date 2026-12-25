package cn.aslight.workhub.model.test;

/** 按编号分组计数的结果行（列别名 {@code id}、{@code total}）。 */
public class IdCount {
    private Long id;
    private Long total;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTotal() { return total; }
    public void setTotal(Long total) { this.total = total; }
}
