-- REQ-8537152e 阶段 2：信号归并与事件分发。
-- 只新增表、可空列与索引；不改既有列的类型或含义。回滚时保留，关闭开关即停止使用。
-- 新表里的时间统一写 UTC（与阶段 1 的三张表一致）；ops_system_alert_event.occurred_at / created_at 是采集时的库端本地时间，比较前须换算。

-- 1. 信号行增加归并结果
ALTER TABLE ops_system_alert_event ADD COLUMN fingerprint VARCHAR(64) NULL;
ALTER TABLE ops_system_alert_event ADD COLUMN incident_id BIGINT NULL;
CREATE INDEX idx_ops_system_alert_event_fingerprint ON ops_system_alert_event (business_line_code, environment_code, fingerprint, created_at);

-- 2. 信号源登记
CREATE TABLE ops_signal_source (
    source_code            VARCHAR(32)  NOT NULL,
    source_name            VARCHAR(64)  NOT NULL,
    signal_type            VARCHAR(16)  NOT NULL,
    collect_mode           VARCHAR(16)  NOT NULL,
    default_interval_seconds INT        NULL,
    enabled                TINYINT      NOT NULL DEFAULT 1,
    description            VARCHAR(500) NULL,
    created_at             DATETIME     NOT NULL,
    updated_at             DATETIME     NOT NULL,
    PRIMARY KEY (source_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

INSERT INTO ops_signal_source(source_code, source_name, signal_type, collect_mode, default_interval_seconds, enabled, description, created_at, updated_at) VALUES
('ELK', 'ELK 错误日志', 'LOG', 'SCHEDULED', 60, 1, '每分钟采集一次，未完成区间每 10 秒续读；由 ElkAlertCollectJob 写入，不经统一入口', NOW(), NOW()),
('XXL_JOB', 'xxljob 执行监测', 'STATE', 'SCHEDULED', 1800, 1, '每 30 分钟汇总一次最近 7 天的执行情况；状态翻转经统一入口写入翻转流水', NOW(), NOW()),
('MQ', 'MQ 消费监测', 'STATE', 'SCHEDULED', 1800, 0, '采集代码已有，环境暂未接入；本期不接', NOW(), NOW()),
('SENTRY', 'Sentry 前端错误', 'LOG', 'PUSH', 300, 0, '暂缓；接入时实时推送加每 5 分钟补拉，需要增加前端堆栈的帧解析', NOW(), NOW()),
('SERVER', '服务器维度', 'STATE', 'SCHEDULED', 60, 0, '预留，未接入；阈值在采集端判定，只上报翻转', NOW(), NOW()),
('SERVICE', '各服务运行情况', 'STATE', 'SCHEDULED', 60, 0, '预留，未接入；现在只有按需查询工具', NOW(), NOW());

-- 3. 监测状态翻转流水：采集器只在状态变化时写一行，归并任务按流水 ID 递增消费
CREATE TABLE ops_monitor_status_transition (
    id                 BIGINT        NOT NULL AUTO_INCREMENT,
    monitor_type       VARCHAR(32)   NOT NULL,
    monitor_id         BIGINT        NULL,
    object_key         VARCHAR(200)  NOT NULL,
    business_line_code VARCHAR(32)   NOT NULL,
    environment_code   VARCHAR(64)   NOT NULL,
    from_status        VARCHAR(16)   NULL,
    to_status          VARCHAR(16)   NOT NULL,
    message            VARCHAR(1000) NULL,
    occurred_at        DATETIME       NOT NULL,
    incident_id        BIGINT        NULL,
    processed_at       DATETIME       NULL,
    created_at         DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_ops_monitor_transition_processed (processed_at, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 4. 指纹字典：按“业务线 + 环境 + 服务 + 指纹”记录历史上出现过没有；只增不删
CREATE TABLE ops_signal_fingerprint (
    id                    BIGINT       NOT NULL AUTO_INCREMENT,
    business_line_code    VARCHAR(32)  NOT NULL,
    environment_code      VARCHAR(64)  NOT NULL,
    service_name          VARCHAR(128) NOT NULL,
    fingerprint           VARCHAR(64)  NOT NULL,
    signal_type           VARCHAR(16)  NOT NULL DEFAULT 'LOG',
    category              VARCHAR(16)  NOT NULL DEFAULT 'UNKNOWN',
    handling_note         VARCHAR(1000) NULL,
    related_ticket_id     BIGINT       NULL,
    degraded              TINYINT      NOT NULL DEFAULT 0,
    exception_class       VARCHAR(255) NULL,
    app_frame             VARCHAR(500) NULL,
    logger_name           VARCHAR(255) NULL,
    message_template      VARCHAR(500) NULL,
    representative_message TEXT        NULL,
    first_seen_at         DATETIME     NOT NULL,
    last_seen_at          DATETIME     NOT NULL,
    total_count           BIGINT       NOT NULL DEFAULT 1,
    seen_days             INT          NOT NULL DEFAULT 1,
    recent_day_counts     VARCHAR(1000) NULL,
    last_incident_id      BIGINT       NULL,
    verified_count        INT          NOT NULL DEFAULT 0,
    created_at            DATETIME     NOT NULL,
    updated_at            DATETIME     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ops_signal_fingerprint (business_line_code, environment_code, service_name, fingerprint),
    KEY idx_ops_signal_fp_first_seen (service_name, first_seen_at),
    KEY idx_ops_signal_fp_last_seen (last_seen_at),
    KEY idx_ops_signal_fp_ticket (related_ticket_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 5. 归并特例：对指定 logger 或异常类追加替换，或直接指定模板
CREATE TABLE ops_signal_merge_rule (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    match_type         VARCHAR(16)  NOT NULL,
    match_value        VARCHAR(255) NOT NULL,
    extra_replacements VARCHAR(2000) NULL,
    fixed_template     VARCHAR(500) NULL,
    enabled            TINYINT      NOT NULL DEFAULT 1,
    origin             VARCHAR(16)  NOT NULL DEFAULT 'MANUAL',
    remark             VARCHAR(500) NULL,
    created_by         VARCHAR(100) NULL,
    created_at         DATETIME     NOT NULL,
    updated_at         DATETIME     NOT NULL,
    PRIMARY KEY (id),
    KEY idx_ops_signal_merge_rule_enabled (enabled)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- T-00 回放发现的第一个特例：Druid 慢 SQL 日志末尾带本次执行的参数表，同一条语句会因参数不同被拆成多个指纹。
-- 正则是 [[\\[[^\\[\\]]*\\]$", ""]]；MySQL 的字符串字面量会把反斜杠当转义而 H2 不会，所以用 CHAR(92) 拼出反斜杠，两边结果一致。
INSERT INTO ops_signal_merge_rule(match_type, match_value, extra_replacements, enabled, origin, remark, created_by, created_at, updated_at) VALUES
('LOGGER', 'com.alibaba.druid.filter.stat.StatFilter',
 CONCAT('[["', CHAR(92), CHAR(92), '[[^', CHAR(92), CHAR(92), '[', CHAR(92), CHAR(92), ']]*', CHAR(92), CHAR(92), ']', '$", ""]]'),
 1, 'MANUAL', '去掉慢 SQL 日志末尾的参数表；T-00 回放后 BL000006 的指纹数由 464 降到 394', 'system', NOW(), NOW());

-- 6. 事件：同范围同指纹同时至多一个未结束的事件（active_key 为 0 时占位，结束后改成本行 id）
CREATE TABLE ops_signal_incident (
    id                      BIGINT        NOT NULL AUTO_INCREMENT,
    signal_type             VARCHAR(16)   NOT NULL,
    source_code             VARCHAR(32)   NULL,
    monitor_type            VARCHAR(32)   NULL,
    object_key              VARCHAR(200)  NULL,
    fingerprint             VARCHAR(64)   NOT NULL,
    business_line_code      VARCHAR(32)   NOT NULL,
    environment_code        VARCHAR(64)   NOT NULL,
    service_name            VARCHAR(128)  NOT NULL,
    status                  VARCHAR(16)   NOT NULL,
    reason                  VARCHAR(16)   NOT NULL,
    active_key              BIGINT        NOT NULL DEFAULT 0,
    first_seen_at           DATETIME      NOT NULL,
    last_seen_at            DATETIME      NOT NULL,
    signal_count            BIGINT        NOT NULL DEFAULT 1,
    peak_per_minute         INT           NOT NULL DEFAULT 1,
    window_counts           VARCHAR(1000) NULL,
    representative_signal_id BIGINT       NULL,
    representative_message  TEXT          NULL,
    exception_class         VARCHAR(255)  NULL,
    app_frame               VARCHAR(500)  NULL,
    logger_name             VARCHAR(255)  NULL,
    message_template        VARCHAR(500)  NULL,
    previous_incident_id    BIGINT        NULL,
    related_ticket_id       BIGINT        NULL,
    current_batch_id        BIGINT        NULL,
    last_batch_id           BIGINT        NULL,
    last_dispatched_at      DATETIME      NULL,
    next_dispatch_at        DATETIME      NULL,
    pending_dispatch        TINYINT       NOT NULL DEFAULT 0,
    pending_since           DATETIME      NULL,
    dispatch_count          INT           NOT NULL DEFAULT 0,
    direct_notified_at      DATETIME      NULL,
    verification_result     VARCHAR(16)   NULL,
    verification_summary    VARCHAR(1000) NULL,
    verified_at             DATETIME      NULL,
    dismissed_by            VARCHAR(100)  NULL,
    dismissed_at            DATETIME      NULL,
    dismiss_reason          VARCHAR(255)  NULL,
    created_at              DATETIME      NOT NULL,
    updated_at              DATETIME      NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ops_signal_incident_active (business_line_code, environment_code, fingerprint, active_key),
    KEY idx_ops_signal_incident_pending (pending_dispatch, business_line_code, environment_code, next_dispatch_at),
    KEY idx_ops_signal_incident_list (business_line_code, environment_code, status, last_seen_at),
    KEY idx_ops_signal_incident_batch (current_batch_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 7. 批次：需要处理的事件攒成一批推给值班会话；一个事件同时只在一个未结束的批次里
CREATE TABLE ops_signal_batch (
    id                   BIGINT        NOT NULL AUTO_INCREMENT,
    business_line_code   VARCHAR(32)   NOT NULL,
    environment_code     VARCHAR(64)   NOT NULL,
    agent_id             VARCHAR(36)   NOT NULL,
    conversation_id      VARCHAR(36)   NULL,
    source_ref           VARCHAR(200)  NOT NULL,
    incident_count       INT           NOT NULL,
    status               VARCHAR(16)   NOT NULL,
    has_hard_signal      TINYINT       NOT NULL DEFAULT 0,
    created_at           DATETIME      NOT NULL,
    updated_at           DATETIME      NOT NULL,
    started_at           DATETIME      NULL,
    ended_at             DATETIME      NULL,
    run_id               VARCHAR(36)   NULL,
    report_id            VARCHAR(36)   NULL,
    fallback_notified_at DATETIME      NULL,
    fallback_reason      VARCHAR(255)  NULL,
    result_summary       VARCHAR(1000) NULL,
    failure_reason       VARCHAR(1000) NULL,
    PRIMARY KEY (id),
    KEY idx_ops_signal_batch_line (business_line_code, environment_code, status),
    KEY idx_ops_signal_batch_status (status, created_at),
    KEY idx_ops_signal_batch_conversation (conversation_id),
    KEY idx_ops_signal_batch_run (run_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE ops_signal_batch_item (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id    BIGINT       NOT NULL,
    incident_id BIGINT       NOT NULL,
    position    INT          NOT NULL,
    finding_key VARCHAR(100) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ops_signal_batch_item (batch_id, incident_id),
    KEY idx_ops_signal_batch_item_incident (incident_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 8. 每条业务线的信号配置：判定与分发的全部参数，表内为空时取 application*.yml 的全局默认
CREATE TABLE ops_patrol_signal_config (
    id                       BIGINT       NOT NULL AUTO_INCREMENT,
    business_line_code       VARCHAR(32)  NOT NULL,
    environment_code         VARCHAR(64)  NOT NULL,
    enabled                  TINYINT      NOT NULL DEFAULT 0,
    agent_id                 VARCHAR(36)  NULL,
    direct_notify_enabled    TINYINT      NOT NULL DEFAULT 0,
    hard_signal_types        VARCHAR(255) NULL,
    new_window_hours         INT          NULL,
    spike_window_minutes     INT          NULL,
    spike_threshold          INT          NULL,
    recurrent_quiet_days     INT          NULL,
    chronic_days             INT          NULL,
    chronic_stable_ratio     INT          NULL,
    stop_minutes             INT          NULL,
    batch_window_seconds     INT          NULL,
    batch_size               INT          NULL,
    line_slots               INT          NULL,
    redispatch_minutes       INT          NULL,
    shift_hours              INT          NULL,
    shift_max_batches        INT          NULL,
    backlog_threshold        INT          NULL,
    fallback_minutes         INT          NULL,
    remark                   VARCHAR(500) NULL,
    created_by               VARCHAR(100) NULL,
    updated_by               VARCHAR(100) NULL,
    created_at               DATETIME     NOT NULL,
    updated_at               DATETIME     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ops_patrol_signal_config (business_line_code, environment_code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 9. 归并任务的水位
CREATE TABLE ops_signal_cursor (
    name       VARCHAR(64) NOT NULL,
    last_id    BIGINT      NOT NULL DEFAULT 0,
    updated_at DATETIME    NOT NULL,
    PRIMARY KEY (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 10. 巡检任务记录：阶段 2 的信号任务以批次为单位，阶段 3 纳入定时与即时派发
CREATE TABLE ops_patrol_task (
    id                   BIGINT       NOT NULL AUTO_INCREMENT,
    task_no              VARCHAR(32)  NOT NULL,
    trigger_type         VARCHAR(16)  NOT NULL,
    business_line_code   VARCHAR(32)  NOT NULL,
    environment_code     VARCHAR(64)  NOT NULL,
    service_name         VARCHAR(128) NULL,
    window_start         DATETIME     NULL,
    window_end           DATETIME     NULL,
    required_checks_json VARCHAR(4000) NULL,
    due_at               DATETIME     NULL,
    agent_id             VARCHAR(36)  NULL,
    batch_id             BIGINT       NULL,
    status               VARCHAR(16)  NOT NULL,
    missing_json         VARCHAR(2000) NULL,
    run_id               VARCHAR(36)  NULL,
    report_id            VARCHAR(36)  NULL,
    created_at           DATETIME     NOT NULL,
    started_at           DATETIME     NULL,
    ended_at             DATETIME     NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ops_patrol_task_no (task_no),
    KEY idx_ops_patrol_task_line (business_line_code, environment_code, trigger_type, created_at),
    KEY idx_ops_patrol_task_batch (batch_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
