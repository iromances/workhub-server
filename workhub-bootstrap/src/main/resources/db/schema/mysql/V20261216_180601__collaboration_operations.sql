CREATE TABLE pm_collab_watch (
 id VARCHAR(36) PRIMARY KEY, peer_id VARCHAR(36) NOT NULL, task_id VARCHAR(128) NOT NULL,
 attempt_id VARCHAR(36) NOT NULL UNIQUE, actor VARCHAR(100) NOT NULL, peer_version BIGINT NOT NULL,
 token_hash CHAR(64) NOT NULL, expires_at DATETIME(6) NOT NULL, next_at DATETIME(6) NOT NULL,
 status VARCHAR(16) NOT NULL, failures INT NOT NULL DEFAULT 0, INDEX idx_watch_due(status,next_at),
 UNIQUE(peer_id,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_change (
 id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, team_version BIGINT NOT NULL,
 kind VARCHAR(24) NOT NULL, applicant VARCHAR(100) NOT NULL, body LONGTEXT NOT NULL,
 digest CHAR(64) NOT NULL, status VARCHAR(16) NOT NULL, expires_at DATETIME(6) NOT NULL,
 decided_by VARCHAR(100), decision_reason VARCHAR(500), decided_at DATETIME(6), version BIGINT NOT NULL,
 INDEX idx_change_team(team_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_calendar (
 team_id VARCHAR(36) PRIMARY KEY, zone_id VARCHAR(64) NOT NULL, version BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
