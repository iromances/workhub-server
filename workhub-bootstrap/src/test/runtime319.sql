-- V20261104_014200__add_agent_workbench.sql
CREATE TABLE pm_agent_definition (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    configuration_json LONGTEXT NOT NULL,
    enabled TINYINT(1) NOT NULL DEFAULT 0,
    owner_name VARCHAR(100) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY idx_agent_owner (owner_name, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261104_014200__add_agent_workbench.sql
CREATE TABLE pm_agent_run (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    task_id VARCHAR(36) NOT NULL,
    agent_id VARCHAR(36) NOT NULL,
    trigger_key VARCHAR(128) NOT NULL,
    requested_by VARCHAR(100) NOT NULL,
    configuration_json LONGTEXT NOT NULL,
    specification_json LONGTEXT NOT NULL,
    provider_binding_json LONGTEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    step_count INT NOT NULL DEFAULT 0,
    elapsed_millis BIGINT NOT NULL DEFAULT 0,
    cancel_requested TINYINT(1) NOT NULL DEFAULT 0,
    owner_token VARCHAR(64) NULL,
    lease_until DATETIME(6) NULL,
    external_handle TEXT NULL,
    result_text LONGTEXT NULL,
    error_message VARCHAR(2000) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_run_trigger (task_id, trigger_key),
    KEY idx_agent_run_queue (status, created_at),
    KEY idx_agent_run_lease (status, lease_until),
    KEY idx_agent_run_agent (agent_id, status),
    KEY idx_agent_run_task (task_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261104_014200__add_agent_workbench.sql
CREATE TABLE pm_agent_event (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    event_key VARCHAR(128) NOT NULL,
    ordinal BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    actor VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_event_key (run_id, event_key),
    UNIQUE KEY uk_agent_event_order (run_id, ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261104_014200__add_agent_workbench.sql
CREATE TABLE pm_agent_audit (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    object_type VARCHAR(32) NOT NULL,
    object_id VARCHAR(36) NOT NULL,
    action VARCHAR(32) NOT NULL,
    actor VARCHAR(100) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_agent_audit_object (object_type, object_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261104_014200__add_agent_workbench.sql
CREATE TABLE pm_agent_dispatch_lock (id VARCHAR(32) NOT NULL PRIMARY KEY) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261104_014200__add_agent_workbench.sql
INSERT INTO pm_agent_dispatch_lock(id) VALUES ('DISPATCH');
-- V20261122_150000__agent_structured_reports.sql
CREATE TABLE pm_agent_report (
    `id` VARCHAR(36) NOT NULL PRIMARY KEY,
    `run_id` VARCHAR(36) NOT NULL,
    `task_id` VARCHAR(36) NOT NULL,
    `agent_id` VARCHAR(36) NOT NULL,
    `schema_version` INT NOT NULL,
    `report_type` VARCHAR(64) NOT NULL,
    `title` LONGTEXT NOT NULL,
    `conclusion` LONGTEXT NOT NULL,
    `assessment` VARCHAR(64) NOT NULL,
    `scope_json` LONGTEXT NOT NULL,
    `limitations_json` LONGTEXT NOT NULL,
    `original_event_id` VARCHAR(36) NULL,
    `payload_hash` VARCHAR(64) NOT NULL,
    `created_at` DATETIME(6) NOT NULL,
    UNIQUE KEY uk_report_run (run_id),
    KEY idx_report_task (task_id,created_at),
    KEY idx_report_agent (agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261122_150000__agent_structured_reports.sql
CREATE TABLE pm_agent_report_check (
    `id` VARCHAR(36) NOT NULL PRIMARY KEY,
    `report_id` VARCHAR(36) NOT NULL,
    `item_key` VARCHAR(128) NOT NULL,
    `ordinal` INT NOT NULL,
    `category` LONGTEXT NULL,
    `title` LONGTEXT NOT NULL,
    `outcome` VARCHAR(64) NULL,
    `result_text` LONGTEXT NULL,
    UNIQUE KEY uk_report_check (report_id,item_key),
    KEY idx_report_check_order (report_id,ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261122_150000__agent_structured_reports.sql
CREATE TABLE pm_agent_report_finding (
    `id` VARCHAR(36) NOT NULL PRIMARY KEY,
    `report_id` VARCHAR(36) NOT NULL,
    `item_key` VARCHAR(128) NOT NULL,
    `ordinal` INT NOT NULL,
    `title` LONGTEXT NOT NULL,
    `severity` VARCHAR(64) NULL,
    `verification_status` VARCHAR(64) NULL,
    `disposition` VARCHAR(64) NULL,
    `category` LONGTEXT NULL,
    `trigger_text` LONGTEXT NULL,
    `analysis_text` LONGTEXT NULL,
    `impact_text` LONGTEXT NULL,
    `recommendation_text` LONGTEXT NULL,
    `signature` VARCHAR(200) NULL,
    `domain` VARCHAR(64) NULL,
    `issue_id` VARCHAR(36) NULL,
    UNIQUE KEY uk_report_finding (report_id,item_key),
    KEY idx_report_finding_order (report_id,ordinal),
    KEY idx_report_finding_issue (issue_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261122_150000__agent_structured_reports.sql
CREATE TABLE pm_agent_report_evidence (
    `id` VARCHAR(36) NOT NULL PRIMARY KEY,
    `report_id` VARCHAR(36) NOT NULL,
    `item_key` VARCHAR(128) NOT NULL,
    `ordinal` INT NOT NULL,
    `target_type` VARCHAR(64) NULL,
    `target_key` VARCHAR(128) NULL,
    `evidence_type` VARCHAR(64) NULL,
    `source` LONGTEXT NULL,
    `locator` LONGTEXT NULL,
    `observed_at` LONGTEXT NULL,
    `environment_code` LONGTEXT NULL,
    `verification_method` LONGTEXT NULL,
    `result_text` LONGTEXT NULL,
    `limitations_text` LONGTEXT NULL,
    UNIQUE KEY uk_report_evidence (report_id,item_key),
    KEY idx_report_evidence_order (report_id,ordinal),
    KEY idx_report_evidence_target (report_id,target_type,target_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261122_150000__agent_structured_reports.sql
CREATE TABLE pm_agent_report_action (
    `id` VARCHAR(36) NOT NULL PRIMARY KEY,
    `report_id` VARCHAR(36) NOT NULL,
    `item_key` VARCHAR(128) NOT NULL,
    `ordinal` INT NOT NULL,
    `finding_key` VARCHAR(128) NULL,
    `priority` VARCHAR(64) NULL,
    `description` LONGTEXT NULL,
    `acceptance_criteria` LONGTEXT NULL,
    `prerequisite_text` LONGTEXT NULL,
    UNIQUE KEY uk_report_action (report_id,item_key),
    KEY idx_report_action_order (report_id,ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261128_170000__agent_conversation.sql
CREATE TABLE pm_agent_conversation (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    agent_id VARCHAR(36) NOT NULL,
    title VARCHAR(200) NOT NULL,
    native_session_id VARCHAR(200) NULL,
    cli_type VARCHAR(16) NULL,
    context_version BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(100) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_conversation_session (agent_id, native_session_id),
    KEY idx_agent_conversation_agent (agent_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261128_170000__agent_conversation.sql
CREATE TABLE pm_agent_message (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    conversation_id VARCHAR(36) NOT NULL,
    agent_id VARCHAR(36) NOT NULL,
    ordinal INT NOT NULL,
    role VARCHAR(16) NOT NULL,
    content LONGTEXT NOT NULL,
    run_id VARCHAR(36) NULL,
    request_key VARCHAR(64) NULL,
    created_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_message_order (conversation_id, ordinal),
    KEY idx_agent_message_run (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261128_170000__agent_conversation.sql
CREATE TABLE pm_agent_deliverable (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    agent_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    message_id VARCHAR(36) NULL,
    filename VARCHAR(200) NOT NULL,
    content_type VARCHAR(100) NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    description VARCHAR(500) NULL,
    content MEDIUMBLOB NOT NULL,
    created_by VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_agent_deliverable_run (run_id),
    KEY idx_agent_deliverable_agent (agent_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- V20261128_170000__agent_conversation.sql
ALTER TABLE pm_agent_run
    ADD COLUMN interaction VARCHAR(16) NOT NULL DEFAULT 'TASK',
    ADD COLUMN conversation_id VARCHAR(36) NULL,
    ADD COLUMN message_id VARCHAR(36) NULL,
    ADD KEY idx_agent_run_conversation (conversation_id, created_at);
-- V20261210_233000__agent_chat_only.sql
ALTER TABLE pm_agent_definition
    ADD COLUMN schedule_mode VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    ADD COLUMN cron_expression VARCHAR(128) NULL,
    ADD COLUMN zone_id VARCHAR(64) NOT NULL DEFAULT 'Asia/Shanghai',
    ADD COLUMN misfire_policy VARCHAR(16) NOT NULL DEFAULT 'RUN_ONCE',
    ADD COLUMN schedule_enabled TINYINT(1) NOT NULL DEFAULT 0,
    ADD COLUMN next_run_at DATETIME(6) NULL,
    ADD COLUMN schedule_instruction LONGTEXT NULL,
    ADD COLUMN last_scheduled_at DATETIME(6) NULL,
    ADD COLUMN schedule_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN alert_webhook VARCHAR(600) NULL,
    ADD KEY idx_agent_schedule_next (schedule_enabled, next_run_at);
-- V20261210_233000__agent_chat_only.sql
ALTER TABLE pm_agent_conversation
    ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'USER',
    ADD COLUMN source_ref VARCHAR(200) NULL,
    ADD KEY idx_agent_conversation_source (agent_id, source);
-- V20261210_233000__agent_chat_only.sql
ALTER TABLE pm_agent_run
    ADD COLUMN tool_token VARCHAR(64) NULL;
-- V20261210_233000__agent_chat_only.sql
ALTER TABLE pm_agent_run
    DROP INDEX uk_agent_run_trigger,
    DROP INDEX idx_agent_run_task,
    DROP COLUMN task_id,
    DROP COLUMN interaction,
    MODIFY conversation_id VARCHAR(36) NOT NULL,
    MODIFY message_id VARCHAR(36) NOT NULL,
    ADD UNIQUE KEY uk_agent_run_agent_trigger (agent_id, trigger_key);
-- V20261210_233000__agent_chat_only.sql
ALTER TABLE pm_agent_report
    DROP INDEX idx_report_task,
    DROP COLUMN task_id;
-- V20261212_110000__agent_conversation_model.sql
ALTER TABLE pm_agent_conversation
    ADD COLUMN model VARCHAR(128) NULL;
-- V20261212_110000__agent_conversation_model.sql
ALTER TABLE pm_agent_conversation
    ADD COLUMN reasoning_level VARCHAR(32) NULL;
-- V20261214_110000__inspection_auto_tickets.sql
ALTER TABLE pm_agent_report_finding ADD COLUMN introducer_json LONGTEXT NULL;
ALTER TABLE pm_agent_report_finding ADD COLUMN risk_json LONGTEXT NULL;
CREATE TABLE IF NOT EXISTS `pm_iteration_ticket` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `ticket_no` VARCHAR(32) NOT NULL,
  `title` VARCHAR(300) NOT NULL,
  `severity` VARCHAR(16) NOT NULL DEFAULT 'P1',
  `status` VARCHAR(32) NOT NULL DEFAULT 'PENDING_DEV',
  `business_line_code` VARCHAR(32) NOT NULL,
  `environment_code` VARCHAR(64) NOT NULL DEFAULT 'PROD',
  `system_name` VARCHAR(128) NULL,
  `source_type` VARCHAR(32) NOT NULL DEFAULT 'MANUAL',
  `source_agent_id` VARCHAR(36) NULL,
  `source_agent_name` VARCHAR(128) NULL,
  `source_conversation_id` VARCHAR(36) NULL,
  `source_run_id` VARCHAR(36) NULL,
  `source_report_id` VARCHAR(36) NULL,
  `signature` VARCHAR(200) NULL,
  `problem_summary` TEXT NULL,
  `evidence_summary` MEDIUMTEXT NULL,
  `root_cause` TEXT NULL,
  `fix_suggestion` TEXT NULL,
  `occurrence_count` INT NOT NULL DEFAULT 1,
  `last_seen_at` DATETIME NULL,
  `introducer_json` MEDIUMTEXT NULL,
  `dev_owner` VARCHAR(64) NULL,
  `test_owner` VARCHAR(64) NULL,
  `acceptance_owner` VARCHAR(64) NULL,
  `release_owner` VARCHAR(64) NULL,
  `auto_dev_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `repo_name` VARCHAR(200) NULL,
  `branch_name` VARCHAR(200) NULL,
  `commit_sha` VARCHAR(64) NULL,
  `mr_url` VARCHAR(500) NULL,
  `dev_summary` TEXT NULL,
  `dev_agent_id` VARCHAR(36) NULL,
  `dev_conversation_id` VARCHAR(36) NULL,
  `dev_ai_status` VARCHAR(32) NULL,
  `dev_completed_at` DATETIME NULL,
  `test_env_code` VARCHAR(64) NULL,
  `auto_test_review_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `ai_review_status` VARCHAR(32) NULL,
  `ai_review_summary` TEXT NULL,
  `ai_review_findings_json` MEDIUMTEXT NULL,
  `auto_zentao_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `zentao_test_task_no` VARCHAR(64) NULL,
  `zentao_test_task_url` VARCHAR(500) NULL,
  `auto_jenkins_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `jenkins_job_name` VARCHAR(200) NULL,
  `jenkins_build_url` VARCHAR(500) NULL,
  `jenkins_build_status` VARCHAR(32) NULL,
  `test_result` VARCHAR(16) NULL,
  `test_summary` TEXT NULL,
  `tested_at` DATETIME NULL,
  `auto_acceptance_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `acceptance_agent_id` VARCHAR(36) NULL,
  `acceptance_conversation_id` VARCHAR(36) NULL,
  `acceptance_result` VARCHAR(16) NULL,
  `acceptance_summary` TEXT NULL,
  `accepted_at` DATETIME NULL,
  `auto_release_check_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `release_version` VARCHAR(128) NULL,
  `release_summary` TEXT NULL,
  `released_at` DATETIME NULL,
  `release_check_agent_id` VARCHAR(36) NULL,
  `release_check_conversation_id` VARCHAR(36) NULL,
  `closed_reason` VARCHAR(500) NULL,
  `created_by` VARCHAR(64) NOT NULL,
  `version` BIGINT NOT NULL DEFAULT 0,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_iteration_ticket_no` (`ticket_no`),
  KEY `idx_iteration_ticket_status_updated` (`status`, `updated_at`),
  KEY `idx_iteration_ticket_bl_status` (`business_line_code`, `status`),
  KEY `idx_iteration_ticket_bl_system` (`business_line_code`, `system_name`),
  KEY `idx_iteration_ticket_bl_sig` (`business_line_code`, `signature`),
  KEY `idx_iteration_ticket_source_conv` (`source_conversation_id`),
  KEY `idx_iteration_ticket_dev_conv` (`dev_conversation_id`),
  KEY `idx_iteration_ticket_dev_owner` (`dev_owner`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `pm_iteration_ticket_log` (
  severity_snapshot VARCHAR(16),
  status_snapshot VARCHAR(32),
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `ticket_id` BIGINT NOT NULL,
  `action_type` VARCHAR(32) NOT NULL,
  `from_status` VARCHAR(32) NULL,
  `to_status` VARCHAR(32) NULL,
  `operator_user_name` VARCHAR(64) NOT NULL,
  `note` TEXT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_iteration_ticket_log_ticket` (`ticket_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
