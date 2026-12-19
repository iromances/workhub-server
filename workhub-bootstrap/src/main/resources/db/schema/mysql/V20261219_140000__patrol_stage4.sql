-- REQ-8537152e 阶段 4：工单复查的记录表。
-- 巡检自动建的工单进入待上线、已上线时各自动起一轮复查；每张工单在每个触发点至多一条，所以同一触发点只会起一次复查。
-- 每条记录这一轮的轮次、执行的巡检员工与结论：判为已解决的记 RESOLVED，finished_at 即复查通过时间，第一次通过即恢复时间；
-- 判为未解决的记 UNRESOLVED 并通知责任人（notified_at）；轮次失败或报告没有覆盖签名的记 FAILED。关闭工单仍由人操作。
-- 只新增表，不改既有表：工单上的复查轮次数、通过时间、恢复时间由这张表汇总得出。

CREATE TABLE ops_ticket_recheck (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    ticket_id       BIGINT        NOT NULL,
    trigger_status  VARCHAR(32)   NOT NULL,
    run_id          VARCHAR(36)   NULL,
    agent_id        VARCHAR(36)   NULL,
    conversation_id VARCHAR(36)   NULL,
    status          VARCHAR(16)   NOT NULL,
    summary         VARCHAR(1000) NULL,
    failure_reason  VARCHAR(500)  NULL,
    started_at      DATETIME      NOT NULL,
    finished_at     DATETIME      NULL,
    notified_at     DATETIME      NULL,
    created_at      DATETIME      NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ops_ticket_recheck (ticket_id, trigger_status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
