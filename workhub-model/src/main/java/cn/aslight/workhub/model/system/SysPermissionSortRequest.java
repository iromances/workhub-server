package cn.aslight.workhub.model.system;

import java.util.ArrayList;
import java.util.List;

/**
 * 权限点批量排序请求：只能调整同一上级下的权限点。
 */
public class SysPermissionSortRequest {

    private List<Order> orders = new ArrayList<>();

    public List<Order> getOrders() {
        return orders;
    }

    public void setOrders(List<Order> orders) {
        this.orders = orders == null ? new ArrayList<>() : orders;
    }

    public record Order(String permissionCode, Integer sortOrder) {
    }
}
