-- 清理重复的「测试人员」角色（2026-12-26）：测试协作上线时新建了内置角色 TESTER（同名「测试人员」），
-- 与早期手工创建的自定义角色 TEST 重名，角色管理页因此出现两个「测试人员」。
-- 旧 TEST 没有任何代码或迁移引用，按运维查看员的先例处理：在用人员改挂 TESTER
-- （已在 TESTER 里的人不重复插入），再删除旧角色的人员关联、授权与角色本身。
-- 幂等：重复执行时 TEST 已删，各语句都不再命中。

-- 旧测试人员的在用人员改挂新的内置测试人员
INSERT INTO `sys_user_role` (`user_id`, `role_id`)
SELECT ur.`user_id`, tester.`id`
FROM `sys_user_role` ur
JOIN `sys_role` r ON r.`id` = ur.`role_id` AND r.`role_code` = 'TEST'
JOIN `sys_role` tester ON tester.`role_code` = 'TESTER'
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_user_role` x WHERE x.`user_id` = ur.`user_id` AND x.`role_id` = tester.`id`
);

DELETE FROM `sys_user_role`
WHERE `role_id` IN (SELECT `id` FROM `sys_role` WHERE `role_code` = 'TEST');

DELETE FROM `sys_role_permission`
WHERE `role_id` IN (SELECT `id` FROM `sys_role` WHERE `role_code` = 'TEST');

DELETE FROM `sys_role` WHERE `role_code` = 'TEST';
