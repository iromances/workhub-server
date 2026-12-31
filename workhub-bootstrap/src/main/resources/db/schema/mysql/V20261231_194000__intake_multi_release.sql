-- 提测主表继续持有每一次执行。无关联明细的历史记录仍可查询，不补发或补授权。
CREATE TABLE pm_intake_test_release_cycle (
    intake_id BIGINT PRIMARY KEY,
    cycle_id VARCHAR(36) NOT NULL
);

-- 仅在登记期间按固定顺序取行锁，确保同组自增序号与事务提交顺序一致。
CREATE TABLE pm_intake_test_release_resource (
    resource_key VARCHAR(191) PRIMARY KEY
);

CREATE TABLE pm_intake_test_release_item (
    seq BIGINT AUTO_INCREMENT PRIMARY KEY,
    deployment_id VARCHAR(36) NOT NULL,
    intake_id BIGINT NOT NULL,
    cycle_id VARCHAR(36) NOT NULL,
    batch_id VARCHAR(36) NOT NULL,
    system_name VARCHAR(191) NOT NULL,
    resource_key VARCHAR(191) NULL,
    gap_seconds INT NOT NULL,
    health_status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    health_by VARCHAR(64) NULL,
    health_note VARCHAR(1000) NULL,
    health_at DATETIME NULL,
    UNIQUE KEY uk_test_release_deployment (deployment_id),
    KEY idx_test_release_cycle (intake_id, cycle_id, system_name, seq),
    KEY idx_test_release_group (resource_key, seq)
);

-- 与主提测事务分开落库，外部写入结果不明时必须核实，不能自行重新取得发送资格。
CREATE TABLE pm_intake_test_zentao_receipt (
    intake_id BIGINT PRIMARY KEY,
    state VARCHAR(20) NOT NULL,
    attempt_id VARCHAR(36) NOT NULL,
    task_no VARCHAR(64) NULL,
    task_url VARCHAR(1000) NULL,
    operator_name VARCHAR(64) NOT NULL,
    note VARCHAR(1000) NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE pm_intake_test_zentao_resolution (
    attempt_id VARCHAR(36) PRIMARY KEY,
    intake_id BIGINT NOT NULL,
    task_no VARCHAR(64) NULL,
    operator_name VARCHAR(64) NOT NULL,
    note VARCHAR(1000) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_test_zentao_intake (intake_id, created_at)
);
