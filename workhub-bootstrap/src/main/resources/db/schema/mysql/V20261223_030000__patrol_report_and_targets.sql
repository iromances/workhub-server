-- 新旧报告并存，历史报告的正文、版本与哈希不变。已有解决时限沿用永久修复含义。
ALTER TABLE pm_agent_report_finding
    ADD COLUMN risk_json LONGTEXT NULL;

ALTER TABLE ops_patrol_notify_policy
    ADD COLUMN target_type VARCHAR(16) NULL,
    ADD COLUMN progress_minutes INT NULL,
    ADD COLUMN calendar_version VARCHAR(32) NULL,
    ADD COLUMN policy_version BIGINT NOT NULL DEFAULT 1;
