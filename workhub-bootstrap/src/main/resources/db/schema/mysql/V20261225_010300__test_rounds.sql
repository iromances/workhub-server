-- REQ-e28a2785：需求管理测试团队协作与 TestHub 集成 —— 测试轮次。
-- 1. pm_test_round：测试轮次。一个需求可以有多轮，seq_no 是这个需求的第几轮。自动执行开关 auto_execute_enabled 默认关。
-- 2. pm_test_round_case：一轮里的用例和结果。人工记的结果 result_source 是 HUMAN，数字员工回写的是 AGENT；ERROR 是执行出错，不算失败。
-- 3. pm_test_round_seq：轮次编号按月计数的小表，编号 TR + yyyyMM + 四位。
-- 4. pm_iteration_ticket 多四个可空列和一种来源 TEST_BUG：测试轮次里一键提的缺陷。加列和加索引不幂等，靠 Flyway 历史，只执行一次。
-- 5. 配置项 test.autoExecute.enabled：自动执行的全局开关，默认 true；出问题时关掉它，所有轮次的自动执行入口都不可用，人工执行不受影响。
-- 两张新表和计数表都是 CREATE TABLE IF NOT EXISTS，可重复执行。新表的字符列不和其他表的字符列直接等值比较（共享库排序规则不统一）。
CREATE TABLE IF NOT EXISTS `pm_test_round` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `round_no` VARCHAR(32) NOT NULL,
  `intake_id` BIGINT NOT NULL,
  `seq_no` INT NOT NULL,
  `title` VARCHAR(128) NOT NULL,
  `round_type` VARCHAR(16) NOT NULL DEFAULT 'FUNCTION',
  `environment_code` VARCHAR(64) NULL,
  `status` VARCHAR(16) NOT NULL DEFAULT 'OPEN',
  `auto_execute_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `execute_agent_id` VARCHAR(64) NULL,
  `execute_status` VARCHAR(16) NULL,
  `execute_run_id` VARCHAR(64) NULL,
  `execute_summary` VARCHAR(1024) NULL,
  `skill_ids_json` VARCHAR(1000) NULL,
  `report_json` MEDIUMTEXT NULL,
  `waiver_reason` VARCHAR(500) NULL,
  `waived_by` VARCHAR(64) NULL,
  `waived_at` DATETIME NULL,
  `closed_by` VARCHAR(64) NULL,
  `closed_at` DATETIME NULL,
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `version` BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_test_round_no` (`round_no`),
  UNIQUE KEY `uk_test_round_intake_seq` (`intake_id`, `seq_no`),
  KEY `idx_test_round_intake_status` (`intake_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_round_case` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `round_id` BIGINT NOT NULL,
  `case_id` BIGINT NOT NULL,
  `intake_id` BIGINT NOT NULL,
  `assignee_user_name` VARCHAR(64) NULL,
  `result` VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  `result_source` VARCHAR(16) NULL,
  `ai_reason` VARCHAR(1000) NULL,
  `agent_run_id` VARCHAR(64) NULL,
  `ticket_id` BIGINT NULL,
  `remark` VARCHAR(2000) NULL,
  `tested_by` VARCHAR(64) NULL,
  `tested_at` DATETIME NULL,
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `version` BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_test_round_case` (`round_id`, `case_id`),
  KEY `idx_test_round_case_intake` (`intake_id`, `case_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_round_seq` (
  `period` CHAR(6) NOT NULL,
  `last_no` INT NOT NULL DEFAULT 0,
  PRIMARY KEY (`period`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE `pm_iteration_ticket` ADD COLUMN `intake_id` BIGINT NULL;
ALTER TABLE `pm_iteration_ticket` ADD COLUMN `test_round_id` BIGINT NULL;
ALTER TABLE `pm_iteration_ticket` ADD COLUMN `test_case_id` BIGINT NULL;
ALTER TABLE `pm_iteration_ticket` ADD COLUMN `zentao_bug_id` VARCHAR(64) NULL;
ALTER TABLE `pm_iteration_ticket` ADD INDEX `idx_iteration_ticket_intake` (`intake_id`);

INSERT INTO `sys_config_item` (`config_group`, `config_key`, `config_name`, `value_type`, `plain_value`, `enabled`, `remark`)
SELECT 'test.autoExecute', 'enabled', '测试自动执行总开关', 'TEXT', 'true', 1,
       'true：测试轮次里可以打开自动执行并把用例交给数字员工；false：所有轮次的自动执行入口都不可用，人工执行不受影响（REQ-e28a2785）'
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_config_item` WHERE `config_group` = 'test.autoExecute' AND `config_key` = 'enabled'
);
