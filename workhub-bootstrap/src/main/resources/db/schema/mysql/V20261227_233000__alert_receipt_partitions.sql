-- REQ-4caf01c5：只初始化空表。非空表保留原读写路径，按 db/recovery/alert-receipts 手工切换。
-- 一条原子 DDL 追加分区键并覆盖最近七天至下个自然月末。旧版仍按原列清单插入。
SET @receipt_empty = NOT EXISTS (SELECT 1 FROM ops_system_alert_collection_page LIMIT 1)
    AND NOT EXISTS (SELECT 1 FROM information_schema.partitions
        WHERE table_schema = DATABASE() AND table_name = 'ops_system_alert_collection_page'
          AND partition_name IS NOT NULL);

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

SET @receipt_ddl = IF(@receipt_empty, CONCAT(
    'ALTER TABLE ops_system_alert_collection_page ',
    'ADD COLUMN partition_date DATE NOT NULL DEFAULT (DATE(to_time)), ',
    'DROP PRIMARY KEY, ADD PRIMARY KEY (id, partition_date), ',
    'DROP INDEX uk_alert_collection_page, ',
    'ADD UNIQUE KEY uk_alert_collection_page (window_id, page_number, partition_date), ',
    'ADD INDEX idx_receipt_end (scope_id, complete, to_time, created_at, id, window_id, page_number), ',
    'ADD INDEX idx_receipt_window (partition_date, scope_id, window_id, created_at, to_time, complete, page_number) ',
    'PARTITION BY RANGE COLUMNS(partition_date) (', @receipt_partitions, ')'
), 'SELECT 1');
PREPARE receipt_ddl FROM @receipt_ddl;
EXECUTE receipt_ddl;
DEALLOCATE PREPARE receipt_ddl;
