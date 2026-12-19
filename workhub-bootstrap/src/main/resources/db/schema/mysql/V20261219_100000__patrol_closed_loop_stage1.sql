-- REQ-8537152e v1.3 阶段 1：通报到人、工单闭环与驾驶舱。
-- 1. 新建值班与责任表 ops_oncall_roster：每条业务线（可按环境）配置主值班、备值班、开发负责人、业务负责人；environment_code 为空串表示全部环境。
-- 2. 新建通报策略表 ops_patrol_notify_policy：按业务线、环境、级别配置通报渠道、响应与解决时限、静默小时数；environment_code 为空串表示全部环境。
-- 3. 新建通报状态表 ops_patrol_alert_state：按业务线、环境、签名记录最近一次通报，用于静默期内不重复通报、级别上升重新通报与恢复通知。
-- 4. pm_iteration_ticket 增加工单闭环列：确认人与确认时间、响应与解决到期时间、升级层级与最近升级时间、关闭时间；存量已关闭工单的关闭时间从操作日志回填。
-- 只新增表、可空列与索引，不修改既有列的含义；新增列全部可空或带默认值，旧代码不受影响。
-- 回滚时不删表、不删列，用业务开关 workhub.patrol.notify-routing.enabled 与 workhub.patrol.ticket-sla.enabled 停止使用。

CREATE TABLE IF NOT EXISTS `ops_oncall_roster` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `business_line_code` VARCHAR(32) NOT NULL COMMENT '业务线编码',
  `environment_code` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '环境编码；空串表示全部环境',
  `role` VARCHAR(32) NOT NULL COMMENT '角色：PRIMARY 主值班、BACKUP 备值班、DEV_OWNER 开发负责人、BIZ_OWNER 业务负责人',
  `user_name` VARCHAR(64) NOT NULL COMMENT '平台用户名',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用：1 启用、0 停用',
  `remark` VARCHAR(255) NULL COMMENT '备注',
  `created_by` VARCHAR(64) NOT NULL COMMENT '创建人',
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_oncall_roster_scope_role_user` (`business_line_code`, `environment_code`, `role`, `user_name`),
  KEY `idx_oncall_roster_scope` (`business_line_code`, `environment_code`, `role`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='值班与责任表';

CREATE TABLE IF NOT EXISTS `ops_patrol_notify_policy` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `business_line_code` VARCHAR(32) NOT NULL COMMENT '业务线编码',
  `environment_code` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '环境编码；空串表示全部环境',
  `severity` VARCHAR(8) NOT NULL COMMENT '级别：P0、P1、P2',
  `channels` VARCHAR(64) NOT NULL COMMENT '通报渠道，逗号分隔：INBOX 站内信、WECOM 企微机器人',
  `respond_minutes` INT NULL COMMENT '响应时限（分钟），为空表示不检查',
  `resolve_minutes` INT NULL COMMENT '解决时限（分钟），为空表示不检查',
  `suppress_hours` INT NULL COMMENT '同一签名静默小时数，为空取默认 24',
  `created_by` VARCHAR(64) NOT NULL COMMENT '创建人',
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_patrol_notify_policy_scope` (`business_line_code`, `environment_code`, `severity`),
  KEY `idx_patrol_notify_policy_line` (`business_line_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='通报策略';

CREATE TABLE IF NOT EXISTS `ops_patrol_alert_state` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `business_line_code` VARCHAR(32) NOT NULL COMMENT '业务线编码',
  `environment_code` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '环境编码',
  `signature` VARCHAR(200) NOT NULL COMMENT '发现签名；报告未填签名时用标题代替',
  `severity` VARCHAR(8) NOT NULL COMMENT '最近一次通报的级别',
  `alert_count` INT NOT NULL DEFAULT 1 COMMENT '累计通报次数',
  `first_alerted_at` DATETIME NOT NULL COMMENT '首次通报时间',
  `last_alerted_at` DATETIME NOT NULL COMMENT '最近一次通报时间',
  `resolved_at` DATETIME NULL COMMENT '最近一次收到已解决通报的时间；为空表示仍在通报中',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_patrol_alert_state_signature` (`business_line_code`, `environment_code`, `signature`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='巡检通报状态';

ALTER TABLE `pm_iteration_ticket`
  ADD COLUMN `acknowledged_at` DATETIME NULL COMMENT '值班人或责任人确认工单的时间',
  ADD COLUMN `acknowledged_by` VARCHAR(64) NULL COMMENT '确认人',
  ADD COLUMN `respond_due_at` DATETIME NULL COMMENT '响应时限到期时间，为空表示不检查',
  ADD COLUMN `resolve_due_at` DATETIME NULL COMMENT '解决时限到期时间，为空表示不检查',
  ADD COLUMN `escalation_level` INT NOT NULL DEFAULT 0 COMMENT '升级层级：0 未升级、1 已升级到备值班与业务负责人、2 已升级到平台负责人',
  ADD COLUMN `last_escalated_at` DATETIME NULL COMMENT '最近一次升级时间',
  ADD COLUMN `closed_at` DATETIME NULL COMMENT '关闭时间；重新打开时清空';

CREATE INDEX `idx_iteration_ticket_sla` ON `pm_iteration_ticket` (`status`, `escalation_level`, `respond_due_at`, `resolve_due_at`);

-- 存量已关闭工单的关闭时间取操作日志里最近一次转入「已关闭」的时间。
UPDATE `pm_iteration_ticket` t
   SET t.`closed_at` = (
     SELECT MAX(l.`created_at`) FROM `pm_iteration_ticket_log` l
      WHERE l.`ticket_id` = t.`id` AND l.`to_status` = 'CLOSED'
   )
 WHERE t.`status` = 'CLOSED' AND t.`closed_at` IS NULL;
