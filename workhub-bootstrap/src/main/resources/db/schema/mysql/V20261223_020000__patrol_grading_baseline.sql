-- REQ-8537152e v1.17 A 批。旧单保留 NULL，读取时按建单时间估算，不伪造初始或历史峰值。
ALTER TABLE pm_iteration_ticket
    ADD COLUMN first_seen_at DATETIME NULL COMMENT '首次发现时间（UTC）',
    ADD COLUMN first_seen_source VARCHAR(16) NULL COMMENT 'SIGNAL、REPORT 或 CREATED_AT',
    ADD COLUMN initial_severity VARCHAR(16) NULL COMMENT '首次定级，旧单未知',
    ADD COLUMN peak_severity VARCHAR(16) NULL COMMENT '已记录的最高级别';
CREATE INDEX idx_iteration_ticket_scope_sig ON pm_iteration_ticket (business_line_code, environment_code, signature, id);
CREATE INDEX idx_monitor_transition_scope_object ON ops_monitor_status_transition (business_line_code, environment_code, monitor_type, object_key, id);
