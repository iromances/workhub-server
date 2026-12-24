-- REQ-f28567e3 数字分身接入 IM 协作平台（一期）：数字员工与 IM 分身的绑定、每一笔 IM 任务、群内模型设置、IM 用户与账号的对应。
-- 只新增四张表、pm_agent_definition 的一个新列，以及带条件的定值写入（配置项、权限码和授权），不改既有数据。
-- 停用不需要回退结构：在系统配置里关掉 agent.im.enabled，心跳、拉任务和交回就全部停止。
-- 回滚时表先保留，确认不再需要后再按下面的顺序清理（删表不可逆，会丢绑定、IM 任务记录和账号对应）：
--   DELETE FROM sys_role_permission WHERE permission_code = 'agent:im:manage'
--   DELETE FROM sys_permission WHERE permission_code = 'agent:im:manage'
--   DELETE FROM sys_config_item WHERE config_group = 'agent.im'
--   DROP TABLE pm_agent_im_task
--   DROP TABLE pm_agent_im_group_setting
--   DROP TABLE pm_agent_im_binding
--   DROP TABLE pm_im_identity
--   ALTER TABLE pm_agent_definition DROP COLUMN im_shared
-- 约定：
--   1. 新表显式声明排序规则 utf8mb4_0900_ai_ci。库默认是 utf8mb4_unicode_ci，不写会和其他表做字符列等值比较时报 1267。
--   2. 在 IM 里 @ 数字员工不设权限码（用户 2026-12-24 已定），本迁移只建 agent:im:manage，不建 agent:im:invoke。
--   3. im.integration 组的服务密钥（baseUrl、inboundToken、outboundToken）由管理员在系统配置页录入，不写进迁移。
--   4. sys_config_item 的值类型只支持 TEXT 和 SECRET，数字类的配置项也按 TEXT 存，由读取方转成数字。
--   5. 二期的三张表（pm_im_group_cursor、pm_im_discussion、pm_intake_im_link）和群聊相关配置项放在第二个迁移。

-- 1. 数字员工增加「开放到 IM」：是否作为公共数字员工出现在所有人的可用员工清单里。存量员工默认不开放。
ALTER TABLE pm_agent_definition
  ADD COLUMN im_shared TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否开放到 IM 给所有人用：0 不开放，1 公共数字员工';

