-- REQ-09dc7a9d：数字员工取消行动上限（maxSteps）与运行时长（maxRunSeconds）限制。
-- 存量配置 JSON 只移除这两个键，其余内容不变；员工定义表与运行快照表各一条，按键存在性过滤，可重复执行。
-- 运行快照表是全表扫描加 JSON 函数，行数多时耗时较长，建议低峰发布。
-- 发布：迁移执行后旧版本读不到这两个键会得到 0，把轮次立即判为超限；应用须整体切换，不能新旧版本混跑，后端先于前端发布。
-- 回滚：应用回退到本次之前的版本前，先用 JSON_SET 给两个键写回默认值（maxSteps=40、maxRunSeconds=900）；各员工原先的自定义值不保留。

UPDATE pm_agent_definition
SET configuration_json = CAST(JSON_REMOVE(configuration_json, '$.maxSteps', '$.maxRunSeconds') AS CHAR)
WHERE JSON_VALID(configuration_json)
  AND (JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxSteps') OR JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxRunSeconds'));

UPDATE pm_agent_run
SET configuration_json = CAST(JSON_REMOVE(configuration_json, '$.maxSteps', '$.maxRunSeconds') AS CHAR)
WHERE JSON_VALID(configuration_json)
  AND (JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxSteps') OR JSON_CONTAINS_PATH(configuration_json, 'one', '$.maxRunSeconds'));
