-- REQ-8537152e v1.17。先扩表再升级读端。空范围按来源键隔离，业务签名区分大小写。
ALTER TABLE pm_iteration_ticket
    ADD COLUMN assessment_id BIGINT NULL;

CREATE INDEX idx_ticket_assessment ON pm_iteration_ticket (assessment_id, id);

-- 工单流转后记录当时等级与交付状态。切换前没有历史等级的老单只记录切换时点，不逆推旧日。
ALTER TABLE pm_iteration_ticket_log
    ADD COLUMN severity_snapshot VARCHAR(16) NULL,
    ADD COLUMN status_snapshot VARCHAR(32) NULL;

INSERT INTO pm_iteration_ticket_log
    (ticket_id, action_type, operator_user_name, severity_snapshot, status_snapshot, created_at)
SELECT id, 'PATROL_BASELINE', 'system', severity, status, UTC_TIMESTAMP()
  FROM pm_iteration_ticket
 WHERE status <> 'CLOSED';

CREATE TABLE ops_patrol_assessment (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    business_line_code VARCHAR(32) NOT NULL,
    environment_code VARCHAR(64) NOT NULL,
    signature VARCHAR(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    active_key BIGINT NOT NULL DEFAULT 0,
    round_no INT NOT NULL,
    previous_id BIGINT NULL,
    restricted_key VARCHAR(80) NULL,
    ticket_id BIGINT NULL,
    incident_id BIGINT NULL,
    title VARCHAR(255) NOT NULL,
    nature VARCHAR(24) NULL,
    verification_status VARCHAR(24) NOT NULL,
    needs_verification TINYINT NOT NULL DEFAULT 1,
    calendar_missing TINYINT NOT NULL DEFAULT 0,
    response_overdue TINYINT NOT NULL DEFAULT 0,
    action_overdue TINYINT NOT NULL DEFAULT 0,
    remediation_overdue TINYINT NOT NULL DEFAULT 0,
    initial_severity VARCHAR(16) NULL,
    current_severity VARCHAR(16) NULL,
    peak_severity VARCHAR(16) NULL,
    alert_severity VARCHAR(16) NULL,
    handling_status VARCHAR(32) NOT NULL,
    owner_name VARCHAR(64) NULL,
    detected_at DATETIME(6) NOT NULL,
    next_evaluate_at DATETIME(6) NULL,
    next_due_at DATETIME(6) NULL,
    respond_due_at DATETIME(6) NULL,
    start_due_at DATETIME(6) NULL,
    started_at DATETIME(6) NULL,
    acknowledged_at DATETIME(6) NULL,
    version BIGINT NOT NULL,
    state_json LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_patrol_active (business_line_code, environment_code, signature, active_key),
    UNIQUE KEY uk_patrol_restricted (restricted_key),
    KEY idx_patrol_due (active_key, next_due_at, id),
    KEY idx_patrol_scan (next_due_at, id),
    KEY idx_patrol_queue (business_line_code, environment_code, active_key, handling_status, next_due_at, id),
    KEY idx_patrol_owner (owner_name, active_key, next_due_at, id),
    KEY idx_patrol_ticket (ticket_id, id),
    KEY idx_patrol_incident (incident_id, id)
);

-- state_json 为本次提交后的脱敏状态。before_json 保留操作前一版，初次创建为空。客户请求返回首次保存的结果。
CREATE TABLE ops_patrol_assessment_event (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    source_key VARCHAR(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    assessment_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    action VARCHAR(40) NOT NULL,
    actor VARCHAR(100) NOT NULL,
    request_id VARCHAR(100) NULL,
    request_hash CHAR(64) NULL,
    reason VARCHAR(1000) NULL,
    rule_version VARCHAR(32) NOT NULL,
    policy_version VARCHAR(64) NOT NULL,
    run_id VARCHAR(36) NULL,
    finding_key VARCHAR(128) NULL,
    incident_id BIGINT NULL,
    ticket_id BIGINT NULL,
    current_severity VARCHAR(16) NULL,
    handling_status VARCHAR(32) NOT NULL,
    before_json LONGTEXT NULL,
    state_json LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_patrol_event_source (source_key),
    UNIQUE KEY uk_patrol_event_version (assessment_id, version),
    KEY idx_patrol_event_report (run_id, finding_key, id),
    KEY idx_patrol_event_day (ticket_id, created_at, id)
);

CREATE TABLE ops_patrol_delivery (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    event_id BIGINT NOT NULL,
    assessment_id BIGINT NOT NULL,
    channel VARCHAR(16) NOT NULL,
    target VARCHAR(100) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    severity VARCHAR(16) NULL,
    status VARCHAR(16) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NULL,
    lease_token VARCHAR(40) NULL,
    lease_until DATETIME(6) NULL,
    receipt VARCHAR(255) NULL,
    sent_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_patrol_delivery (event_id, channel, target),
    KEY idx_patrol_delivery_ready (status, next_attempt_at, id),
    KEY idx_patrol_delivery_lease (status, lease_until, id),
    KEY idx_patrol_delivery_history (assessment_id, channel, target, status, sent_at)
);

CREATE TABLE ops_ticket_recheck_attempt (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    assessment_id BIGINT NOT NULL,
    ticket_id BIGINT NULL,
    trigger_point VARCHAR(32) NOT NULL,
    fix_version VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    attempt_no INT NOT NULL,
    target_env VARCHAR(64) NOT NULL,
    run_id VARCHAR(36) NULL,
    requested_by VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL,
    evidence_refs LONGTEXT NULL,
    result_summary VARCHAR(1000) NULL,
    created_at DATETIME(6) NOT NULL,
    completed_at DATETIME(6) NULL,
    UNIQUE KEY uk_recheck_attempt (assessment_id, trigger_point, fix_version, attempt_no),
    UNIQUE KEY uk_recheck_attempt_run (run_id),
    KEY idx_recheck_attempt_ticket (ticket_id, id),
    KEY idx_recheck_attempt_status (status, created_at, id)
);

-- 仅为接管后新提交的报告记录受理任务，避免启用时自动重放存量报告。
CREATE TABLE ops_patrol_report_intake (
    run_id VARCHAR(36) NOT NULL PRIMARY KEY,
    status VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_patrol_intake_scan (status, next_attempt_at, run_id)
);