-- 2. 绑定：WorkHub 数字员工与 IM Agent 一对一。密钥只存密文，agent_id 与 im_agent_id 各自唯一。
CREATE TABLE IF NOT EXISTS pm_agent_im_binding (
    id BIGINT NOT NULL AUTO_INCREMENT,
    agent_id VARCHAR(64) NOT NULL COMMENT 'WorkHub 数字员工编号',
    im_agent_id VARCHAR(64) NOT NULL COMMENT 'IM Agent 编号',
    im_agent_name VARCHAR(128) NULL COMMENT 'IM 里的显示名，以平台 /me 的返回为准',
    im_gateway VARCHAR(255) NOT NULL COMMENT '分身接口地址，形如 http://10.10.117.251:11010/agent/v1',
    im_token_encrypted TEXT NOT NULL COMMENT '分身接入密钥的密文（McpCryptoService.encrypt），任何情况下不存明文',
    run_mode VARCHAR(16) NOT NULL COMMENT 'SERVER 由 WorkHub 服务器运行，LOCAL 只建员工和绑定',
    status VARCHAR(32) NOT NULL COMMENT 'ACTIVE、TOKEN_INVALID（密钥失效）、REMOVED（已删除）',
    im_online TINYINT(1) NOT NULL DEFAULT 0 COMMENT '45 秒内有心跳为 1',
    last_heartbeat_at DATETIME(6) NULL COMMENT '最近一次心跳成功的平台时间',
    next_poll_at DATETIME(6) NULL COMMENT '连接器的轮询节流，早于它才拉任务',
    created_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁，每次变更加 1',
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_im_binding_agent (agent_id),
    UNIQUE KEY uk_agent_im_binding_im_agent (im_agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 3. 任务：每一笔 IM 任务。im_task_id 唯一索引保证一个任务只处理一次，两个实例同时拉到也只有一个插入成功。
CREATE TABLE IF NOT EXISTS pm_agent_im_task (
    id BIGINT NOT NULL AUTO_INCREMENT,
    binding_id BIGINT NOT NULL COMMENT '所属绑定 pm_agent_im_binding.id',
    im_task_id VARCHAR(64) NOT NULL COMMENT '平台任务号',
    im_group_id VARCHAR(64) NULL,
    im_group_name VARCHAR(128) NULL,
    trigger_message_id VARCHAR(64) NULL COMMENT '触发消息编号',
    trigger_seq BIGINT NULL COMMENT '触发消息在群里的序号',
    trigger_text TEXT NULL COMMENT '本次 @ 的原文',
    sender_type VARCHAR(32) NULL COMMENT '发起人类型，原样记录',
    sender_id VARCHAR(128) NULL COMMENT '发起人在 IM 里的标识，原样记录',
    sender_display_name VARCHAR(128) NULL COMMENT '发起人显示名，原样记录',
    sender_email VARCHAR(128) NULL COMMENT '发起人邮箱，原样记录（平台目前不返回，预留）',
    requester_username VARCHAR(64) NULL COMMENT '解析出的 WorkHub 账号，没对应上为空',
    conversation_id VARCHAR(64) NULL COMMENT '发起的会话',
    run_id VARCHAR(64) NULL COMMENT '发起的轮次',
    model_used VARCHAR(256) NULL COMMENT '本轮实际使用的模型',
    status VARCHAR(32) NOT NULL COMMENT 'RECEIVED、REJECTED、ACCEPTED、QUEUED、COMPLETED、FAILED、EXPIRED、REPORTED、REPORT_FAILED、DUPLICATE',
    im_accept_before DATETIME(6) NULL COMMENT '平台给的接单截止时间（生成后 5 分钟）',
    im_deadline_at DATETIME(6) NULL COMMENT '平台给的完成截止时间（接单后 24 小时）',
    accepted_at DATETIME(6) NULL,
    completed_at DATETIME(6) NULL,
    failure_code VARCHAR(64) NULL,
    failure_message VARCHAR(1000) NULL,
    report_attempts INT NOT NULL DEFAULT 0 COMMENT '交回重试次数',
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_im_task_im_task (im_task_id),
    KEY idx_agent_im_task_binding (binding_id, status),
    KEY idx_agent_im_task_requester (requester_username, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 4. 群内模型设置：在某个群里用「/模型 名称」切换后，该绑定在这个群的下一轮起用这里的模型。
CREATE TABLE IF NOT EXISTS pm_agent_im_group_setting (
    id BIGINT NOT NULL AUTO_INCREMENT,
    binding_id BIGINT NOT NULL COMMENT '所属绑定 pm_agent_im_binding.id',
    im_group_id VARCHAR(64) NOT NULL COMMENT 'IM 群编号',
    model VARCHAR(256) NOT NULL COMMENT '模型名称，取该员工可用模型目录里的名称（「/模型」指令里写的名称）',
    reasoning_level VARCHAR(32) NULL COMMENT '推理强度档位',
    updated_by VARCHAR(100) NOT NULL COMMENT '切换模型的人（WorkHub 账号）',
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_im_group_setting (binding_id, im_group_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 5. 账号对应：IM 用户与 WorkHub 账号一对一，一个账号也只能对应一个 IM 用户。
CREATE TABLE IF NOT EXISTS pm_im_identity (
    id BIGINT NOT NULL AUTO_INCREMENT,
    im_user_id VARCHAR(128) NOT NULL COMMENT 'IM 用户标识',
    im_display_name VARCHAR(128) NULL,
    im_email VARCHAR(128) NULL,
    username VARCHAR(64) NOT NULL COMMENT 'WorkHub 账号名',
    source VARCHAR(16) NOT NULL COMMENT 'CREATE（新建分身时建立）、ADMIN（管理员对应）、AUTO（自动）',
    bound_by VARCHAR(100) NULL COMMENT '建立对应的人或系统',
    bound_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_im_identity_user (im_user_id),
    UNIQUE KEY uk_im_identity_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 6. 连接器配置项（组 agent.im）。可重复执行：已存在的键不覆盖，管理员改过的值保留。
INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'enabled', 'IM 接入开关', 'TEXT', 'false', 1, '连接器总开关：关闭后不发心跳、不拉任务、不交回', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'enabled');

INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'defaultRunMode', 'IM 新建分身的默认运行方式', 'TEXT', 'SERVER', 1, 'SERVER 由 WorkHub 服务器运行分身，LOCAL 只建员工和绑定、不发心跳', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'defaultRunMode');

INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'defaultModel', 'IM 数字员工默认模型', 'TEXT', 'new-provider/glm-5.3-flash', 1, '新建数字员工、以及群设置和员工设置都没有模型时使用', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'defaultModel');

INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'defaultReasoningLevel', 'IM 数字员工默认推理强度', 'TEXT', 'high', 1, '与默认模型配套的推理强度档位', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'defaultReasoningLevel');

INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'pollIntervalMs', 'IM 拉任务间隔（毫秒）', 'TEXT', '2000', 1, '每个分身两次拉任务之间的间隔，填整数毫秒', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'pollIntervalMs');

INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'maxConcurrentTasks', 'IM 同时运行任务上限', 'TEXT', '4', 1, '全局同时运行的 IM 任务数，超出的停在已接单状态等有空位再发起，填整数', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'maxConcurrentTasks');

INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'resultMaxLength', 'IM 交回结果字符上限', 'TEXT', '9000', 1, '交回 IM 的结果超过这个字符数时截断并在末尾加提示，填整数', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'resultMaxLength');

INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.im', 'writeEnabled', 'IM 任务允许写工具', 'TEXT', 'false', 1, '本期即使打开也不放开写工具，只保留配置项给后续需求', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.im' AND x.config_key = 'writeEnabled');

-- 7. 权限码 agent:im:manage 按菜单类型写入，带路由 /agents/im-admin，挂在「Agent团队」目录下（目录由 V20261219_200000 建立）。
-- 同一个编码既是「IM 接入管理」页的菜单，也是它下面接口要求的权限。
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:im:manage' AS `permission_code`, 'IM 接入管理' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/im-admin' AS `route_path`, 18 AS `sort_order`, 1 AS `enabled`, 'IM 接入管理：绑定列表、账号对应、试点期手工绑定。在 IM 里 @ 数字员工不需要权限' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 只授给超级管理员。其余角色不补齐，由管理员在角色管理里按需授权。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` = 'agent:im:manage'
WHERE r.`role_code` = 'SUPER_ADMIN'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );
