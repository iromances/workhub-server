-- REQ-79894896 数字员工 A2A 双向接入。UTC 微秒，业务标识区分大小写。没有默认凭据、默认授权或任务开关。
-- 入站：服务、结构化技能、调用凭据、任务与事件；出站：委派授权与委派。不回填既有数据，连接表只加两列。
CREATE TABLE pm_a2a_service (
    id VARCHAR(36) PRIMARY KEY, agent_id VARCHAR(64) NOT NULL, service_code VARCHAR(16) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE, operator_user VARCHAR(100) NOT NULL,
    line_code VARCHAR(32) NOT NULL, env_code VARCHAR(64) NOT NULL,
    allow_text BOOLEAN NOT NULL DEFAULT FALSE, allow_data BOOLEAN NOT NULL DEFAULT FALSE,
    allowed_tools_json TEXT NOT NULL, blocking_wait_seconds INT NOT NULL,
    version BIGINT NOT NULL, created_by VARCHAR(100) NOT NULL, updated_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL,
    UNIQUE (agent_id), UNIQUE (service_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_skill (
    id VARCHAR(36) PRIMARY KEY, service_id VARCHAR(36) NOT NULL, skill_id VARCHAR(64) NOT NULL,
    name VARCHAR(100) NOT NULL, description VARCHAR(1000) NOT NULL,
    input_schema TEXT NOT NULL, output_schema TEXT NOT NULL, max_input_bytes INT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE, version BIGINT NOT NULL,
    created_by VARCHAR(100) NOT NULL, updated_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL,
    UNIQUE (service_id, skill_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_credential (
    id VARCHAR(36) PRIMARY KEY, name VARCHAR(100) NOT NULL, token_prefix VARCHAR(32) NOT NULL,
    token_hash CHAR(64) NOT NULL, daily_quota INT NOT NULL, expires_at DATETIME(6) NOT NULL,
    revoked_at DATETIME(6), revoked_by VARCHAR(100), last_used_at DATETIME(6),
    created_by VARCHAR(100) NOT NULL, created_at DATETIME(6) NOT NULL,
    UNIQUE (token_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_credential_service (
    credential_id VARCHAR(36) NOT NULL, service_id VARCHAR(36) NOT NULL,
    granted_by VARCHAR(100) NOT NULL, granted_at DATETIME(6) NOT NULL,
    PRIMARY KEY (credential_id, service_id), INDEX idx_a2a_credential_service (service_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_task (
    id VARCHAR(36) PRIMARY KEY, service_id VARCHAR(36) NOT NULL, credential_id VARCHAR(36) NOT NULL,
    mode VARCHAR(8) NOT NULL, skill_id VARCHAR(64), message_id VARCHAR(100) NOT NULL, content_hash CHAR(64) NOT NULL,
    input_text MEDIUMTEXT, status VARCHAR(16) NOT NULL, conversation_id VARCHAR(36), run_id VARCHAR(36),
    retry_run_id VARCHAR(36), result MEDIUMTEXT, error_reason VARCHAR(32), error_text VARCHAR(1000),
    cancel_requested BOOLEAN NOT NULL DEFAULT FALSE, timed_out BOOLEAN NOT NULL DEFAULT FALSE,
    retries INT NOT NULL DEFAULT 0, accepted_at DATETIME(6) NOT NULL, started_at DATETIME(6),
    finished_at DATETIME(6), updated_at DATETIME(6) NOT NULL,
    UNIQUE (service_id, credential_id, message_id), UNIQUE (run_id),
    INDEX idx_a2a_task_retry (retry_run_id), INDEX idx_a2a_task_open (status, updated_at),
    INDEX idx_a2a_task_quota (credential_id, accepted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_slot (
    id VARCHAR(36) PRIMARY KEY, credential_id VARCHAR(36) NOT NULL, started_at DATETIME(6) NOT NULL,
    busy BOOLEAN NOT NULL, INDEX idx_a2a_slot (credential_id, started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_delegation_grant (
    id VARCHAR(36) PRIMARY KEY, peer_id VARCHAR(36) NOT NULL, agent_id VARCHAR(64) NOT NULL,
    allow_text BOOLEAN NOT NULL DEFAULT FALSE, allow_data BOOLEAN NOT NULL DEFAULT FALSE,
    skills_json TEXT NOT NULL, daily_limit INT NOT NULL, text_confirmed_by VARCHAR(100),
    text_confirmed_at DATETIME(6), valid_until DATETIME(6) NOT NULL, enabled BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL, created_by VARCHAR(100) NOT NULL, updated_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL,
    UNIQUE (peer_id, agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_delegation (
    id VARCHAR(36) PRIMARY KEY, peer_id VARCHAR(36) NOT NULL, grant_id VARCHAR(36) NOT NULL,
    agent_id VARCHAR(64) NOT NULL, source_run_id VARCHAR(36) NOT NULL,
    source_conversation_id VARCHAR(36) NOT NULL, requested_by VARCHAR(100) NOT NULL,
    message_id VARCHAR(36) NOT NULL, mode VARCHAR(8) NOT NULL, skill_id VARCHAR(64),
    input_text MEDIUMTEXT, content_hash CHAR(64) NOT NULL,
    remote_task_id VARCHAR(100), remote_context_id VARCHAR(100), remote_status VARCHAR(24),
    status VARCHAR(16) NOT NULL, result MEDIUMTEXT, error_text VARCHAR(1000),
    next_check_at DATETIME(6), failures INT NOT NULL DEFAULT 0,
    report_run_id VARCHAR(36), reported_at DATETIME(6),
    created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL, finished_at DATETIME(6),
    INDEX idx_a2a_delegation_next (status, next_check_at), INDEX idx_a2a_delegation_open (agent_id, status),
    INDEX idx_a2a_delegation_source (source_run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_a2a_event (
    id VARCHAR(36) PRIMARY KEY, target_type VARCHAR(12) NOT NULL, target_id VARCHAR(36) NOT NULL,
    event_type VARCHAR(24) NOT NULL, actor_ref VARCHAR(200) NOT NULL, detail VARCHAR(500) NOT NULL,
    created_at DATETIME(6) NOT NULL, INDEX idx_a2a_event_target (target_type, target_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
-- 既有连接默认不带结构化技能，也不允许数字员工委派；两列由管理员显式设置。
ALTER TABLE pm_collab_peer
  ADD COLUMN skills_json TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
  ADD COLUMN delegation_enabled BOOLEAN NOT NULL DEFAULT FALSE,
  ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
