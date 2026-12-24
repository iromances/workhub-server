package cn.aslight.workhub.model.ops;

/** 「关注业务线」范围在华为云 LTS 里的读取目标：一个日志组里的一个日志流（REQ-ac608c0d）。 */
public record SystemAlertScopeStreamEntity(Long id,
                                           Long scopeId,
                                           String logGroupId,
                                           String logStreamId,
                                           Integer sortOrder) {
    /** 查询请求、游标和日志里用的目标标识。 */
    public String target() { return logGroupId + "/" + logStreamId; }
}
