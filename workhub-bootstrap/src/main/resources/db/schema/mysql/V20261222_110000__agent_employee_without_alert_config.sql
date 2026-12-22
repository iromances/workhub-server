-- REQ-33693caf：数字员工去掉预警级别、预警方式、并行轮次与预警机器人，轮次结束后的通报只由巡检的通报策略决定。
-- 存量配置里的旧键清掉（员工定义表与运行快照表各一条，口径同 V20261202_100000）；两条 UPDATE 可重复执行，
-- DROP COLUMN 由 Flyway 的版本化迁移只执行一次。运行库 10 个员工均未配置预警地址，删列不丢数据。
-- 回滚：代码回退后需补回预警地址列（ALTER TABLE pm_agent_definition ADD COLUMN alert_webhook VARCHAR(600) NULL）；
-- 旧键不需要恢复，旧代码读不到时按默认值处理（P0、仅站内信、1）。

UPDATE pm_agent_definition
SET configuration_json = CAST(JSON_REMOVE(configuration_json, '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels') AS CHAR)
WHERE JSON_VALID(configuration_json)
  AND JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels');

UPDATE pm_agent_run
SET configuration_json = CAST(JSON_REMOVE(configuration_json, '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels') AS CHAR)
WHERE JSON_VALID(configuration_json)
  AND JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxConcurrentRuns', '$.alertLevel', '$.alertChannels');

ALTER TABLE pm_agent_definition DROP COLUMN alert_webhook;
