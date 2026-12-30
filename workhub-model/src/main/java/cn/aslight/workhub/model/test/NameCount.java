package cn.aslight.workhub.model.test;

/** 按名称分组计数的结果行（列别名 {@code name}、{@code total}）。 */
public class NameCount {
    private String name;
    private Long total;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Long getTotal() { return total; }
    public void setTotal(Long total) { this.total = total; }
}
