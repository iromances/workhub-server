-- REQ-f28567e3 Agent 接入的命名中性化（T-20）：数字分身接入的是 WorkHub 对外统一的 Agent 接入方式，不限于 IM。
-- 把一期迁移（V20261224_093500）里带 im 的表名、列名、索引名、配置组、权限码、会话来源和任务码改成中性的名字：
--   表、列、索引：platform_*；配置组 agent.im -> agent.integration，服务密钥 im.integration.inboundToken -> agent.integration.serviceToken；
--   权限码 agent:im:manage -> agent:integration:manage；会话来源 IM_TASK -> AGENT_TASK；任务码 IM_AGENT_CONNECTOR -> AGENT_CONNECTOR。
-- 只改名，不改类型和约束：列的类型、是否可空、默认值原样保留（CHANGE COLUMN 时照一期迁移重述），四张表里的数据不动。
-- 在「已执行过 093500 的库」和「先执行 093500 再执行本迁移的全新库」上结果一致：带条件的数据语句用 NOT EXISTS 防重复，
-- 库里没有对应行时什么也不做（例如服务密钥由管理员按环境录入，没有录入的库就没有这一行）。
-- 不回填历史：审计（pm_agent_audit、sys_operation_log）、站内信、任务执行历史（sys_job_execution_log）里已经写入的旧标识保持原样。
-- 回滚（按相反的顺序执行，改回之后代码也要回到改名前的版本。全部是改名，可以原路改回）：
--   UPDATE sys_job_config SET job_code = 'IM_AGENT_CONNECTOR', job_name = 'IM分身连接器', param_desc = '无参数；手动触发即执行一轮心跳、拉任务、接单与对账（受 agent.im.enabled 控制，幂等）' WHERE job_code = 'AGENT_CONNECTOR';
--   UPDATE pm_agent_conversation SET source = 'IM_TASK' WHERE source = 'AGENT_TASK';
--   UPDATE sys_role_permission SET permission_code = 'agent:im:manage' WHERE permission_code = 'agent:integration:manage';
--   UPDATE sys_permission SET permission_code = 'agent:im:manage', permission_name = 'IM 接入管理', route_path = '/agents/im-admin', remark = 'IM 接入管理：绑定列表、账号对应、试点期手工绑定。在 IM 里 @ 数字员工不需要权限' WHERE permission_code = 'agent:integration:manage';
--   UPDATE sys_config_item SET config_group = 'im.integration', config_key = 'inboundToken' WHERE config_group = 'agent.integration' AND config_key = 'serviceToken';
--   UPDATE sys_config_item SET config_group = 'agent.im' WHERE config_group = 'agent.integration' AND config_key IN ('enabled','defaultRunMode','defaultModel','defaultReasoningLevel','pollIntervalMs','maxConcurrentTasks','resultMaxLength','writeEnabled');
--   UPDATE sys_config_item SET config_name = 'IM 接入开关' WHERE config_group = 'agent.im' AND config_key = 'enabled';
--   UPDATE sys_config_item SET config_name = 'IM 新建分身的默认运行方式' WHERE config_group = 'agent.im' AND config_key = 'defaultRunMode';
--   UPDATE sys_config_item SET config_name = 'IM 数字员工默认模型' WHERE config_group = 'agent.im' AND config_key = 'defaultModel';
--   UPDATE sys_config_item SET config_name = 'IM 数字员工默认推理强度' WHERE config_group = 'agent.im' AND config_key = 'defaultReasoningLevel';
--   UPDATE sys_config_item SET config_name = 'IM 拉任务间隔（毫秒）' WHERE config_group = 'agent.im' AND config_key = 'pollIntervalMs';
--   UPDATE sys_config_item SET config_name = 'IM 同时运行任务上限', remark = '全局同时运行的 IM 任务数，超出的停在已接单状态等有空位再发起，填整数' WHERE config_group = 'agent.im' AND config_key = 'maxConcurrentTasks';
--   UPDATE sys_config_item SET config_name = 'IM 交回结果字符上限', remark = '交回 IM 的结果超过这个字符数时截断并在末尾加提示，填整数' WHERE config_group = 'agent.im' AND config_key = 'resultMaxLength';
--   UPDATE sys_config_item SET config_name = 'IM 任务允许写工具' WHERE config_group = 'agent.im' AND config_key = 'writeEnabled';
--   ALTER TABLE pm_agent_integration_identity RENAME INDEX uk_agent_integration_identity_username TO uk_im_identity_username, RENAME INDEX uk_agent_integration_identity_user TO uk_im_identity_user;
--   ALTER TABLE pm_agent_integration_identity CHANGE COLUMN platform_email im_email VARCHAR(128) NULL, CHANGE COLUMN platform_display_name im_display_name VARCHAR(128) NULL, CHANGE COLUMN platform_user_id im_user_id VARCHAR(128) NOT NULL COMMENT 'IM 用户标识';
--   ALTER TABLE pm_agent_integration_group_setting RENAME INDEX uk_agent_integration_group_setting TO uk_agent_im_group_setting;
--   ALTER TABLE pm_agent_integration_group_setting CHANGE COLUMN platform_group_id im_group_id VARCHAR(64) NOT NULL COMMENT 'IM 群编号', CHANGE COLUMN binding_id binding_id BIGINT NOT NULL COMMENT '所属绑定 pm_agent_im_binding.id';
--   ALTER TABLE pm_agent_integration_task RENAME INDEX idx_agent_integration_task_requester TO idx_agent_im_task_requester, RENAME INDEX idx_agent_integration_task_binding TO idx_agent_im_task_binding, RENAME INDEX uk_agent_integration_task_platform_task TO uk_agent_im_task_im_task;
--   ALTER TABLE pm_agent_integration_task CHANGE COLUMN platform_deadline_at im_deadline_at DATETIME(6) NULL COMMENT '平台给的完成截止时间（接单后 24 小时）', CHANGE COLUMN platform_accept_before im_accept_before DATETIME(6) NULL COMMENT '平台给的接单截止时间（生成后 5 分钟）', CHANGE COLUMN sender_id sender_id VARCHAR(128) NULL COMMENT '发起人在 IM 里的标识，原样记录', CHANGE COLUMN platform_group_name im_group_name VARCHAR(128) NULL, CHANGE COLUMN platform_group_id im_group_id VARCHAR(64) NULL, CHANGE COLUMN platform_task_id im_task_id VARCHAR(64) NOT NULL COMMENT '平台任务号', CHANGE COLUMN binding_id binding_id BIGINT NOT NULL COMMENT '所属绑定 pm_agent_im_binding.id';
--   ALTER TABLE pm_agent_integration_binding RENAME INDEX uk_agent_integration_binding_platform_agent TO uk_agent_im_binding_im_agent, RENAME INDEX uk_agent_integration_binding_agent TO uk_agent_im_binding_agent;
--   ALTER TABLE pm_agent_integration_binding CHANGE COLUMN platform_online im_online TINYINT(1) NOT NULL DEFAULT 0 COMMENT '45 秒内有心跳为 1', CHANGE COLUMN platform_token_encrypted im_token_encrypted TEXT NOT NULL COMMENT '分身接入密钥的密文（McpCryptoService.encrypt），任何情况下不存明文', CHANGE COLUMN platform_gateway im_gateway VARCHAR(255) NOT NULL COMMENT '分身接口地址，形如 http://10.10.117.251:11010/agent/v1', CHANGE COLUMN platform_agent_name im_agent_name VARCHAR(128) NULL COMMENT 'IM 里的显示名，以平台 /me 的返回为准', CHANGE COLUMN platform_agent_id im_agent_id VARCHAR(64) NOT NULL COMMENT 'IM Agent 编号';
--   ALTER TABLE pm_agent_definition CHANGE COLUMN integration_shared im_shared TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否开放到 IM 给所有人用：0 不开放，1 公共数字员工';
--   RENAME TABLE pm_agent_integration_identity TO pm_im_identity, pm_agent_integration_group_setting TO pm_agent_im_group_setting, pm_agent_integration_task TO pm_agent_im_task, pm_agent_integration_binding TO pm_agent_im_binding;
-- 约定：
--   1. 脚本里的字符串不含分号与转义引号（与仓库里其他迁移的拆分规则一致）。
--   2. 先改表名再改列和索引：后面的语句都按新表名写。
--   3. 数据语句里引用正在更新的同一张表时，把子查询包成带 DISTINCT 的派生表：MySQL 不允许在 UPDATE 的子查询里直接读被更新的表，
--      带 DISTINCT 的派生表一定被物化，H2（MODE=MySQL）也认这种写法，服务层的验收用例靠它在 H2 上执行同一份逻辑。

