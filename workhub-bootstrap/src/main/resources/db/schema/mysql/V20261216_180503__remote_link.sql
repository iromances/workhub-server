CREATE TABLE pm_collab_remote_link (
    attempt_id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, sequence_no INT NOT NULL,
    peer_id VARCHAR(36) NOT NULL, task_id VARCHAR(128), input_ref VARCHAR(32) NOT NULL, request_id VARCHAR(36),
    UNIQUE(peer_id,task_id), UNIQUE(item_id,sequence_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
