-- REQ-d3447596 个人配置页签与数字员工 AI 密钥（T-01）。
-- 1) 新增个人 AI 密钥表：一人至多一行，删除后清空密文与掩码并保留行，重新登记时复用；
-- 2) pm_agent_definition 增加 agent_type，默认 PLATFORM：存量数字员工全部是平台数字员工；
-- 3) pm_agent_run 增加 ai_credential_json：记录每一轮实际使用的密钥来源与版本，空值表示未解析、等同现状；
-- 4) 预置公共 AI 密钥：系统配置里的密文条目，留空，留空时 ZCode 通道沿用服务器 ZCode 配置里的密钥；
-- 5) 预置「我的」菜单权限并授予全部启用角色。「我的」是与「系统管理」平级的顶级菜单：系统管理只有管理员有，我的所有登录用户都有。
-- 全部语句可重复执行。

-- 1) 个人 AI 密钥
CREATE TABLE IF NOT EXISTS `ai_personal_key` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `user_id` BIGINT NOT NULL COMMENT 'sys_user.id，一人至多一行',
  `secret_encrypted` VARCHAR(1024) NULL COMMENT '个人 AI 密钥的密文（ai:v1: 前缀）；删除后为空',
  `secret_mask` VARCHAR(16) NULL COMMENT '只留末 4 位；删除后为空',
  `last_used_at` DATETIME(6) NULL COMMENT '最近一次被数字员工轮次使用的时间',
  `version` INT NOT NULL DEFAULT 0 COMMENT '每替换一次加一',
  `create_time` DATETIME NULL,
  `create_by` VARCHAR(64) NULL,
  `modify_time` DATETIME NULL,
  `modify_by` VARCHAR(64) NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ai_personal_key_user` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='个人 AI 密钥：私有数字员工在归属人登记后使用';

-- 2) 数字员工类型
SET @add_agent_type = IF(
    EXISTS (
        SELECT 1
        FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'pm_agent_definition'
          AND COLUMN_NAME = 'agent_type'
    ),
    'SELECT 1',
    'ALTER TABLE pm_agent_definition ADD COLUMN agent_type VARCHAR(16) NOT NULL DEFAULT ''PLATFORM'' COMMENT ''PLATFORM 平台数字员工：全员可用，用公共 AI 密钥；PRIVATE 私有员工：归属人与管理员可用，用归属人的个人 AI 密钥'' AFTER owner_name'
);
PREPARE add_agent_type_stmt FROM @add_agent_type;
EXECUTE add_agent_type_stmt;
DEALLOCATE PREPARE add_agent_type_stmt;

-- 3) 轮次的密钥来源
SET @add_ai_credential_json = IF(
    EXISTS (
        SELECT 1
        FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'pm_agent_run'
          AND COLUMN_NAME = 'ai_credential_json'
    ),
    'SELECT 1',
    'ALTER TABLE pm_agent_run ADD COLUMN ai_credential_json TEXT NULL COMMENT ''本轮实际使用的密钥来源与版本快照；空值表示未解析，等同现状'' AFTER provider_binding_json'
);
PREPARE add_ai_credential_json_stmt FROM @add_ai_credential_json;
EXECUTE add_ai_credential_json_stmt;
DEALLOCATE PREPARE add_ai_credential_json_stmt;

-- 4) 公共 AI 密钥
INSERT INTO `sys_config_item` (
  `config_group`, `config_key`, `config_name`, `value_type`, `plain_value`, `enabled`, `remark`
)
SELECT 'ai', 'publicApiKey', '公共 AI 密钥', 'SECRET', NULL, 1,
       '平台数字员工与未登记个人密钥的私有员工在 ZCode 通道使用。留空时使用服务器 ZCode 配置里的密钥'
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_config_item`
  WHERE `config_group` = 'ai' AND `config_key` = 'publicApiKey'
);

-- 5) 「我的」菜单权限（顶级，排在系统管理之后）
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'system:personal-config:view' AS `permission_code`, '我的' AS `permission_name`, 'MENU' AS `permission_type`,
         NULL AS `parent_code`, '/personal' AS `route_path`, 60 AS `sort_order`, 1 AS `enabled`,
         '个人 AI 密钥与 MCP 个人访问令牌；与「系统管理」平级的顶级菜单，所有登录用户都有' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, 'system:personal-config:view'
FROM `sys_role` r
WHERE r.`enabled` = 1
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` existing
    WHERE existing.`role_id` = r.`id` AND existing.`permission_code` = 'system:personal-config:view'
  );
