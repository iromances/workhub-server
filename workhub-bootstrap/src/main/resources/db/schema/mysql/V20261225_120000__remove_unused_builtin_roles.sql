-- 清理不再使用的内置角色（2026-12-25）：需求处理人、支付配置管理员、普通用户、需求提出人、运维查看员。
-- 这五个角色都是 V2 预置的空壳或低用量角色，服务层的角色删除接口不收内置角色，因此用迁移清理。
-- 运维查看员（OPS_VIEWER）的在用人员改挂到运维管理员（OPS_ADMIN）；普通用户（NORMAL_USER）此前是企微
-- 通讯录同步的默认建号角色，同日起同步不再授默认角色，其关联人员只解除授权，不改挂。
-- 幂等：重复执行时角色已删，各语句都不再命中。

-- 运维查看员的在用人员改挂运维管理员；已经在运维管理员里的人不重复插入
INSERT INTO `sys_user_role` (`user_id`, `role_id`)
SELECT ur.`user_id`, admin.`id`
FROM `sys_user_role` ur
JOIN `sys_role` r ON r.`id` = ur.`role_id` AND r.`role_code` = 'OPS_VIEWER'
JOIN `sys_role` admin ON admin.`role_code` = 'OPS_ADMIN'
WHERE NOT EXISTS (
  SELECT 1 FROM `sys_user_role` x WHERE x.`user_id` = ur.`user_id` AND x.`role_id` = admin.`id`
);

DELETE FROM `sys_user_role`
WHERE `role_id` IN (SELECT `id` FROM `sys_role`
                    WHERE `role_code` IN ('DEMAND_HANDLER', 'PAYMENT_ADMIN', 'NORMAL_USER', 'REQUESTER', 'OPS_VIEWER'));

DELETE FROM `sys_role_permission`
WHERE `role_id` IN (SELECT `id` FROM `sys_role`
                    WHERE `role_code` IN ('DEMAND_HANDLER', 'PAYMENT_ADMIN', 'NORMAL_USER', 'REQUESTER', 'OPS_VIEWER'));

DELETE FROM `sys_role`
WHERE `role_code` IN ('DEMAND_HANDLER', 'PAYMENT_ADMIN', 'NORMAL_USER', 'REQUESTER', 'OPS_VIEWER');
