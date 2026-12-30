package cn.aslight.workhub.model.ops;

import java.util.Locale;

public enum SystemAlertEventCategory {
    SYSTEM_ERROR,
    SLOW_SQL,
    /** xxl-job 任务失败（REQ-c7c6b289）：任务失败采集写入的行。系统预警页固定只查前两个分类，这些行只从信号事件详情里看。 */
    XXL_JOB_FAILURE;

    public static SystemAlertEventCategory parseNullable(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("系统预警事件分类非法：" + value);
        }
    }
}
