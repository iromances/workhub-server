package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.BusinessLogQueryEvidence;

import java.time.Instant;
import java.util.List;

/**
 * 一次日志查询的回执：绑定到的读取目标、起止时间、快照或窗口的摘要、各服务的活动与问题标记。
 * 由平台生成，随分页回执固化。REQ-ac608c0d 把它从 ES 客户端的内部类提出来给各个来源共用，字段顺序与 JSON 形状都没有变，
 * 旧的分页回执照常可读。
 */
public record LogQueryReceipt(String targetBindingHash,
                              Instant startedAt,
                              Instant finishedAt,
                              String snapshotHash,
                              List<BusinessLogQueryEvidence.Activity> activities,
                              String activityIssue) {
    public LogQueryReceipt(String targetBindingHash, Instant startedAt, Instant finishedAt, String snapshotHash,
                           List<BusinessLogQueryEvidence.Activity> activities) {
        this(targetBindingHash, startedAt, finishedAt, snapshotHash, activities, null);
    }
}
