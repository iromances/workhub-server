-- REQ-be3805a9 记忆正文留在隔离的版本目录，只有通过校验的版本可由 head 引用。
CREATE TABLE IF NOT EXISTS pm_agent_memory_head (
    agent_id VARCHAR(36) NOT NULL PRIMARY KEY,
    store_id VARCHAR(36),
    current_version_id VARCHAR(36),
    generation BIGINT NOT NULL DEFAULT 0,
    state VARCHAR(16) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY ix_mem_head_store (store_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pm_agent_memory_version (
    version_id VARCHAR(36) NOT NULL PRIMARY KEY,
    agent_id VARCHAR(36) NOT NULL,
    parent_id VARCHAR(36),
    manifest_sha256 CHAR(64) NOT NULL,
    entry_count INT NOT NULL,
    origin VARCHAR(32) NOT NULL,
    actor VARCHAR(100) NOT NULL,
    run_id VARCHAR(36),
    created_at DATETIME(6) NOT NULL,
    KEY ix_mem_version_agent (agent_id, created_at, version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pm_agent_memory_grant (
    grant_id VARCHAR(36) NOT NULL PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    source_agent_id VARCHAR(36) NOT NULL,
    entry_id VARCHAR(36) NOT NULL,
    entry_revision VARCHAR(36) NOT NULL,
    target_agent_id VARCHAR(36) NOT NULL,
    owner_id BIGINT NOT NULL,
    line_code VARCHAR(32),
    env_code VARCHAR(64),
    status VARCHAR(16) NOT NULL,
    reviewer_id BIGINT,
    expires_at DATETIME(6),
    version BIGINT NOT NULL,
    reason VARCHAR(500) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY ix_mem_grant_target (target_agent_id, status, line_code, env_code),
    KEY ix_mem_grant_source (source_agent_id, entry_id, entry_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pm_agent_memory_binding (
    conversation_id VARCHAR(36) NOT NULL PRIMARY KEY,
    agent_id VARCHAR(36) NOT NULL,
    line_code VARCHAR(32),
    env_code VARCHAR(64),
    last_run_id VARCHAR(36),
    boundary_hash CHAR(64),
    safe_from_ordinal INT NOT NULL,
    session_store VARCHAR(101),
    version BIGINT NOT NULL,
    KEY ix_mem_binding_agent (agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pm_agent_memory_context (
    run_id VARCHAR(36) NOT NULL PRIMARY KEY,
    conversation_id VARCHAR(36) NOT NULL,
    agent_id VARCHAR(36) NOT NULL,
    actor_id BIGINT NOT NULL,
    source VARCHAR(32) NOT NULL,
    source_ref VARCHAR(255),
    memory_mode VARCHAR(16) NOT NULL,
    line_code VARCHAR(32),
    env_code VARCHAR(64),
    boundary_hash CHAR(64),
    consumed_refs LONGTEXT,
    safe_from_ordinal INT NOT NULL,
    generation BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    execution_id VARCHAR(36),
    lease_hash CHAR(64),
    KEY ix_mem_context_conversation (conversation_id, run_id),
    KEY ix_mem_context_agent (agent_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pm_agent_memory_operation (
    operation_id VARCHAR(36) NOT NULL PRIMARY KEY,
    agent_id VARCHAR(36) NOT NULL,
    actor_id BIGINT NOT NULL,
    operation VARCHAR(40) NOT NULL,
    request_key VARCHAR(64) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    expected_generation BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    version_id VARCHAR(36),
    plan_ref VARCHAR(36),
    result_ref LONGTEXT,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_mem_operation (agent_id, actor_id, operation, request_key),
    KEY ix_mem_plan (agent_id, plan_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 旧工位可能在别的节点。明确盘点后才允许切换，重复执行不重置已导入的版本。
INSERT INTO pm_agent_memory_head(agent_id, generation, state, updated_at)
SELECT a.id, 0, 'BLOCKED', CURRENT_TIMESTAMP
FROM pm_agent_definition a
LEFT JOIN pm_agent_memory_head h ON h.agent_id = a.id
WHERE h.agent_id IS NULL;
