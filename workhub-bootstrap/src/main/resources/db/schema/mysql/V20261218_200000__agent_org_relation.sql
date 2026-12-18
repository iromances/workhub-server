-- REQ-2f35ccc2：数字员工自定义组织关系。上级对下属的汇报关系，可限定业务线并附职责说明；
-- 组织任务记录上级派发与下属汇报，任务的会话与首条轮次一一对应。两张表都不回填、不设任务开关。
CREATE TABLE pm_agent_org_relation (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    superior_agent_id VARCHAR(36) NOT NULL,
    subordinate_agent_id VARCHAR(36) NOT NULL,
    line_code VARCHAR(32) NOT NULL DEFAULT '',
    duty VARCHAR(200) NULL,
    created_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_org_relation (superior_agent_id, subordinate_agent_id, line_code),
    KEY idx_agent_org_superior (subordinate_agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE pm_agent_org_task (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    relation_id VARCHAR(36) NOT NULL,
    from_agent_id VARCHAR(36) NOT NULL,
    to_agent_id VARCHAR(36) NOT NULL,
    line_code VARCHAR(32) NOT NULL DEFAULT '',
    env_code VARCHAR(64) NOT NULL DEFAULT '',
    title VARCHAR(200) NOT NULL,
    content MEDIUMTEXT NOT NULL,
    due_at DATETIME(6) NULL,
    report_back BOOLEAN NOT NULL DEFAULT FALSE,
    origin_task_id VARCHAR(36) NULL,
    origin_run_id VARCHAR(36) NULL,
    hop TINYINT NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL,
    result_text MEDIUMTEXT NULL,
    reported VARCHAR(16) NULL,
    conversation_id VARCHAR(36) NULL,
    run_id VARCHAR(36) NULL,
    requested_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_org_task_run (run_id),
    KEY idx_agent_org_task_from (from_agent_id, created_at),
    KEY idx_agent_org_task_to (to_agent_id, status, created_at),
    KEY idx_agent_org_task_conversation (conversation_id),
    KEY idx_agent_org_task_origin_run (origin_run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
