package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 待对应的 IM 用户（REQ-f28567e3）：在 IM 任务里 @ 过数字员工、至今没有解析出 WorkHub 账号的发起人。
 * lastSeenAt 是最近一次出现的时间，taskCount 是这样的任务数。
 */
public record ImUnmappedIdentityView(String imUserId, String imDisplayName, LocalDateTime lastSeenAt, long taskCount) {
}
