-- REQ-1c3cc2f0：企微通讯录同步与扫码登录
-- 三张表是企微通讯录在 WorkHub 的只读镜像，只新建表，不改既有表：
-- 1. sys_wecom_department：部门，主键即企微部门ID
-- 2. sys_wecom_member：成员，主键即企微 userid；active=0 表示最近一轮同步没有返回（离职、禁用或移出应用可见范围）
-- 3. sys_wecom_member_department：成员与部门的多对多关系
-- 账号通过 sys_user.wecom_userid 关联成员行，部门、职位从成员表联查，不复制到 sys_user。
-- 回滚：删这三张表即可，数据可以从企微重新同步；同步时自动建的账号和被停用的账号不随回滚恢复。

CREATE TABLE IF NOT EXISTS `sys_wecom_department` (
  `id` BIGINT NOT NULL COMMENT '企微部门ID',
  `name` VARCHAR(128) NOT NULL,
  `parent_id` BIGINT NULL,
  `sort_order` INT NOT NULL DEFAULT 0,
  `last_seen_at` DATETIME NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `sys_wecom_member` (
  `wecom_userid` VARCHAR(128) NOT NULL,
  `name` VARCHAR(128) NOT NULL,
  `position` VARCHAR(128) NULL,
  `wecom_status` INT NULL,
  `main_department_id` BIGINT NULL,
  `active` TINYINT(1) NOT NULL DEFAULT 1,
  `first_seen_at` DATETIME NOT NULL,
  `last_seen_at` DATETIME NOT NULL,
  PRIMARY KEY (`wecom_userid`),
  KEY `idx_sys_wecom_member_name` (`name`, `active`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `sys_wecom_member_department` (
  `wecom_userid` VARCHAR(128) NOT NULL,
  `department_id` BIGINT NOT NULL,
  PRIMARY KEY (`wecom_userid`, `department_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
