package cn.aslight.workhub.model.ops;

import java.util.Locale;

/** 系统预警采集读取日志的来源类型（REQ-ac608c0d）。既是范围上 source_type 的取值，也是采集写入事件时 source_type 的取值。 */
public enum SystemAlertLogSourceType {
    ELK,
    LTS;

    /**
     * LTS 来源每个范围最多的读取序列数（「日志流 × 服务」）。一次请求只能查一个日志流、一个服务条件，
     * 请求次数随序列数线性增长，所以保存范围时就拦住（REQ-ac608c0d Design 3.4、3.6）。
     */
    public static final int MAX_SEQUENCES_PER_SCOPE = 200;

    /** 不传时按 ELK 处理，存量范围不受影响。 */
    public static SystemAlertLogSourceType parse(String value) {
        if (value == null || value.isBlank()) {
            return ELK;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("不支持的日志来源：" + value);
        }
    }
}
