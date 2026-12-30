-- REQ-e28a2785：需求管理测试团队协作与 TestHub 集成 —— 测试的入口。
-- 1. 登记测试相关的权限码：菜单「用例库」挂在「需求管理」目录下，操作权限都挂在它下面。
-- 2. 新增内置角色 TESTER（测试人员），并授给查看需求、推进阶段、发起员工运行和全部测试操作权限。
-- 3. 已有角色里能看需求清单的，补上测试页签的只读权限（看用例、看轮次）。
-- 全部语句都是带条件的定值写入，可重复执行；不新增表，不触碰业务数据。

INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, `parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)
SELECT * FROM (
  SELECT 'test:case:view' AS `permission_code`, '用例库' AS `permission_name`, 'MENU' AS `permission_type`, 'intake:view' AS `parent_code`, '/demands/cases' AS `route_path`, 57 AS `sort_order`, 1 AS `enabled`, '用例库页面；也是看需求「测试」页签里用例与轮次的前提' AS `remark` UNION ALL
  SELECT 'test:case:edit', '维护用例', 'BUTTON', 'test:case:view', NULL, 61, 1, '新建、修改、废弃用例，导入导出，挂需求' UNION ALL
  SELECT 'test:case:review', '用例评审', 'BUTTON', 'test:case:view', NULL, 62, 1, '发起评审、给结论、结束评审' UNION ALL
  SELECT 'test:module:manage', '维护模块树', 'BUTTON', 'test:case:view', NULL, 63, 1, '模块树的新建、改名、移动、停用，从研发任务导入模块' UNION ALL
  SELECT 'test:point:edit', '维护测试点', 'BUTTON', 'test:case:view', NULL, 64, 1, '测试点的增改与确认，发起 AI 生成' UNION ALL
  SELECT 'test:round:view', '查看测试轮次', 'BUTTON', 'test:case:view', NULL, 65, 1, '看轮次详情与测试报告' UNION ALL
  SELECT 'test:round:operate', '执行测试轮次', 'BUTTON', 'test:case:view', NULL, 66, 1, '建轮次、加用例、指派、记结果、传截图、提缺陷' UNION ALL
  SELECT 'test:round:close', '关闭测试轮次', 'BUTTON', 'test:case:view', NULL, 67, 1, '结束一轮并生成报告；关闭后结果不能再改' UNION ALL
  SELECT 'test:auto-execute', '自动执行', 'BUTTON', 'test:case:view', NULL, 68, 1, '打开轮次的自动执行开关并交给数字员工执行'
) AS p
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_permission` existing WHERE existing.`permission_code` = p.`permission_code`
);

INSERT INTO `sys_role` (`role_code`, `role_name`, `role_type`, `enabled`, `built_in`, `remark`)
SELECT * FROM (
  SELECT 'TESTER' AS `role_code`, '测试人员' AS `role_name`, 'BUILT_IN' AS `role_type`, 1 AS `enabled`, 1 AS `built_in`,
         '测试团队用：看需求、按阶段处理测试事项、维护用例库与测试轮次；不自动分配给任何人' AS `remark`
) AS r
WHERE NOT EXISTS (SELECT 1 FROM `sys_role` existing WHERE existing.`role_code` = r.`role_code`);

-- 超级管理员与系统管理员拿到全部测试权限。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('test:case:view', 'test:case:edit', 'test:case:review', 'test:module:manage', 'test:point:edit',
                             'test:round:view', 'test:round:operate', 'test:round:close', 'test:auto-execute')
WHERE r.`role_code` IN ('SUPER_ADMIN', 'SYSTEM_ADMIN')
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 测试人员角色：需求管理目录、需求清单、推进阶段（测试负责人要点「测试通过」）、数字员工查看与派任务（发起员工运行要它）、
-- 工单中心（测试缺陷会进工单中心），以及全部测试操作权限。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT r.`id`, p.`permission_code`
FROM `sys_role` r
JOIN `sys_permission` p
  ON p.`permission_code` IN ('intake:view', 'intake:record:view', 'intake:stage:operate', 'agent:view', 'agent:task:operate', 'demand:ticket:view',
                             'test:case:view', 'test:case:edit', 'test:case:review', 'test:module:manage', 'test:point:edit',
                             'test:round:view', 'test:round:operate', 'test:round:close', 'test:auto-execute')
WHERE r.`role_code` = 'TESTER'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = r.`id` AND rp.`permission_code` = p.`permission_code`
  );

-- 回填：能看需求清单的角色也能看需求「测试」页签里的用例和轮次（只读）。
INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)
SELECT DISTINCT rp_src.`role_id`, p.`permission_code`
FROM `sys_role_permission` rp_src
JOIN `sys_permission` p
  ON p.`permission_code` IN ('intake:view', 'test:case:view', 'test:round:view')
WHERE rp_src.`permission_code` = 'intake:record:view'
  AND NOT EXISTS (
    SELECT 1 FROM `sys_role_permission` rp
    WHERE rp.`role_id` = rp_src.`role_id` AND rp.`permission_code` = p.`permission_code`
  );
