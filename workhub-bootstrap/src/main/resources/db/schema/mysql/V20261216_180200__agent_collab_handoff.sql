CREATE TABLE pm_collab_inbox (
    id VARCHAR(36) PRIMARY KEY, recipient VARCHAR(180) NOT NULL, event_id VARCHAR(36) NOT NULL,
    item_id VARCHAR(36) NOT NULL, event_type VARCHAR(48) NOT NULL, version BIGINT NOT NULL,
    read_at DATETIME(6), handled_at DATETIME(6), created_at DATETIME(6) NOT NULL,
    UNIQUE(recipient,event_id), INDEX idx_inbox_time(recipient,created_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_assist (
    id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, team_id VARCHAR(36) NOT NULL,
    line_code VARCHAR(32) NOT NULL, env_code VARCHAR(64) NOT NULL, summary VARCHAR(500) NOT NULL,
    expires_at DATETIME(6) NOT NULL, status VARCHAR(20) NOT NULL, child_id VARCHAR(36) UNIQUE,
    version BIGINT NOT NULL, reason VARCHAR(1000), created_by VARCHAR(180) NOT NULL, created_at DATETIME(6) NOT NULL,
    INDEX idx_assist_target(team_id,status,expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_handoff (
    id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL UNIQUE, ticket_id VARCHAR(32) NOT NULL,
    phase VARCHAR(24) NOT NULL, baseline_digest CHAR(64) NOT NULL, proof LONGTEXT NOT NULL,
    expired_at DATETIME(6), created_at DATETIME(6) NOT NULL,
    UNIQUE(ticket_id,phase,baseline_digest)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
