-- REQ-a146f2e2 巡检五页迁至运维，保留原权限码和已发出的 /agents/ 深链。
-- 保留原有角色与按钮。通用迁移不包含组织成员、账号或特定环境的角色。
UPDATE sys_permission
SET parent_code = 'ops:view',
    sort_order = CASE permission_code
        WHEN 'agent:oncall:view' THEN 34
        WHEN 'agent:notify-policy:view' THEN 35
        WHEN 'agent:signal-incident:view' THEN 36
        WHEN 'agent:signal-config:view' THEN 37
        WHEN 'agent:patrol-center:view' THEN 38
        ELSE sort_order
    END
WHERE permission_type = 'MENU'
  AND parent_code = 'agent-team:view'
  AND permission_code IN ('agent:oncall:view', 'agent:notify-policy:view', 'agent:signal-incident:view',
                          'agent:signal-config:view', 'agent:patrol-center:view');

-- 只补原有巡检查看角色缺少的目录，不授予监测、预警或处理权限。
INSERT INTO sys_role_permission (role_id, permission_code)
SELECT DISTINCT rp.role_id, p.parent_code
FROM sys_role_permission rp
JOIN sys_permission p ON p.permission_code = rp.permission_code
WHERE p.permission_type = 'MENU' AND p.parent_code = 'ops:view'
  AND p.permission_code IN ('agent:oncall:view', 'agent:notify-policy:view', 'agent:signal-incident:view',
                            'agent:signal-config:view', 'agent:patrol-center:view')
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_permission existing
      WHERE existing.role_id = rp.role_id AND existing.permission_code = p.parent_code
  );
