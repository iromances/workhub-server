package cn.aslight.workhub.model.ops;

import java.time.LocalDateTime;
import java.util.List;

public record SystemAlertScopeResponse(Long id,
                                       String businessLineCode,
                                       String environmentCode,
                                       String watchMode,
                                       List<SystemAlertScopeServiceResponse> services,
                                       List<String> indexPatterns,
                                       Boolean enabled,
                                       String remark,
                                       LocalDateTime createdAt,
                                       LocalDateTime updatedAt,
                                       String sourceType,
                                       List<SystemAlertScopeStreamResponse> logStreams) {
    /** ELK 来源的响应；采集定义与存量测试都按这个形状构造（REQ-ac608c0d）。 */
    public SystemAlertScopeResponse(Long id, String businessLineCode, String environmentCode, String watchMode,
                                    List<SystemAlertScopeServiceResponse> services, List<String> indexPatterns,
                                    Boolean enabled, String remark, LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, businessLineCode, environmentCode, watchMode, services, indexPatterns, enabled, remark, createdAt,
                updatedAt, SystemAlertLogSourceType.ELK.name(), List.of());
    }

    /** 日志来源对应的枚举。 */
    public SystemAlertLogSourceType source() {
        return SystemAlertLogSourceType.parse(sourceType);
    }

    /** 交给日志来源实现的读取目标表达式：ES 是逗号分隔的索引模式，LTS 是逗号分隔的「日志组ID/日志流ID」。 */
    public String targetExpression() {
        return String.join(",", targetList());
    }

    /** 读取目标清单。LTS 范围下日志检索响应的 indexPatterns 字段返回的就是它，字段名沿用是为了不破坏调用方。 */
    public List<String> targetList() {
        return source() == SystemAlertLogSourceType.LTS
                ? logStreams.stream().map(item -> item.logGroupId() + "/" + item.logStreamId()).toList()
                : indexPatterns;
    }
}
