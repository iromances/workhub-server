CREATE TABLE pm_collab_disposition (
    run_id VARCHAR(64) NOT NULL, finding_key VARCHAR(128) NOT NULL, channel VARCHAR(24) NOT NULL,
    outcome VARCHAR(24) NOT NULL, ticket_id BIGINT, recorded_at DATETIME(6) NOT NULL,
    PRIMARY KEY(run_id,finding_key,channel)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX idx_collab_review_due ON pm_collab_attempt(purpose,finished_at,due_at);
CREATE INDEX idx_collab_deadline ON pm_collab_item(team_id,original_due_at);
