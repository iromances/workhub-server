-- REQ-e28a2785：需求管理测试团队协作与 TestHub 集成 —— 用例库、模块树、测试点与用例评审的表。
-- 1. pm_test_module：业务线下按系统的模块树，最多四层，path 记祖孙链（含自己），用于取下级。
-- 2. pm_test_case：用例库。归属三选一：module_id > 0 是模块级；module_id = 0 且 system_name 非空是系统级；否则是业务线级。
-- 3. pm_test_case_link：用例挂需求，一条用例可以挂多个需求，并记下是新写还是复用。
-- 4. pm_test_case_history：用例的修改记录。
-- 5. pm_test_point：挂在需求上的测试点；已确认的测试点生成用例后带 case_id，用来算覆盖率。
-- 6. pm_test_review / item / comment：用例评审，每人对每条用例一条结论。
-- 7. 两张按月计数的小表，用例编号 TC、评审编号 TR 各用一张。
-- 全部 CREATE TABLE IF NOT EXISTS，可重复执行。权限码在 V20261225_010000 里登记。
-- 新表的字符列不和其他表的字符列直接等值比较（共享库排序规则不统一），跨表只用数字主键关联。

CREATE TABLE IF NOT EXISTS `pm_test_module` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `business_line_code` VARCHAR(32) NOT NULL,
  `system_name` VARCHAR(128) NOT NULL,
  `parent_id` BIGINT NOT NULL DEFAULT 0,
  `module_name` VARCHAR(128) NOT NULL,
  `path` VARCHAR(255) NOT NULL DEFAULT '/',
  `depth` TINYINT NOT NULL DEFAULT 1,
  `sort_order` INT NOT NULL DEFAULT 0,
  `status` VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `version` BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  KEY `idx_test_module_owner` (`business_line_code`, `system_name`, `parent_id`),
  KEY `idx_test_module_parent` (`parent_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_case` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `case_no` VARCHAR(32) NOT NULL,
  `business_line_code` VARCHAR(32) NOT NULL,
  `system_name` VARCHAR(128) NOT NULL DEFAULT '',
  `module_id` BIGINT NOT NULL DEFAULT 0,
  `title` VARCHAR(300) NOT NULL,
  `preconditions` TEXT NULL,
  `steps_json` MEDIUMTEXT NOT NULL,
  `expected_result` TEXT NULL,
  `data_requirements` TEXT NULL,
  `priority` VARCHAR(4) NOT NULL DEFAULT 'P1',
  `case_type` VARCHAR(16) NOT NULL DEFAULT 'FUNCTION',
  `status` VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
  `source` VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
  `origin` VARCHAR(128) NULL,
  `owner_user_name` VARCHAR(64) NOT NULL,
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_by` VARCHAR(64) NULL,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `version` BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_test_case_no` (`case_no`),
  KEY `idx_test_case_owner` (`business_line_code`, `system_name`, `module_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_case_seq` (
  `period` CHAR(6) NOT NULL,
  `last_no` INT NOT NULL DEFAULT 0,
  PRIMARY KEY (`period`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_case_link` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `case_id` BIGINT NOT NULL,
  `intake_id` BIGINT NOT NULL,
  `link_type` VARCHAR(16) NOT NULL,
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_test_case_link` (`case_id`, `intake_id`),
  KEY `idx_test_case_link_intake` (`intake_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_case_history` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `case_id` BIGINT NOT NULL,
  `action_type` VARCHAR(16) NOT NULL,
  `change_summary` VARCHAR(500) NOT NULL,
  `detail_json` MEDIUMTEXT NULL,
  `operator_user_name` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_test_case_history_case` (`case_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_point` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `intake_id` BIGINT NOT NULL,
  `title` VARCHAR(300) NOT NULL,
  `description` TEXT NULL,
  `module_name` VARCHAR(128) NULL,
  `requirement_source` VARCHAR(500) NULL,
  `scene_type` VARCHAR(16) NOT NULL DEFAULT 'NORMAL',
  `risk_level` VARCHAR(8) NOT NULL DEFAULT 'UNKNOWN',
  `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  `case_id` BIGINT NULL,
  `source` VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
  `origin` VARCHAR(64) NULL,
  `sort_order` INT NOT NULL DEFAULT 0,
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_test_point_intake` (`intake_id`, `status`, `sort_order`),
  KEY `idx_test_point_case` (`case_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_review` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `review_no` VARCHAR(32) NOT NULL,
  `title` VARCHAR(200) NOT NULL,
  `status` VARCHAR(16) NOT NULL DEFAULT 'OPEN',
  `reviewers_json` TEXT NOT NULL,
  `closed_by` VARCHAR(64) NULL,
  `closed_at` DATETIME NULL,
  `created_by` VARCHAR(64) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_test_review_no` (`review_no`),
  KEY `idx_test_review_status` (`status`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_review_seq` (
  `period` CHAR(6) NOT NULL,
  `last_no` INT NOT NULL DEFAULT 0,
  PRIMARY KEY (`period`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_review_item` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `review_id` BIGINT NOT NULL,
  `case_id` BIGINT NOT NULL,
  `reviewer_user_name` VARCHAR(64) NOT NULL,
  `conclusion` VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  `comment` VARCHAR(2000) NULL,
  `reviewed_at` DATETIME NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_test_review_item` (`review_id`, `case_id`, `reviewer_user_name`),
  KEY `idx_test_review_item_case` (`case_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pm_test_review_comment` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `review_id` BIGINT NOT NULL,
  `case_id` BIGINT NOT NULL DEFAULT 0,
  `author_user_name` VARCHAR(64) NOT NULL,
  `content` VARCHAR(2000) NOT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_test_review_comment_review` (`review_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
