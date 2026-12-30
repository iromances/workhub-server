package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 「待对应」汇总的查询行（REQ-f28567e3）：pm_agent_integration_task 里没有解析出账号的发起人，按平台标识分组。
 * 显示名和邮箱是这个标识在任务里用过的，用来当场再解析一次；lastSeenAt 是最近一次出现的任务时间，taskCount 是任务数。
 */
public record ImUnmappedSender(String platformUserId, String platformDisplayName, String platformEmail, LocalDateTime lastSeenAt, long taskCount) {
}
