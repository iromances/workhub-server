-- 手工维护，严禁作为启动迁移。确认当前库、备份、磁盘余量和对象名均符合 README 后逐段执行，遇错停止。
-- 先执行 SELECT DATABASE(), @@innodb_file_per_table，确认业务库名且独立表空间已启用。
SET SESSION lock_wait_timeout = 2;
CREATE TABLE ops_system_alert_collection_page_next LIKE ops_system_alert_collection_page;

SET @receipt_first = DATE_SUB(UTC_DATE(), INTERVAL 7 DAY);
SET @receipt_last = LAST_DAY(DATE_ADD(UTC_DATE(), INTERVAL 1 MONTH));
WITH RECURSIVE days_to_create(d, definitions) AS (
    SELECT CAST(@receipt_first AS DATE), CAST('' AS CHAR(8192))
    UNION ALL
    SELECT DATE_ADD(d, INTERVAL 1 DAY),
           CONCAT(definitions, IF(definitions = '', '', ','),
                  'PARTITION p', DATE_FORMAT(d, '%Y%m%d'),
                  ' VALUES LESS THAN (''', DATE_ADD(d, INTERVAL 1 DAY), ''')')
    FROM days_to_create WHERE d <= @receipt_last
)
SELECT definitions INTO @receipt_partitions FROM days_to_create WHERE d > @receipt_last;

SET @receipt_ddl = CONCAT(
    'ALTER TABLE ops_system_alert_collection_page_next ',
    'ADD COLUMN partition_date DATE NOT NULL DEFAULT (DATE(to_time)), ',
    'DROP PRIMARY KEY, ADD PRIMARY KEY (id, partition_date), ',
    'DROP INDEX uk_alert_collection_page, ',
    'ADD UNIQUE KEY uk_alert_collection_page (window_id, page_number, partition_date), ',
    'ADD INDEX idx_receipt_end (scope_id, complete, to_time, created_at, id, window_id, page_number), ',
    'ADD INDEX idx_receipt_window (partition_date, scope_id, window_id, created_at, to_time, complete, page_number) ',
    'PARTITION BY RANGE COLUMNS(partition_date) (', @receipt_partitions, ')'
);
PREPARE receipt_ddl FROM @receipt_ddl;
EXECUTE receipt_ddl;
DEALLOCATE PREPARE receipt_ddl;

SELECT COUNT(*) AS day_count, MIN(partition_name) AS first_day, MAX(partition_name) AS last_day
FROM information_schema.partitions
WHERE table_schema = DATABASE() AND table_name = 'ops_system_alert_collection_page_next';

-- 仅限迁移期间的元数据清单。无回执正文、无凭据。protect_scope=1 表示保守保留该范围的所有已完成窗口。
CREATE TABLE wh_receipt_move_scope (
    scope_id BIGINT PRIMARY KEY,
    protect_scope TINYINT NOT NULL DEFAULT 1
) ENGINE=InnoDB;
CREATE TABLE wh_receipt_move_keep (
    scope_id BIGINT NOT NULL,
    window_id VARCHAR(36) NOT NULL,
    PRIMARY KEY(scope_id, window_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
