CREATE TABLE pm_collab_peer (
    id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, endpoint VARCHAR(255) NOT NULL,
    principal VARCHAR(100) NOT NULL, credential_ref VARCHAR(100) NOT NULL, card_hash CHAR(64),
    enabled BOOLEAN NOT NULL DEFAULT FALSE, version BIGINT NOT NULL, created_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_remote_task (
    id VARCHAR(36) PRIMARY KEY, peer_id VARCHAR(36) NOT NULL, direction VARCHAR(8) NOT NULL,
    principal VARCHAR(100) NOT NULL, task_id VARCHAR(128) NOT NULL, context_id VARCHAR(128) NOT NULL,
    item_id VARCHAR(36) NOT NULL, state VARCHAR(48) NOT NULL, snapshot TEXT NOT NULL,
    updated_at DATETIME(6) NOT NULL, UNIQUE(peer_id,direction,principal,task_id),
    INDEX idx_remote_order(peer_id,direction,principal,updated_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE pm_collab_remote_message (
    id VARCHAR(36) PRIMARY KEY, peer_id VARCHAR(36) NOT NULL, direction VARCHAR(8) NOT NULL,
    principal VARCHAR(100) NOT NULL, message_id VARCHAR(128) NOT NULL, item_id VARCHAR(36) NOT NULL,
    content_hash CHAR(64) NOT NULL, task_id VARCHAR(128), state VARCHAR(48) NOT NULL,
    created_at DATETIME(6) NOT NULL, UNIQUE(peer_id,direction,principal,message_id),
    INDEX idx_remote_unknown(item_id,direction,state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
