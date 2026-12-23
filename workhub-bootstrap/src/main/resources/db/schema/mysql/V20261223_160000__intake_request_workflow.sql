-- REQ-d4ba7da5：需求单新建与工作流
-- 1. 立项审批流程：pm_intake_flow（按需求类型的版本，至多一个启用）、pm_intake_flow_node（节点）、
--    pm_intake_flow_node_approver（固定审批人；审批人取「这张单的开发负责人」的节点没有行）
-- 2. 阶段处理人配置：pm_intake_stage_handler（需求类型 + 动作码 → 处理人角色），带默认值，管理员可改
-- 3. 需求单与审批：pm_intake_request、pm_intake_request_seq、pm_intake_request_round、pm_intake_request_node、
--    pm_intake_request_node_approver（轮次内的快照）、pm_intake_request_decision（只追加的处理记录）
-- 4. 既有表只加可空列：pm_intake_record.applicant_user_name / test_owner_user_name，sys_notification.target_path
-- 5. 权限码、角色与授权。全部 INSERT 带 WHERE NOT EXISTS，重复执行不产生重复行；建表带 IF NOT EXISTS。
--    三条 ALTER 加列和仓库里其他迁移一样只执行一次，由 Flyway 的历史表保证，不要手工重复执行。
-- 6. 阶段处理人校验的开关：系统配置 intake.stageHandler 组的 enforce，取 true 或 false，默认 true。
-- 不回填存量数据：老需求的提出人账号、测试负责人保持为空，走「取不到时退回研发负责人」的规则；
-- 已有需求的研发负责人不按企微表单改。

