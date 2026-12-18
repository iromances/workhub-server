ALTER TABLE pm_collab_peer
    ADD COLUMN tenant_code VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN failures INT NOT NULL DEFAULT 0,
    ADD COLUMN pending_card CHAR(64),
    ADD COLUMN pending_endpoint VARCHAR(255),
    ADD COLUMN verified_by VARCHAR(128),
    ADD COLUMN review_required BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE pm_collab_peer_slot (
    id VARCHAR(36) PRIMARY KEY,
    peer_id VARCHAR(36) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    busy BOOLEAN NOT NULL,
    INDEX idx_peer_slot(peer_id,started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
