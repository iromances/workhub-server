-- REQ-fb02c8d5。生命周期时间统一保存 UTC，旧事件没有停止证据时保留空值。
ALTER TABLE ops_signal_incident ADD COLUMN activity VARCHAR(16) NOT NULL DEFAULT 'NORMAL';
ALTER TABLE ops_signal_incident ADD COLUMN spike_count INT NOT NULL DEFAULT 0;
ALTER TABLE ops_signal_incident ADD COLUMN spiked_at DATETIME(6) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN below_since DATETIME(6) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN fell_at DATETIME(6) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN recurrence_count INT NOT NULL DEFAULT 0;
ALTER TABLE ops_signal_incident ADD COLUMN stopped_at DATETIME(6) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN stop_reason VARCHAR(1000) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN stopped_by VARCHAR(128) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN last_observed_at DATETIME(6) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN recovered_through DATETIME(6) NULL;
ALTER TABLE ops_signal_incident ADD COLUMN normal_count INT NOT NULL DEFAULT 0;
CREATE INDEX idx_alert_incident_row ON ops_system_alert_event(incident_id, id);
CREATE INDEX idx_signal_activity ON ops_signal_incident(status, activity);
CREATE INDEX idx_signal_ticket_status ON ops_signal_incident(related_ticket_id, status);
CREATE INDEX idx_signal_watch ON ops_signal_incident(source_code, status, environment_code, business_line_code);
-- 历史轮次保留原关系，旧的已停止事件不再重派。
UPDATE ops_signal_incident SET pending_dispatch = 0, pending_since = NULL, current_batch_id = NULL, next_dispatch_at = NULL WHERE status = 'STOPPED';

-- 同状态的第二个独立样本保存在翻转行上，采集水位与历史翻转次数保持不变。
ALTER TABLE ops_monitor_status_transition MODIFY COLUMN occurred_at DATETIME(6) NOT NULL;
ALTER TABLE ops_monitor_status_transition ADD COLUMN confirmed_at DATETIME(6) NULL;
ALTER TABLE ops_monitor_status_transition ADD COLUMN confirmation_processed_at DATETIME(6) NULL;
CREATE INDEX idx_status_confirmation ON ops_monitor_status_transition(confirmation_processed_at, confirmed_at);
CREATE INDEX idx_status_object ON ops_monitor_status_transition(business_line_code, environment_code, monitor_type, object_key, id);

-- 通道事件按环境聚合，单个目标从任务列表消失不代表其已经恢复。
ALTER TABLE ops_signal_incident ADD COLUMN last_normal_at DATETIME(6) NULL;
CREATE TABLE ops_signal_failed_monitor (
    environment_code VARCHAR(64) NOT NULL,
    monitor_id BIGINT NOT NULL,
    failed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (environment_code, monitor_id)
);

-- 尚未收到最终结果的日志保留主键，避免增量水位越过稍后回写的失败。
CREATE TABLE ops_signal_pending_execution (
    monitor_id BIGINT NOT NULL,
    database_name VARCHAR(128) NOT NULL,
    log_id BIGINT NOT NULL,
    checked_at DATETIME(6) NOT NULL,
    PRIMARY KEY (monitor_id, database_name, log_id)
);
CREATE INDEX idx_pending_execution_round ON ops_signal_pending_execution(monitor_id, database_name, checked_at, log_id);
