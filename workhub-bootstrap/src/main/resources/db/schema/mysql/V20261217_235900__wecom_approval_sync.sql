-- REQ-1a5980f6：企微审批需求定时同步与按审批人筛选
-- 1. 单据表 pm_intake_wecom_approval：一张企微审批单一行，只存概要（编号、模板、提单时间、状态、申请人），不存表单正文和附件
-- 2. 审批人表 pm_intake_wecom_approval_approver：一张单的每个审批人一行，取企微详情里 sp_record 与 process_list（审批人节点）两处的并集
-- 3. 同步状态表 pm_intake_wecom_approval_sync_state：每个企业一行，记历史回溯位置、同步租约和最近一轮结果
-- 只新建表，不改既有表。参与同步逻辑比较的时间列（apply_time / detail_synced_at / operated_at / history_* / lease_until / last_*）
-- 一律存 Unix 秒，多个实例读写不受各自时区影响；created_at / updated_at 沿用既有表的做法。

CREATE TABLE IF NOT EXISTS `pm_intake_wecom_approval` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `corp_id` VARCHAR(64) NOT NULL,
  `approval_code` VARCHAR(64) NOT NULL,
  `template_id` VARCHAR(128) NOT NULL,
  `template_type` VARCHAR(32) NOT NULL,
  `template_name` VARCHAR(128) NOT NULL,
  `apply_time` BIGINT NOT NULL,
  `status` INT NOT NULL,
  `applicant_name` VARCHAR(128) NULL,
  `detail_hash` VARCHAR(64) NOT NULL,
  `detail_synced_at` BIGINT NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_wecom_approval_code` (`corp_id`, `approval_code`),
  KEY `idx_intake_wecom_approval_list` (`corp_id`, `template_type`, `status`, `apply_time`, `id`),
  KEY `idx_intake_wecom_approval_refresh` (`corp_id`, `status`, `apply_time`, `detail_synced_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_wecom_approval_approver` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `approval_id` BIGINT NOT NULL,
  `userid` VARCHAR(64) NOT NULL,
  `node_index` INT NOT NULL,
  `step_status` INT NOT NULL,
  `operated_at` BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_wecom_approver` (`approval_id`, `userid`),
  KEY `idx_intake_wecom_approver_user` (`userid`, `approval_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_wecom_approval_sync_state` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `corp_id` VARCHAR(64) NOT NULL,
  `history_since` BIGINT NOT NULL,
  `history_covered_until` BIGINT NOT NULL,
  `lease_owner` VARCHAR(80) NULL,
  `lease_until` BIGINT NULL,
  `last_started_at` BIGINT NULL,
  `last_finished_at` BIGINT NULL,
  `last_status` VARCHAR(16) NULL,
  `last_message` VARCHAR(500) NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_wecom_sync_state_corp` (`corp_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
