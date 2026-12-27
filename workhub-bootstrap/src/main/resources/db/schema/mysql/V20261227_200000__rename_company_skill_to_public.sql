-- 技能中心「公司技能」改叫「公开技能」：只改三个技能权限点的备注，权限编码、名称和行为不变。
UPDATE sys_permission
SET remark = CASE permission_code
    WHEN 'skill:view' THEN '公开技能和我的私人技能；AI 场景和数字员工引用技能'
    WHEN 'skill:edit' THEN '新建、修改自己的技能，发布为公开技能，复制'
    WHEN 'skill:manage' THEN '修改和停用别人的公开技能，回退版本，维护 AI 场景和数字员工的技能引用'
    ELSE remark
END
WHERE permission_code IN ('skill:view', 'skill:edit', 'skill:manage');
