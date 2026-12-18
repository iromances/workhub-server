package cn.aslight.workhub.model.system;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 账号历史响应项。category 取 LOGIN、PROFILE、STATUS、ROLE、PASSWORD、OTHER；changes 为字段级前后值，
 * 没有可解析快照时为空列表，说明文字放 description（登录失败原因、存量审计描述等）。
 */
public record SysUserHistoryResponse(String category,
                                     String action,
                                     String title,
                                     List<Change> changes,
                                     String description,
                                     String operatorUserName,
                                     String ip,
                                     String userAgent,
                                     LocalDateTime occurredAt) {

    /** label 为字段名；before 为 null 表示该记录是创建时的初始值。 */
    public record Change(String label, String before, String after) {
    }
}
