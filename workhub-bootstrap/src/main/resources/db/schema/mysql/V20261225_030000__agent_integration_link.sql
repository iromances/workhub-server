-- REQ-f28567e3 云端分身与其他 Agent 的关联（T-23a，Design 3.12）：建关联表和待送达表，平台任务表加来源和关联两列，
-- 新增配置项 agent.integration.peerOutboxRetentionDays，并把本地运行方式（LOCAL）的数据去掉。
-- 在「依次执行过 093500、235900 的库」和「从头执行全部迁移的全新库」上结果一致：本迁移只引用改名之后的名字
-- （表 pm_agent_integration_binding、pm_agent_integration_task，配置组 agent.integration），带条件的数据语句可重复执行。
-- 待送达表这一步只建表，写入、重推和过期清理在 T-23b 实现。
-- 回滚（按相反的顺序执行，改回之后代码也要回到本迁移之前的版本。删表不可逆，会丢关联和待送达的消息，确认不再需要后再做）：
--   DELETE FROM sys_config_item WHERE config_group = 'agent.integration' AND config_key = 'peerOutboxRetentionDays'
--   UPDATE sys_config_item SET remark = 'SERVER 由 WorkHub 服务器运行分身，LOCAL 只建员工和绑定、不发心跳' WHERE config_group = 'agent.integration' AND config_key = 'defaultRunMode' AND remark = 'SERVER 由 WorkHub 服务器运行分身，已不再提供 LOCAL，本地 Agent 通过关联与云端分身直连'
--   ALTER TABLE pm_agent_integration_binding MODIFY COLUMN run_mode VARCHAR(16) NOT NULL COMMENT 'SERVER 由 WorkHub 服务器运行，LOCAL 只建员工和绑定'
--   ALTER TABLE pm_agent_integration_task DROP INDEX idx_agent_integration_task_link, DROP COLUMN link_id, DROP COLUMN source
--   DROP TABLE pm_agent_integration_peer_outbox
--   DROP TABLE pm_agent_integration_link
-- 存量的 LOCAL 绑定和默认运行方式改成 SERVER 之后分不出哪些原来是 LOCAL，回滚时不改回。
-- 约定：
--   1. 脚本里的字符串不含分号与转义引号（与仓库里其他迁移的拆分规则一致）。
--   2. 改列注释用 MODIFY COLUMN，MySQL 要求把整列的定义重述一遍：类型、是否可空照 V20261224_093500 原样写，只换注释。
--   3. 任务表的三处变更写在一条 ALTER TABLE 里，MySQL 上一次完成（原子 DDL）。服务层的验收用例在 H2 上把它拆成三条等价语句执行。

