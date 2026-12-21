-- REQ-8537152e v1.16 巡检中心菜单：问题驾驶舱从工单中心页头的入口移到「Agent团队」目录下，成为独立菜单并改名「巡检中心」。
-- 不改表结构，不新增表，不触碰业务数据；全部语句都是带条件的定值写入，可重复执行。
-- 目录 agent-team:view 由 V20261219_200000 建立。驾驶舱的两个查询接口仍可用 demand:ticket:view 访问。

-- 新增菜单「巡检中心」（原问题驾驶舱：三个级别的当前问题数、超时提示与历史趋势，点卡片下钻到工单中心）
INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'agent:patrol-center:view' AS `permission_code`, '巡检中心' AS `permission_name`, 'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/patrol-center' AS `route_path`, 17 AS `sort_order`, 1 AS `enabled`, '巡检团队：巡检中心' AS `remark`
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

-- 超级管理员固定拥有全部权限：新增的菜单先授予超管。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` = 'agent:patrol-center:view'
WHERE r.`role_code` = 'SUPER_ADMIN'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 授权补齐，保证迁移后各角色能进的页面不减少：驾驶舱原是工单中心页头的入口，
-- 现在拥有工单中心查看权限的角色默认获得「巡检中心」菜单。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp.`role_id`, mapping.`permission_code`
FROM `sys_role_permission` rp
JOIN (
  SELECT 'demand:ticket:view' AS `source_permission_code`, 'agent:patrol-center:view' AS `permission_code`
) AS mapping ON mapping.`source_permission_code` = rp.`permission_code`
JOIN `sys_permission` p
  ON p.`permission_code` = mapping.`permission_code`
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_role_permission` existing
  WHERE existing.`role_id` = rp.`role_id`
    AND existing.`permission_code` = mapping.`permission_code`
);
