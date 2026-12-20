package cn.aslight.workhub.model.ops;

/** 聚类视图里每个“服务加级别”的精确条数，来自日志库的聚合（REQ-a365eca5）。 */
public record BusinessLogServiceLevelCount(String service, String level, long count) {
}
