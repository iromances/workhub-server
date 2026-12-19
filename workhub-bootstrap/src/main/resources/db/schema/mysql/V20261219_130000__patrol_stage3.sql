-- REQ-8537152e 阶段 3：应检清单、巡检任务的例外回报标记。
-- 1. 应检清单 ops_patrol_required_check：每条业务线在每个环境下必须检查的项目。定时、信号与即时派发的任务在创建时把启用的项做成快照写进任务，报告按 checks 的 key 逐项对照算缺项。
--    origin 为 MANUAL 是人手工维护的；INCIDENT 是从已关闭工单回流来的提议，proposed_by 记提议的巡检负责人，人在页面上确认（启用）后才计入缺项。
-- 2. ops_patrol_task 新增 exception_reported_at：P0、轮次失败这类例外已即时回报给巡检负责人的时间，每个任务只回报一次。
-- 只新增表、可空列与索引，不删表、不删列、不改既有列。

CREATE TABLE ops_patrol_required_check (
    id                   BIGINT       NOT NULL AUTO_INCREMENT,
    business_line_code   VARCHAR(32)  NOT NULL,
    environment_code     VARCHAR(64)  NOT NULL,
    check_code           VARCHAR(64)  NOT NULL,
    category             VARCHAR(64)  NOT NULL,
    title                VARCHAR(200) NOT NULL,
    params_json          VARCHAR(1000) NULL,
    evidence_requirement VARCHAR(500) NULL,
    default_severity     VARCHAR(16)  NOT NULL DEFAULT 'P1',
    enabled              TINYINT      NOT NULL DEFAULT 1,
    sort_order           INT          NOT NULL DEFAULT 0,
    origin               VARCHAR(16)  NOT NULL DEFAULT 'MANUAL',
    source_ticket_id     BIGINT       NULL,
    proposed_by          VARCHAR(100) NULL,
    remark               VARCHAR(500) NULL,
    created_by           VARCHAR(100) NULL,
    updated_by           VARCHAR(100) NULL,
    created_at           DATETIME     NOT NULL,
    updated_at           DATETIME     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ops_patrol_required_check (business_line_code, environment_code, check_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE ops_patrol_task ADD COLUMN exception_reported_at DATETIME NULL;
CREATE INDEX idx_ops_patrol_task_run ON ops_patrol_task (run_id);
CREATE INDEX idx_ops_patrol_task_open ON ops_patrol_task (status, due_at);