-- ===== 1. 表名 =====
RENAME TABLE pm_agent_im_binding TO pm_agent_integration_binding,
  pm_agent_im_task TO pm_agent_integration_task,
  pm_agent_im_group_setting TO pm_agent_integration_group_setting,
  pm_im_identity TO pm_agent_integration_identity;

-- ===== 2. pm_agent_definition：开放标记 =====
ALTER TABLE pm_agent_definition
  CHANGE COLUMN im_shared integration_shared TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否开放给接入平台的所有人使用：0 不开放，1 公共数字员工';

-- ===== 3. 绑定 =====
ALTER TABLE pm_agent_integration_binding
  CHANGE COLUMN im_agent_id platform_agent_id VARCHAR(64) NOT NULL COMMENT '平台 Agent 编号',
  CHANGE COLUMN im_agent_name platform_agent_name VARCHAR(128) NULL COMMENT '接入平台里的显示名，以平台 /me 的返回为准',
  CHANGE COLUMN im_gateway platform_gateway VARCHAR(255) NOT NULL COMMENT '平台接口地址，形如 http://10.10.117.251:11010/agent/v1',
  CHANGE COLUMN im_token_encrypted platform_token_encrypted TEXT NOT NULL COMMENT '平台 Agent 接入密钥的密文（McpCryptoService.encrypt），任何情况下不存明文',
  CHANGE COLUMN im_online platform_online TINYINT(1) NOT NULL DEFAULT 0 COMMENT '45 秒内有心跳为 1';

