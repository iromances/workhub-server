-- REQ-d19d2973：数字员工岗位删除「后端开发」「前端开发」「移动开发」，开发类只保留「全栈开发」。
-- 三条来自 V20261116_170000 的种子，由 V20261222_100000 恢复；两个迁移在运行库已应用（checksum 不可变），故新建迁移软删。
-- 只动这三条在用的行，使用者自己增删的其他岗位不碰；条件带 is_delete = 0，可重复执行。
-- 员工定义与运行快照里的 position 不改：起草时运行库里没有员工选用这三个岗位。
-- 回滚：UPDATE dict SET is_delete = 0, delete_time = NULL, delete_by = NULL
--       WHERE dict_type = 'agentPosition' AND enum_code IN ('BACKEND', 'FRONTEND', 'MOBILE') AND delete_by = 'flyway-agent-position';
UPDATE dict
SET is_delete = 1,
    delete_time = CURRENT_TIMESTAMP,
    delete_by = 'flyway-agent-position'
WHERE dict_type = 'agentPosition'
  AND enum_code IN ('BACKEND', 'FRONTEND', 'MOBILE')
  AND is_delete = 0;