CREATE TABLE IF NOT EXISTS `pm_intake_flow` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `requirement_type` VARCHAR(32) NOT NULL,
  `version` INT NOT NULL,
  `enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `updated_by` VARCHAR(64) NOT NULL,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_flow_version` (`requirement_type`, `version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_flow_node` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `flow_id` BIGINT NOT NULL,
  `seq` INT NOT NULL,
  `name` VARCHAR(64) NOT NULL,
  `approve_mode` VARCHAR(8) NOT NULL,
  `approver_source` VARCHAR(16) NOT NULL DEFAULT 'FIXED',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_flow_node_seq` (`flow_id`, `seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_flow_node_approver` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `node_id` BIGINT NOT NULL,
  `user_name` VARCHAR(64) NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_flow_node_approver` (`node_id`, `user_name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_stage_handler` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `requirement_type` VARCHAR(32) NOT NULL,
  `action_code` VARCHAR(32) NOT NULL,
  `handler_role` VARCHAR(16) NOT NULL,
  `updated_by` VARCHAR(64) NOT NULL,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_stage_handler` (`requirement_type`, `action_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_request` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `request_no` VARCHAR(24) NOT NULL,
  `requirement_type` VARCHAR(32) NOT NULL,
  `title` VARCHAR(200) NOT NULL,
  `summary` MEDIUMTEXT NOT NULL,
  `subsidiary` VARCHAR(128) NOT NULL,
  `business_line_code` VARCHAR(32) NOT NULL,
  `dev_owner_user_name` VARCHAR(64) NOT NULL,
  `quality_owner_user_name` VARCHAR(64) NULL,
  `expected_date` DATE NULL,
  `estimated_effort` VARCHAR(32) NULL,
  `etc_business` TINYINT(1) NULL,
  `remark` TEXT NULL,
  `applicant_user_name` VARCHAR(64) NOT NULL,
  `status` VARCHAR(16) NOT NULL,
  `round_count` INT NOT NULL DEFAULT 0,
  `intake_id` BIGINT NULL,
  `submitted_at` DATETIME NOT NULL,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_request_no` (`request_no`),
  KEY `idx_intake_request_applicant` (`applicant_user_name`, `status`, `submitted_at`),
  KEY `idx_intake_request_intake` (`intake_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_request_seq` (
  `period` CHAR(6) NOT NULL,
  `last_no` INT NOT NULL DEFAULT 0,
  PRIMARY KEY (`period`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_request_round` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `request_id` BIGINT NOT NULL,
  `round_no` INT NOT NULL,
  `flow_id` BIGINT NOT NULL,
  `status` VARCHAR(16) NOT NULL,
  `current_node_seq` INT NULL,
  `submitted_at` DATETIME NOT NULL,
  `finished_at` DATETIME NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_request_round` (`request_id`, `round_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_request_node` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `round_id` BIGINT NOT NULL,
  `seq` INT NOT NULL,
  `name` VARCHAR(64) NOT NULL,
  `approve_mode` VARCHAR(8) NOT NULL,
  `approver_source` VARCHAR(16) NOT NULL,
  `status` VARCHAR(16) NOT NULL,
  `started_at` DATETIME NULL,
  `finished_at` DATETIME NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_request_node_seq` (`round_id`, `seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_request_node_approver` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `node_id` BIGINT NOT NULL,
  `user_name` VARCHAR(64) NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_intake_request_node_approver` (`node_id`, `user_name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_intake_request_decision` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `round_id` BIGINT NOT NULL,
  `node_id` BIGINT NULL,
  `user_name` VARCHAR(64) NOT NULL,
  `action` VARCHAR(16) NOT NULL,
  `opinion` VARCHAR(1000) NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_intake_request_decision_round` (`round_id`, `id`),
  KEY `idx_intake_request_decision_user` (`user_name`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE `pm_intake_record` ADD COLUMN `applicant_user_name` VARCHAR(64) NULL COMMENT '提出人账号，企微收录的老需求为空';
ALTER TABLE `pm_intake_record` ADD COLUMN `test_owner_user_name` VARCHAR(64) NULL COMMENT '测试负责人账号，取不到时为空';
ALTER TABLE `sys_notification` ADD COLUMN `target_path` VARCHAR(255) NULL COMMENT '点击站内信跳转的前端路由路径';

INSERT INTO `sys_config_item` (`config_group`, `config_key`, `config_name`, `value_type`, `plain_value`, `enabled`, `remark`)
SELECT 'intake.stageHandler', 'enforce', '阶段处理人校验', 'TEXT', 'true', 1,
       'true：只有处理人（或有阶段代操作权限的人）能推进、回退、暂停、恢复需求阶段；false：有阶段操作权限就能做'
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_config_item` WHERE `config_group` = 'intake.stageHandler' AND `config_key` = 'enforce'
);

-- 阶段处理人默认值（Design 3.7）。研发需求 13 行，数据提取/运维 10 行。
INSERT INTO `pm_intake_stage_handler` (`requirement_type`, `action_code`, `handler_role`, `updated_by`)
SELECT * FROM (
  SELECT '研发需求' AS `requirement_type`, 'START_CLARIFICATION' AS `action_code`, 'DEV_OWNER' AS `handler_role`, 'system' AS `updated_by` UNION ALL
  SELECT '研发需求', 'CONFIRM_CLARIFICATION', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'COMPLETE_EVALUATION', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'CONFIRM_SCHEDULING', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'CONFIRM_DESIGN', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'SUBMIT_TESTING', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'PASS_TESTING', 'TEST_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'CONFIRM_ACCEPTANCE', 'APPLICANT', 'system' UNION ALL
  SELECT '研发需求', 'CONFIRM_RELEASE', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'CLOSE_REQUIREMENT', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'ROLLBACK_STAGE', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'PAUSE', 'DEV_OWNER', 'system' UNION ALL
  SELECT '研发需求', 'RESUME', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'CONFIRM_RECORDED', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'START_CLARIFICATION', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'CONFIRM_CLARIFICATION', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'START_PROCESSING', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'SUBMIT_ACCEPTANCE', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'CONFIRM_ACCEPTANCE', 'APPLICANT', 'system' UNION ALL
  SELECT '数据提取/运维', 'CLOSE_REQUIREMENT', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'ROLLBACK_STAGE', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'PAUSE', 'DEV_OWNER', 'system' UNION ALL
  SELECT '数据提取/运维', 'RESUME', 'DEV_OWNER', 'system'
) AS h
WHERE NOT EXISTS (
  SELECT 1 FROM `pm_intake_stage_handler` existing
  WHERE existing.`requirement_type` = h.`requirement_type` AND existing.`action_code` = h.`action_code`
);

INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'intake:request:view' AS `permission_code`, '我的需求单' AS `permission_name`, 'MENU' AS `permission_type`, 'intake:view' AS `parent_code`, '/demands/my-requests' AS `route_path`, 50 AS `sort_order`, 1 AS `enabled`, '我提的需求单：跟踪立项审批与研发进度' AS `remark` UNION ALL
  SELECT 'intake:request:create', '新建需求单', 'BUTTON', 'intake:request:view', NULL, 51, 1, '新建并提交需求单、撤回、驳回后重新提交' UNION ALL
  SELECT 'intake:approval:view', '待我审批', 'MENU', 'intake:view', '/demands/pending-approvals', 55, 1, '需求单立项审批中分配给我的节点' UNION ALL
  SELECT 'intake:stage:override', '阶段代操作', 'BUTTON', 'intake:record:view', NULL, 58, 1, '不是处理人时也能推进、回退、暂停、恢复需求阶段，历史里记代操作' UNION ALL
  SELECT 'intake:flow:manage', '需求审批流配置', 'MENU', 'system:view', '/system/intake-flow', 60, 1, '按需求类型配置立项审批节点链与阶段处理人'
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

INSERT INTO `sys_role` (`role_code`, `role_name`, `role_type`, `enabled`, `built_in`, `remark`)
SELECT * FROM (
  SELECT 'REQUESTER' AS `role_code`, '需求提出人' AS `role_name`, 'BUILT_IN' AS `role_type`, 1 AS `enabled`, 1 AS `built_in`,
         '产品和业务提需求单用：只有我的需求单，不进需求清单与看板；不自动分配给任何人' AS `remark`
) AS r
WHERE NOT EXISTS (SELECT 1 FROM `sys_role` existing WHERE existing.`role_code` = r.`role_code`);

INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('intake:request:view', 'intake:request:create', 'intake:approval:view', 'intake:stage:override', 'intake:flow:manage')
WHERE r.`role_code` IN ('SUPER_ADMIN', 'SYSTEM_ADMIN')
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 需求提出人角色：需求管理目录、我的需求单、新建需求单。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('intake:view', 'intake:request:view', 'intake:request:create')
WHERE r.`role_code` = 'REQUESTER'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 回填：能看需求清单的角色也能看「待我审批」（是审批人就能看）；能录需求的角色也能提需求单。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp_src.`role_id`, 'intake:approval:view'
FROM `sys_role_permission` rp_src
WHERE rp_src.`permission_code` = 'intake:record:view'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = rp_src.`role_id` AND rp.`permission_code` = 'intake:approval:view'
  );

INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp_src.`role_id`, p.`permission_code`
FROM `sys_role_permission` rp_src
JOIN `sys_permission` p
  ON p.`permission_code` IN ('intake:request:view', 'intake:request:create')
WHERE rp_src.`permission_code` = 'intake:record:create'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = rp_src.`role_id` AND rp.`permission_code` = p.`permission_code`
  );
