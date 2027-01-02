-- REQ-8537152e v1.18。先扩表再升级服务。旧策略默认 60 分钟，不改处置时限及历史站内信。
ALTER TABLE ops_patrol_notify_policy
    ADD COLUMN overdue_reminder_minutes INT NULL COMMENT 'P0 超时提醒间隔（分钟），为空取 60';

-- 普通巡检使用原通报状态唯一键。关联具体工单以区分同签名的后继单，提醒不覆盖首报或升级时间。
ALTER TABLE ops_patrol_alert_state
    ADD COLUMN ticket_id BIGINT NULL,
    ADD COLUMN last_reminded_at DATETIME(6) NULL;

CREATE INDEX idx_patrol_open_alert ON ops_patrol_alert_state (severity, resolved_at, id);
