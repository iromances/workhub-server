-- 仅为新版 WorkHub 新登记的 TEST/SIT 发布写入记录，既有在途构建不补录。
-- 以单次发布为主键，领取后只能查回执，不重新开放自动确认。
CREATE TABLE pm_intake_test_input_confirmation (
    deployment_id VARCHAR(36) NOT NULL PRIMARY KEY,
    state VARCHAR(20) NOT NULL,
    queue_id BIGINT NULL,
    build_number BIGINT NULL,
    input_id VARCHAR(128) NULL,
    reason_code VARCHAR(48) NULL,
    claimed_at DATETIME NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
