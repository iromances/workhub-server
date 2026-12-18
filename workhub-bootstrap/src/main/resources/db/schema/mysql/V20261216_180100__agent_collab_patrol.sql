-- REQ-2307ca22 M1。UTC 微秒，业务标识区分大小写。没有默认授权、数据回填或任务开关。
CREATE TABLE pm_collab_team (
    id VARCHAR(36) PRIMARY KEY, name VARCHAR(120) NOT NULL, kind VARCHAR(24) NOT NULL,
    leader_agent_id VARCHAR(64) NOT NULL, takeover_user VARCHAR(100) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE, auto_review BOOLEAN NOT NULL DEFAULT FALSE,
    parent_id VARCHAR(36), valid_until DATETIME(6) NOT NULL, version BIGINT NOT NULL,
    created_by VARCHAR(100) NOT NULL, updated_at DATETIME(6) NOT NULL,
    UNIQUE (name), INDEX idx_collab_parent (parent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_membership (
    team_id VARCHAR(36) NOT NULL, subject_type VARCHAR(10) NOT NULL, subject_id VARCHAR(100) NOT NULL,
    member_role VARCHAR(24) NOT NULL, revision BIGINT NOT NULL, revoked_at DATETIME(6),
    PRIMARY KEY (team_id, revision, subject_type, subject_id),
    INDEX idx_collab_principal (subject_type, subject_id, revoked_at, team_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_grant_scope (
    team_id VARCHAR(36) NOT NULL, revision BIGINT NOT NULL, subject_type VARCHAR(10) NOT NULL,
    subject_id VARCHAR(100) NOT NULL, line_code VARCHAR(32) NOT NULL, env_code VARCHAR(64) NOT NULL,
    action_code VARCHAR(24) NOT NULL, valid_until DATETIME(6) NOT NULL, revoked_at DATETIME(6),
    PRIMARY KEY (team_id, revision, subject_type, subject_id, line_code, env_code, action_code),
    INDEX idx_collab_acl (subject_type, subject_id, action_code, revoked_at, team_id, line_code, env_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_plan (
    id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, agent_id VARCHAR(64) NOT NULL,
    active_agent VARCHAR(64) UNIQUE, line_code VARCHAR(32) NOT NULL, env_code VARCHAR(64) NOT NULL,
    checks_json TEXT NOT NULL, zone_id VARCHAR(64) NOT NULL, cron_expr VARCHAR(120) NOT NULL,
    deadline_minutes INT NOT NULL, initial_from DATETIME(6) NOT NULL, next_trigger DATETIME(6) NOT NULL,
    schedule_version BIGINT NOT NULL, schedule_hash CHAR(64) NOT NULL, enabled BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL, created_by VARCHAR(100) NOT NULL, updated_at DATETIME(6) NOT NULL,
    INDEX idx_collab_plan (team_id, agent_id, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_plan_revision (
    plan_id VARCHAR(36) NOT NULL, version BIGINT NOT NULL, snapshot LONGTEXT NOT NULL,
    created_by VARCHAR(100) NOT NULL, created_at DATETIME(6) NOT NULL, PRIMARY KEY (plan_id, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_due (
    id VARCHAR(36) PRIMARY KEY, plan_id VARCHAR(36) NOT NULL, revision BIGINT NOT NULL,
    line_code VARCHAR(32) NOT NULL, env_code VARCHAR(64) NOT NULL, trigger_at DATETIME(6) NOT NULL,
    window_from DATETIME(6) NOT NULL, state VARCHAR(24) NOT NULL, merged_into VARCHAR(36),
    created_at DATETIME(6) NOT NULL, UNIQUE (plan_id, line_code, env_code, trigger_at, revision),
    INDEX idx_collab_due (plan_id, state, trigger_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_item (
    id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, parent_id VARCHAR(36), due_id VARCHAR(36) UNIQUE,
    kind VARCHAR(32) NOT NULL, line_code VARCHAR(32) NOT NULL, env_code VARCHAR(64) NOT NULL,
    window_from DATETIME(6) NOT NULL, window_to DATETIME(6) NOT NULL, checks_json TEXT NOT NULL,
    objective TEXT NOT NULL, priority VARCHAR(10) NOT NULL, assignee_agent_id VARCHAR(64) NOT NULL,
    reviewer_agent_id VARCHAR(64) NOT NULL, status VARCHAR(24) NOT NULL, review_state VARCHAR(24) NOT NULL,
    original_due_at DATETIME(6) NOT NULL, due_at DATETIME(6) NOT NULL, first_delivered_at DATETIME(6),
    attempt_id VARCHAR(36), active_artifact_id VARCHAR(36), taken_by VARCHAR(100), returns_count INT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL, created_by VARCHAR(100) NOT NULL, created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL, closed_at DATETIME(6), hold_evidence BOOLEAN NOT NULL DEFAULT FALSE,
    INDEX idx_collab_timeline (team_id, updated_at, id),
    INDEX idx_collab_due_at (status, due_at, id), INDEX idx_collab_owner (assignee_agent_id, status),
    INDEX idx_collab_original (team_id, original_due_at, line_code, env_code),
    INDEX idx_collab_review (reviewer_agent_id, review_state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_attempt (
    id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, sequence_no INT NOT NULL,
    purpose VARCHAR(24) NOT NULL, agent_id VARCHAR(64) NOT NULL, requested_by VARCHAR(100) NOT NULL,
    via_agent VARCHAR(64), status VARCHAR(24) NOT NULL, reason TEXT, due_at DATETIME(6) NOT NULL,
    artifact_id VARCHAR(36), started_at DATETIME(6), finished_at DATETIME(6), created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL, UNIQUE (item_id, sequence_no),
    INDEX idx_collab_attempt (status, updated_at), INDEX idx_collab_executor (agent_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_run_link (
    run_id VARCHAR(64) PRIMARY KEY, attempt_id VARCHAR(36) NOT NULL UNIQUE, item_id VARCHAR(36) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL, purpose VARCHAR(24) NOT NULL, created_at DATETIME(6) NOT NULL,
    INDEX idx_collab_conversation (conversation_id), INDEX idx_collab_run_item (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_artifact (
    id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, attempt_id VARCHAR(36) NOT NULL UNIQUE,
    version_no INT NOT NULL, previous_id VARCHAR(36), purpose VARCHAR(24) NOT NULL,
    author_agent_id VARCHAR(64) NOT NULL, source_ref VARCHAR(128) NOT NULL, content_hash CHAR(64) NOT NULL,
    snapshot LONGTEXT, gaps_json TEXT NOT NULL, state VARCHAR(24) NOT NULL,
    created_at DATETIME(6) NOT NULL, delivered_at DATETIME(6), purged_at DATETIME(6),
    UNIQUE (item_id, version_no), INDEX idx_collab_result (state, delivered_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_review (
    id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, artifact_id VARCHAR(36) NOT NULL UNIQUE,
    decision VARCHAR(24) NOT NULL, reason TEXT NOT NULL, missing_json TEXT NOT NULL,
    actor_ref VARCHAR(180) NOT NULL, created_at DATETIME(6) NOT NULL,
    INDEX idx_collab_review_time (item_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_decision_log (
    id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, artifact_id VARCHAR(36),
    decision VARCHAR(24) NOT NULL, reason TEXT NOT NULL, actor_ref VARCHAR(180) NOT NULL, created_at DATETIME(6) NOT NULL,
    INDEX idx_collab_decision (item_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_finding_link (
    id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, run_id VARCHAR(64) NOT NULL,
    finding_key VARCHAR(128) NOT NULL, origin_id VARCHAR(36), relation_type VARCHAR(20) NOT NULL,
    occurrence_hash CHAR(64) NOT NULL, signature_hash CHAR(64) NOT NULL, evidence_hash CHAR(64) NOT NULL,
    verified BOOLEAN NOT NULL, created_at DATETIME(6) NOT NULL,
    UNIQUE (run_id, finding_key), INDEX idx_collab_origin (item_id, signature_hash), INDEX idx_collab_fact (occurrence_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_effect (
    occurrence_hash CHAR(64) NOT NULL, channel VARCHAR(24) NOT NULL, threshold_code VARCHAR(20) NOT NULL,
    run_id VARCHAR(64) NOT NULL, finding_key VARCHAR(128) NOT NULL, state VARCHAR(24) NOT NULL,
    created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (occurrence_hash, channel, threshold_code), INDEX idx_collab_effect_run (run_id, channel)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_digest (
    id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, cutoff_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL, content_hash CHAR(64) NOT NULL, snapshot LONGTEXT NOT NULL, reason VARCHAR(1000) NOT NULL,
    created_by VARCHAR(100) NOT NULL, created_at DATETIME(6) NOT NULL,
    UNIQUE (team_id, cutoff_at, version), UNIQUE (team_id, cutoff_at, content_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_command (
    key_hash CHAR(64) PRIMARY KEY, principal_ref VARCHAR(180) NOT NULL, action_code VARCHAR(40) NOT NULL,
    target_id VARCHAR(100) NOT NULL, request_key VARCHAR(100) NOT NULL, content_hash CHAR(64) NOT NULL,
    result_json TEXT, created_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_audit (
    id VARCHAR(36) PRIMARY KEY, trace_id VARCHAR(36) NOT NULL, team_id VARCHAR(36), item_id VARCHAR(36),
    actor_ref VARCHAR(180) NOT NULL, action_code VARCHAR(48) NOT NULL, target_id VARCHAR(100) NOT NULL,
    version BIGINT NOT NULL, outcome VARCHAR(40) NOT NULL, created_at DATETIME(6) NOT NULL,
    INDEX idx_collab_trace (trace_id), INDEX idx_collab_audit_team (team_id, created_at, id),
    INDEX idx_collab_audit_item (item_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_outbox (
    id VARCHAR(36) PRIMARY KEY, event_type VARCHAR(36) NOT NULL, schema_version INT NOT NULL DEFAULT 1,
    aggregate_id VARCHAR(36) NOT NULL, aggregate_version BIGINT NOT NULL, team_id VARCHAR(36) NOT NULL,
    item_id VARCHAR(36), actor_ref VARCHAR(180) NOT NULL, trace_id VARCHAR(36) NOT NULL, payload TEXT NOT NULL,
    dedupe_key CHAR(64) NOT NULL UNIQUE, available_at DATETIME(6) NOT NULL, lease_id VARCHAR(36),
    attempts INT NOT NULL DEFAULT 0, delivered_at DATETIME(6), created_at DATETIME(6) NOT NULL,
    INDEX idx_collab_pending (delivered_at, available_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_receipt (
    consumer VARCHAR(48) NOT NULL, event_id VARCHAR(36) NOT NULL, processed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (consumer, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
