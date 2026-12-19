-- REQ-16c4487d Agent团队菜单：新增目录「Agent团队」，数字员工挂到目录下，新增菜单「组织关系」。
-- 不改表结构，不新增表，不触碰业务数据；全部语句都是带条件的定值写入，可重复执行。

-- 新增目录「Agent团队」：占数字员工原来的位置。目录没有路由，是否出现在侧边栏由它有没有可见子菜单决定。
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent-team:view' AS `permission_code`, 'Agent团队' AS `permission_name`, 'DIR' AS `permission_type`, NULL AS `parent_code`, NULL AS `route_path`, 15 AS `sort_order`, 1 AS `enabled`, '目录：数字员工、组织关系' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 新增菜单「组织关系」：从数字员工配置页移出来的独立页面，与数字员工分别授权。
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:org:view' AS `permission_code`, '组织关系' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/organization' AS `route_path`, 12 AS `sort_order`, 1 AS `enabled`, '数字员工的上下级关系与近期组织任务，与数字员工分别授权' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 数字员工挂到「Agent团队」目录下，排在组织关系前面；它下面的按钮不变。
UPDATE `sys_permission`
SET `parent_code` = 'agent-team:view',
    `sort_order` = 11
WHERE `permission_code` = 'agent:view';

-- 超级管理员固定拥有全部权限：新增的两个节点先授予超管。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('agent-team:view', 'agent:org:view')
WHERE r.`role_code` = 'SUPER_ADMIN'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 授权补齐，保证迁移后各角色能看到的菜单不减少：能看到数字员工的角色继续看得到目录，
-- 并默认获得「组织关系」菜单——改造前他们能在员工配置页里维护组织关系。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp.`role_id`, mapping.`permission_code`
FROM `sys_role_permission` rp
JOIN (
  SELECT 'agent:view' AS `source_permission_code`, 'agent-team:view' AS `permission_code` UNION ALL
  SELECT 'agent:view', 'agent:org:view'
) AS mapping ON mapping.`source_permission_code` = rp.`permission_code`
JOIN `sys_permission` p
  ON p.`permission_code` = mapping.`permission_code`
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_role_permission` existing
  WHERE existing.`role_id` = rp.`role_id`
    AND existing.`permission_code` = mapping.`permission_code`
);
