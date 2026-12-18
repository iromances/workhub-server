CREATE TABLE pm_collab_policy (
    team_id VARCHAR(36) NOT NULL, version BIGINT NOT NULL, action_code VARCHAR(48) NOT NULL,
    line_code VARCHAR(32) NOT NULL, env_code VARCHAR(64) NOT NULL, levels INT NOT NULL,
    valid_until DATETIME(6) NOT NULL, created_by VARCHAR(100) NOT NULL, created_at DATETIME(6) NOT NULL,
    PRIMARY KEY(team_id,action_code,line_code,env_code,version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_approval (
    id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, item_id VARCHAR(36) NOT NULL,
    item_version BIGINT NOT NULL, policy_version BIGINT NOT NULL, action_code VARCHAR(48) NOT NULL,
    frozen_hash CHAR(64) NOT NULL, expires_at DATETIME(6) NOT NULL, status VARCHAR(24) NOT NULL,
    levels INT NOT NULL, version BIGINT NOT NULL, created_by VARCHAR(100) NOT NULL, created_at DATETIME(6) NOT NULL,
    UNIQUE(item_id,item_version,action_code,frozen_hash), INDEX idx_approval(team_id,status,expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_approval_step (
    approval_id VARCHAR(36) NOT NULL, step_no INT NOT NULL, actor VARCHAR(100) NOT NULL,
    decision VARCHAR(20) NOT NULL, reason VARCHAR(1000) NOT NULL, created_at DATETIME(6) NOT NULL,
    PRIMARY KEY(approval_id,step_no), UNIQUE(approval_id,actor)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_quota (
    team_id VARCHAR(36) NOT NULL, period_key CHAR(7) NOT NULL, pool VARCHAR(16) NOT NULL,
    max_runs BIGINT NOT NULL, max_seconds BIGINT NOT NULL, reserved_runs BIGINT NOT NULL DEFAULT 0,
    reserved_seconds BIGINT NOT NULL DEFAULT 0, used_runs BIGINT NOT NULL DEFAULT 0, used_seconds BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY(team_id,period_key,pool)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_ledger (
    id VARCHAR(36) PRIMARY KEY, attempt_id VARCHAR(36) NOT NULL, team_id VARCHAR(36) NOT NULL,
    period_key CHAR(7) NOT NULL, pool VARCHAR(16) NOT NULL, entry_type VARCHAR(16) NOT NULL,
    seconds BIGINT NOT NULL, currency CHAR(3), amount DECIMAL(20,6), price_version VARCHAR(64),
    created_at DATETIME(6) NOT NULL, UNIQUE(attempt_id,team_id,entry_type), INDEX idx_cost(team_id,period_key,currency)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_sample (
    id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, artifact_id VARCHAR(36) NOT NULL,
    batch_id VARCHAR(64) NOT NULL, stratum VARCHAR(24) NOT NULL, rank_hash CHAR(64) NOT NULL, selected BOOLEAN NOT NULL,
    decision VARCHAR(32), reason VARCHAR(1000), actor VARCHAR(100), decided_at DATETIME(6), created_at DATETIME(6) NOT NULL,
    UNIQUE(team_id,batch_id,artifact_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
