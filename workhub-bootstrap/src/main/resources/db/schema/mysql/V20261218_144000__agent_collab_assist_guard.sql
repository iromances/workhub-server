-- 冻结跨团队申请时的授权版本。旧申请没有可核验版本，须拒绝后重新申请。
ALTER TABLE pm_collab_assist
    ADD COLUMN source_revision BIGINT NULL,
    ADD COLUMN target_revision BIGINT NULL,
    ADD COLUMN policy_version BIGINT NULL;
