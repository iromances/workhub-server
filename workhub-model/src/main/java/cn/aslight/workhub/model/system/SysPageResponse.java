package cn.aslight.workhub.model.system;

import java.util.List;

/**
 * 系统管理分页结果：满足筛选条件的总数与当前页数据。
 */
public record SysPageResponse<T>(long total, List<T> items) {
}
