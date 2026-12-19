-- REQ-8537152e v1.4 巡检团队菜单：值班与责任表、通报策略、信号事件、信号配置从「系统预警」的页签移到「Agent团队」目录下，各自成为独立菜单。
-- 不改表结构，不新增表，不触碰业务数据；全部语句都是带条件的定值写入，可重复执行。
-- 目录 agent-team:view 由 V20261219_200000 建立。这四个页面的查询接口仍可用 ops:system-alert:view 访问，新增、修改、删除的按钮权限不变。

-- 新增菜单「值班与责任表」
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:oncall:view' AS `permission_code`, '值班与责任表' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/oncall' AS `route_path`, 13 AS `sort_order`, 1 AS `enabled`, '巡检团队：值班与责任表' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 新增菜单「通报策略」
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:notify-policy:view' AS `permission_code`, '通报策略' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/notify-policy' AS `route_path`, 14 AS `sort_order`, 1 AS `enabled`, '巡检团队：通报策略' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 新增菜单「信号事件」（含批次、任务、对账、应检清单、指纹字典与归并特例）
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:signal-incident:view' AS `permission_code`, '信号事件' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/signal-incidents' AS `route_path`, 15 AS `sort_order`, 1 AS `enabled`, '巡检团队：信号事件' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 新增菜单「信号配置」（含信号源）
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:signal-config:view' AS `permission_code`, '信号配置' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/signal-config' AS `route_path`, 16 AS `sort_order`, 1 AS `enabled`, '巡检团队：信号配置' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 超级管理员固定拥有全部权限：新增的四个菜单先授予超管。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('agent:oncall:view', 'agent:notify-policy:view', 'agent:signal-incident:view', 'agent:signal-config:view')
WHERE r.`role_code` = 'SUPER_ADMIN'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 授权补齐，保证迁移后各角色能进的页面不减少：这四项原是「系统预警」的页签，
-- 现在拥有系统预警查看权限的角色默认获得这四个菜单。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp.`role_id`, mapping.`permission_code`
FROM `sys_role_permission` rp
JOIN (
  SELECT 'ops:system-alert:view' AS `source_permission_code`, 'agent:oncall:view' AS `permission_code` UNION ALL
  SELECT 'ops:system-alert:view', 'agent:notify-policy:view' UNION ALL
  SELECT 'ops:system-alert:view', 'agent:signal-incident:view' UNION ALL
  SELECT 'ops:system-alert:view', 'agent:signal-config:view'
) AS mapping ON mapping.`source_permission_code` = rp.`permission_code`
JOIN `sys_permission` p
  ON p.`permission_code` = mapping.`permission_code`
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_role_permission` existing
  WHERE existing.`role_id` = rp.`role_id`
    AND existing.`permission_code` = mapping.`permission_code`
);
