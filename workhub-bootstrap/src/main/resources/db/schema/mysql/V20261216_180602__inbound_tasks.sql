CREATE TABLE pm_collab_inbound (
 peer_id VARCHAR(36) NOT NULL, principal VARCHAR(100) NOT NULL, task_id VARCHAR(128) NOT NULL,
 item_id VARCHAR(36) NOT NULL UNIQUE, PRIMARY KEY (peer_id,principal,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
