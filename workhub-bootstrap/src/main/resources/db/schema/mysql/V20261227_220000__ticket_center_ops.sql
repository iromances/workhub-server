-- 保留工单权限与旧链接，仅调整菜单归属，补齐原有查看角色的运维目录。
UPDATE sys_permission SET parent_code = 'ops:view', sort_order = 39
WHERE permission_code = 'demand:ticket:view' AND permission_type = 'MENU';
INSERT INTO sys_role_permission (role_id, permission_code)
SELECT DISTINCT r.role_id, 'ops:view'
FROM sys_role_permission r
WHERE r.permission_code = 'demand:ticket:view'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission p
                   WHERE p.role_id = r.role_id AND p.permission_code = 'ops:view');
