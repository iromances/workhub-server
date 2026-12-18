-- REQ-7d8d38e3 权限管理升级：权限点增加目录（DIR）类型与 visible、built_in 两列，把存量菜单树对齐到实际侧边栏并补齐授权。
-- 结构变更随 Flyway 执行一次；其余语句都是带条件的定值写入，可重复执行。不新增表，不触碰业务数据。

ALTER TABLE `sys_permission`
  ADD COLUMN `visible` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否进侧边栏，仅菜单使用；0 表示可按路由访问但不显示' AFTER `api_pattern`;
ALTER TABLE `sys_permission`
  ADD COLUMN `built_in` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '迁移脚本写入的为 1，页面新建的为 0；内置项不能删除、不能改编码' AFTER `visible`;

-- 三个分组节点由菜单改为目录：目录没有路由，是否出现在侧边栏由它有没有可见子菜单决定。
UPDATE `sys_permission`
SET `permission_type` = 'DIR',
    `route_path` = NULL
WHERE `permission_code` IN ('project:view', 'ops:view', 'system:view');

-- 新增目录「需求管理」与菜单「需求看板」：需求清单、需求看板、工单中心从此各自授权。
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'intake:view' AS `permission_code`, '需求管理' AS `permission_name`, 'DIR' AS `permission_type`, NULL AS `parent_code`, NULL AS `route_path`, 20 AS `sort_order`, 1 AS `enabled`, '目录：需求清单、需求看板、工单中心' AS `remark`
  UNION ALL
  SELECT 'intake:board:view', '需求看板', 'MENU', 'intake:view', '/demands/board', 30, 1, '需求看板页面，与需求清单分别授权'
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 需求清单、工单中心挂到「需求管理」目录下，路由与名称对齐前端路由表（菜单不再挂在菜单下）。
UPDATE `sys_permission`
SET `parent_code` = 'intake:view',
    `permission_name` = '需求清单',
    `route_path` = '/demands/list'
WHERE `permission_code` = 'intake:record:view';
UPDATE `sys_permission`
SET `parent_code` = 'intake:view'
WHERE `permission_code` = 'demand:ticket:view';

-- 预留的权限点启用为「权限管理」菜单，它的维护按钮挂到该菜单下；角色管理等 6 个菜单顺延让出位置。
UPDATE `sys_permission`
SET `permission_type` = 'MENU',
    `permission_name` = '权限管理',
    `parent_code` = 'system:view',
    `route_path` = '/system/permissions',
    `sort_order` = 54
WHERE `permission_code` = 'system:permission:view';
UPDATE `sys_permission`
SET `permission_name` = '维护菜单与按钮',
    `parent_code` = 'system:permission:view'
WHERE `permission_code` = 'system:permission:manage';
UPDATE `sys_permission`
SET `sort_order` = CASE `permission_code`
  WHEN 'system:role:view' THEN 55
  WHEN 'system:audit:view' THEN 56
  WHEN 'system:integration:view' THEN 57
  WHEN 'ops:job:view' THEN 58
  WHEN 'ops:mcp-resource:view' THEN 59
  WHEN 'ops:function-call:view' THEN 60
END
WHERE `permission_code` IN ('system:role:view', 'system:audit:view', 'system:integration:view',
  'ops:job:view', 'ops:mcp-resource:view', 'ops:function-call:view');

-- 运维下三个菜单的顺序与改造前的侧边栏一致（库里业务监测排在系统预警之后）。
UPDATE `sys_permission`
SET `sort_order` = CASE `permission_code`
  WHEN 'ops:monitor:view' THEN 31
  WHEN 'ops:accounting:view' THEN 32
  WHEN 'ops:system-alert:view' THEN 33
END
WHERE `permission_code` IN ('ops:monitor:view', 'ops:accounting:view', 'ops:system-alert:view');

-- 名称与前端侧边栏的文字保持一致；工作项有路由但不进侧边栏。
UPDATE `sys_permission` SET `permission_name` = '数字员工' WHERE `permission_code` = 'agent:view';
UPDATE `sys_permission` SET `permission_name` = 'Job 管理' WHERE `permission_code` = 'ops:job:view';
UPDATE `sys_permission` SET `permission_name` = 'Function Call' WHERE `permission_code` = 'ops:function-call:view';
UPDATE `sys_permission` SET `visible` = 0 WHERE `permission_code` = 'work-item:view';

-- 超级管理员固定拥有全部权限：新增的两个节点先授予超管。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('intake:view', 'intake:board:view')
WHERE r.`role_code` = 'SUPER_ADMIN'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 授权补齐，保证迁移后各角色能看到的菜单、能配置的权限与迁移前一致：
-- 看板与清单原来共用一个权限码；能配置角色权限的角色原来就能看到权限树。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp.`role_id`, mapping.`permission_code`
FROM `sys_role_permission` rp
JOIN (
  SELECT 'intake:record:view' AS `source_permission_code`, 'intake:view' AS `permission_code` UNION ALL
  SELECT 'intake:record:view', 'intake:board:view' UNION ALL
  SELECT 'demand:ticket:view', 'intake:view' UNION ALL
  SELECT 'system:role:assign-permission', 'system:permission:view' UNION ALL
  SELECT 'system:role:manage', 'system:permission:view'
) AS mapping ON mapping.`source_permission_code` = rp.`permission_code`
JOIN `sys_permission` p
  ON p.`permission_code` = mapping.`permission_code`
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_role_permission` existing
  WHERE existing.`role_id` = rp.`role_id`
    AND existing.`permission_code` = mapping.`permission_code`
);