-- ===== 1. 关联：云端分身与对方 Agent 的一次关联 =====
-- 一个云端分身可以关联多个对方 Agent，同一个对方 Agent 对一个云端分身只有一条（唯一键）。解除后这一行保留，重新关联时在原行上启用。
-- 两把方向相反的凭据都不存明文：WorkHub 发给对方的关联凭据只存 SHA-256 摘要（明文只在建立或重发的那一次返回），
-- 对方给 WorkHub 的凭据只存密文。
CREATE TABLE IF NOT EXISTS pm_agent_integration_link (
    id BIGINT NOT NULL AUTO_INCREMENT,
    agent_id VARCHAR(64) NOT NULL COMMENT '云端分身，WorkHub 数字员工编号',
    peer_type VARCHAR(16) NOT NULL COMMENT '对方 Agent 的类型：LOCAL 本地、PLATFORM 平台内、EXTERNAL 平台外',
    peer_agent_id VARCHAR(64) NOT NULL COMMENT '对方 Agent 在它那一侧的编号',
    peer_agent_name VARCHAR(128) NOT NULL COMMENT '对方 Agent 的名字',
    peer_endpoint VARCHAR(255) NOT NULL COMMENT 'WorkHub 直连调对方 Agent 的地址，形如 http://10.10.8.21:18080/agent/peer',
    peer_token_encrypted TEXT NOT NULL COMMENT '对方给 WorkHub 的凭据的密文（McpCryptoService.encrypt），任何情况下不存明文',
    credential_hash VARCHAR(128) NOT NULL COMMENT 'WorkHub 发给对方的关联凭据的 SHA-256 摘要（小写十六进制），明文不落库',
    peer_username VARCHAR(64) NOT NULL COMMENT '对方 Agent 背后的人（WorkHub 账号名），权限跟他走',
    status VARCHAR(16) NOT NULL COMMENT 'ACTIVE 启用、REVOKED 已解除',
    created_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁，每次变更加 1',
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_integration_link_peer (agent_id, peer_type, peer_agent_id),
    UNIQUE KEY uk_agent_integration_link_credential (credential_hash),
    KEY idx_agent_integration_link_peer_username (peer_username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ===== 2. 待送达：WorkHub 要推给对方 Agent、还没有送到的消息 =====
-- 送达即不留：推送成功或对方取走后立刻清空 payload，状态记 DELIVERED，只留一条不含正文的回执。
-- 送不到的留着等重推或被取走，超过保留期（配置项 agent.integration.peerOutboxRetentionDays）丢弃并记告警。
-- 同一条消息只入队一次，由 link_id 加 message_id 的唯一键保证。
CREATE TABLE IF NOT EXISTS pm_agent_integration_peer_outbox (
    id BIGINT NOT NULL AUTO_INCREMENT,
    link_id BIGINT NOT NULL COMMENT '所属关联 pm_agent_integration_link.id',
    type VARCHAR(16) NOT NULL COMMENT 'reply 回复、message 主动消息、task_result 任务结果、task_failed 任务失败',
    message_id VARCHAR(64) NOT NULL COMMENT '消息编号，由 WorkHub 生成',
    quote_message_id VARCHAR(64) NULL COMMENT '回复的那条消息的编号',
    task_id VARCHAR(64) NULL COMMENT '转派任务的任务号，任务结果和任务失败才有',
    payload MEDIUMTEXT NULL COMMENT '消息正文，送达或被取走后清空，不写日志',
    attempts INT NOT NULL DEFAULT 0 COMMENT '已经尝试推送的次数',
    next_retry_at DATETIME(6) NULL COMMENT '下一次可以推送的时间',
    status VARCHAR(16) NOT NULL COMMENT 'PENDING 待送达、DELIVERED 已送达、EXPIRED 超过保留期已丢弃',
    created_at DATETIME(6) NOT NULL,
    delivered_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    KEY idx_agent_integration_peer_outbox_link (link_id, status, next_retry_at),
    UNIQUE KEY uk_agent_integration_peer_outbox_message (link_id, message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- ===== 3. 平台任务表加两列：来源和关联 =====
-- source：PLATFORM 平台任务、PEER 其他 Agent 转派的任务。存量任务全部是平台任务，默认值就是 PLATFORM。
-- link_id：转派任务来自的关联，平台任务为空。
ALTER TABLE pm_agent_integration_task
  ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'PLATFORM' COMMENT 'PLATFORM 平台任务、PEER 其他 Agent 转派的任务',
  ADD COLUMN link_id BIGINT NULL COMMENT '转派任务来自的关联 pm_agent_integration_link.id，平台任务为空',
  ADD KEY idx_agent_integration_task_link (link_id);

-- ===== 4. 去掉本地运行方式（Design 3.12「跟着改的」）=====
-- 经接口建立的分身一律由 WorkHub 服务器运行，本地 Agent 改为通过关联与云端分身直连。存量的 LOCAL 绑定改成 SERVER，
-- 连接器下一轮就为它发心跳、拉任务。
UPDATE pm_agent_integration_binding SET run_mode='SERVER' WHERE run_mode='LOCAL';

-- 列注释还写着 LOCAL：类型和约束照一期迁移的定义原样重述，只改注释。
ALTER TABLE pm_agent_integration_binding
  MODIFY COLUMN run_mode VARCHAR(16) NOT NULL COMMENT 'SERVER 由 WorkHub 服务器运行分身，已不再提供 LOCAL，本地 Agent 通过关联与云端分身直连';

-- 配置项 agent.integration.defaultRunMode：值是 LOCAL 时改成 SERVER。备注里仍是旧说法时才换，管理员自己改过的文字保留。
-- 名称「经接入平台新建分身的默认运行方式」没有提 LOCAL，不改。
UPDATE sys_config_item
SET plain_value = CASE WHEN plain_value = 'LOCAL' THEN 'SERVER' ELSE plain_value END,
    remark = CASE WHEN remark = 'SERVER 由 WorkHub 服务器运行分身，LOCAL 只建员工和绑定、不发心跳'
                  THEN 'SERVER 由 WorkHub 服务器运行分身，已不再提供 LOCAL，本地 Agent 通过关联与云端分身直连' ELSE remark END
WHERE config_group = 'agent.integration' AND config_key = 'defaultRunMode';

-- ===== 5. 新配置项：待送达消息保留天数（默认 7 天，用户 2026-12-25 确认）=====
-- 可重复执行：已存在的键不覆盖，管理员改过的值保留。
INSERT INTO sys_config_item(config_group, config_key, config_name, value_type, plain_value, enabled, remark, created_at, updated_at)
SELECT 'agent.integration', 'peerOutboxRetentionDays', '待送达消息保留天数', 'TEXT', '7', 1, '推给对方 Agent 但没送到的消息最多保留多少天，到期丢弃并记告警，填 1 到 365 的整数', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_config_item x WHERE x.config_group = 'agent.integration' AND x.config_key = 'peerOutboxRetentionDays');