ALTER TABLE pm_agent_integration_binding
  RENAME INDEX uk_agent_im_binding_agent TO uk_agent_integration_binding_agent,
  RENAME INDEX uk_agent_im_binding_im_agent TO uk_agent_integration_binding_platform_agent;

-- ===== 4. 平台任务 =====
ALTER TABLE pm_agent_integration_task
  CHANGE COLUMN binding_id binding_id BIGINT NOT NULL COMMENT '所属绑定 pm_agent_integration_binding.id',
  CHANGE COLUMN im_task_id platform_task_id VARCHAR(64) NOT NULL COMMENT '平台任务号',
  CHANGE COLUMN im_group_id platform_group_id VARCHAR(64) NULL,
  CHANGE COLUMN im_group_name platform_group_name VARCHAR(128) NULL,
  CHANGE COLUMN sender_id sender_id VARCHAR(128) NULL COMMENT '发起人在接入平台里的标识，原样记录',
  CHANGE COLUMN im_accept_before platform_accept_before DATETIME(6) NULL COMMENT '平台给的接单截止时间（生成后 5 分钟）',
  CHANGE COLUMN im_deadline_at platform_deadline_at DATETIME(6) NULL COMMENT '平台给的完成截止时间（接单后 24 小时）';

ALTER TABLE pm_agent_integration_task
  RENAME INDEX uk_agent_im_task_im_task TO uk_agent_integration_task_platform_task,
  RENAME INDEX idx_agent_im_task_binding TO idx_agent_integration_task_binding,
  RENAME INDEX idx_agent_im_task_requester TO idx_agent_integration_task_requester;

-- ===== 5. 群内模型设置 =====
ALTER TABLE pm_agent_integration_group_setting
  CHANGE COLUMN binding_id binding_id BIGINT NOT NULL COMMENT '所属绑定 pm_agent_integration_binding.id',
  CHANGE COLUMN im_group_id platform_group_id VARCHAR(64) NOT NULL COMMENT '会话编号';

ALTER TABLE pm_agent_integration_group_setting
  RENAME INDEX uk_agent_im_group_setting TO uk_agent_integration_group_setting;

-- ===== 6. 账号对应 =====
ALTER TABLE pm_agent_integration_identity
  CHANGE COLUMN im_user_id platform_user_id VARCHAR(128) NOT NULL COMMENT '平台用户标识',
  CHANGE COLUMN im_display_name platform_display_name VARCHAR(128) NULL,
  CHANGE COLUMN im_email platform_email VARCHAR(128) NULL;

ALTER TABLE pm_agent_integration_identity
  RENAME INDEX uk_im_identity_user TO uk_agent_integration_identity_user,
  RENAME INDEX uk_im_identity_username TO uk_agent_integration_identity_username;

-- ===== 7. 配置项：组 agent.im -> agent.integration（8 行逐个写；键名不变）=====
-- 名称和备注里仍是旧说法时才换成新说法，管理员自己改过的文字保留。库里已经有同组同键的一行时不动这一行。
UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 接入开关' THEN 'Agent 接入开关' ELSE config_name END
WHERE config_group = 'agent.im' AND config_key = 'enabled'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'enabled');

UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 新建分身的默认运行方式' THEN '经接入平台新建分身的默认运行方式' ELSE config_name END
WHERE config_group = 'agent.im' AND config_key = 'defaultRunMode'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'defaultRunMode');

UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 数字员工默认模型' THEN '接入平台数字员工默认模型' ELSE config_name END
WHERE config_group = 'agent.im' AND config_key = 'defaultModel'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'defaultModel');

UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 数字员工默认推理强度' THEN '接入平台数字员工默认推理强度' ELSE config_name END
WHERE config_group = 'agent.im' AND config_key = 'defaultReasoningLevel'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'defaultReasoningLevel');

UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 拉任务间隔（毫秒）' THEN 'Agent 接入拉任务间隔（毫秒）' ELSE config_name END
WHERE config_group = 'agent.im' AND config_key = 'pollIntervalMs'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'pollIntervalMs');

UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 同时运行任务上限' THEN 'Agent 接入同时运行任务上限' ELSE config_name END,
    remark = CASE WHEN remark = '全局同时运行的 IM 任务数，超出的停在已接单状态等有空位再发起，填整数'
                  THEN '全局同时运行的平台任务数，超出的停在已接单状态等有空位再发起，填整数' ELSE remark END
WHERE config_group = 'agent.im' AND config_key = 'maxConcurrentTasks'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'maxConcurrentTasks');

UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 交回结果字符上限' THEN 'Agent 接入交回结果字符上限' ELSE config_name END,
    remark = CASE WHEN remark = '交回 IM 的结果超过这个字符数时截断并在末尾加提示，填整数'
                  THEN '交回接入平台的结果超过这个字符数时截断并在末尾加提示，填整数' ELSE remark END
WHERE config_group = 'agent.im' AND config_key = 'resultMaxLength'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'resultMaxLength');

UPDATE sys_config_item
SET config_group = 'agent.integration',
    config_name = CASE WHEN config_name = 'IM 任务允许写工具' THEN '平台任务允许写工具' ELSE config_name END
WHERE config_group = 'agent.im' AND config_key = 'writeEnabled'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'writeEnabled');

-- 服务密钥：组 im.integration、键 inboundToken -> 组 agent.integration、键 serviceToken。名称和备注是管理员录入的，不动。
UPDATE sys_config_item
SET config_group = 'agent.integration', config_key = 'serviceToken'
WHERE config_group = 'im.integration' AND config_key = 'inboundToken'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT config_group, config_key FROM sys_config_item) existing
                  WHERE existing.config_group = 'agent.integration' AND existing.config_key = 'serviceToken');

-- ===== 8. 权限码（同一个编码既是「Agent 接入管理」页的菜单，也是它下面接口要求的权限）=====
UPDATE sys_permission
SET permission_code = 'agent:integration:manage',
    permission_name = 'Agent 接入管理',
    route_path = '/agents/integration',
    remark = CASE WHEN remark = 'IM 接入管理：绑定列表、账号对应、试点期手工绑定。在 IM 里 @ 数字员工不需要权限'
                  THEN 'Agent 接入管理：绑定列表、账号对应、试点期手工绑定。在接入平台里 @ 数字员工不需要权限' ELSE remark END
WHERE permission_code = 'agent:im:manage'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT permission_code FROM sys_permission) existing
                  WHERE existing.permission_code = 'agent:integration:manage');

-- (role_id, permission_code) 唯一：新码此前不存在，直接改。某个角色已经有了新码时跳过它，不撞唯一键。
UPDATE sys_role_permission
SET permission_code = 'agent:integration:manage'
WHERE permission_code = 'agent:im:manage'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT role_id, permission_code FROM sys_role_permission) existing
                  WHERE existing.role_id = sys_role_permission.role_id
                    AND existing.permission_code = 'agent:integration:manage');

-- ===== 9. 会话来源 =====
UPDATE pm_agent_conversation SET source = 'AGENT_TASK' WHERE source = 'IM_TASK';

-- ===== 10. 连接器的任务配置（sys_job_config 由 DynamicJobScheduler 启动时按任务码补种，名称和说明只在补种时写入）=====
-- 不改这一行的话，启动后会为新任务码再种一行，旧的这一行留着成为孤儿，管理员调过的调度值和启停也会丢。job_code 唯一，新码已存在时不动。
UPDATE sys_job_config
SET job_code = 'AGENT_CONNECTOR',
    job_name = '平台 Agent 连接器',
    param_desc = '无参数；手动触发即执行一轮心跳、拉任务、接单与对账（受 agent.integration.enabled 控制，幂等）'
WHERE job_code = 'IM_AGENT_CONNECTOR'
  AND NOT EXISTS (SELECT 1 FROM (SELECT DISTINCT job_code FROM sys_job_config) existing
                  WHERE existing.job_code = 'AGENT_CONNECTOR');
