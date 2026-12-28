-- 本文件是分段操作模板。按 README 先建立保留窗口清单，再从头回填。两轮分别使用独立游标。
-- 只在同一维护会话操作。READ COMMITTED 配合 ROW binlog，避免回填时对源表施加长时间范围锁。
SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED;
SET SESSION innodb_lock_wait_timeout = 2;
SET SESSION lock_wait_timeout = 2;
SET @cutoff = UTC_TIMESTAMP(6) - INTERVAL 7 DAY;
SET @cursor_id = '';
SELECT MAX(id) INTO @stop_id FROM ops_system_alert_collection_page;

-- A. 元数据清单。重复 A1 至 A3，直到 @batch_end 为空。每批自动提交。不要在循环中重置游标。
-- A1
SELECT MAX(id) INTO @batch_end FROM
    (SELECT id FROM ops_system_alert_collection_page FORCE INDEX(PRIMARY)
     WHERE id > @cursor_id AND id <= @stop_id ORDER BY id LIMIT 500) batch;
-- A2. 仅一个窗口的任一页满足条件时，第二轮也会复制其余所有页。未知范围一律保留。
INSERT INTO wh_receipt_move_keep(scope_id,window_id)
SELECT DISTINCT p.scope_id,p.window_id FROM ops_system_alert_collection_page p FORCE INDEX(PRIMARY)
LEFT JOIN wh_receipt_move_scope m ON m.scope_id=p.scope_id
LEFT JOIN wh_receipt_move_keep k ON k.scope_id=p.scope_id AND k.window_id=p.window_id
WHERE p.id > @cursor_id AND p.id <= @batch_end AND k.window_id IS NULL
  AND (p.created_at >= @cutoff OR p.to_time >= @cutoff OR m.scope_id IS NULL
       OR (m.protect_scope=1 AND p.complete=1));
-- A3. 仅 A2 成功才推进
SELECT @cursor_id, @batch_end, @stop_id;
SET @cursor_id = @batch_end;

-- B. A 全部完成后仅重置一次，不改变 @cutoff 和 @stop_id。
SET @cursor_id = '';
-- B1. 重复 B1 至 B4，直到 @batch_end 为空。首批 20 行，监控后调整。
SELECT MAX(id) INTO @batch_end FROM
    (SELECT id FROM ops_system_alert_collection_page FORCE INDEX(PRIMARY)
     WHERE id > @cursor_id AND id <= @stop_id ORDER BY id LIMIT 20) batch;
-- B2. 仅补缺失记录，不覆盖镜像行，冲突即停止。
INSERT INTO ops_system_alert_collection_page_next
(id,scope_id,window_id,page_number,definition_hash,from_time,to_time,complete,receipt_json,receipt_hash,created_at)
SELECT p.id,p.scope_id,p.window_id,p.page_number,p.definition_hash,p.from_time,p.to_time,
       p.complete,p.receipt_json,p.receipt_hash,p.created_at
FROM ops_system_alert_collection_page p FORCE INDEX(PRIMARY)
JOIN wh_receipt_move_keep k ON k.scope_id=p.scope_id AND k.window_id=p.window_id
LEFT JOIN ops_system_alert_collection_page_next n ON n.id=p.id AND n.partition_date=DATE(p.to_time)
WHERE p.id > @cursor_id AND p.id <= @batch_end AND n.id IS NULL;
-- B3. 仅 mismatch=0 才可继续。比较原始正文与所有业务字段。
SELECT COUNT(*) AS mismatch FROM ops_system_alert_collection_page p FORCE INDEX(PRIMARY)
JOIN wh_receipt_move_keep k ON k.scope_id=p.scope_id AND k.window_id=p.window_id
LEFT JOIN ops_system_alert_collection_page_next n ON n.id=p.id AND n.partition_date=DATE(p.to_time)
WHERE p.id > @cursor_id AND p.id <= @batch_end AND
    (n.id IS NULL OR n.scope_id<>p.scope_id OR n.window_id<>p.window_id OR n.page_number<>p.page_number
    OR n.definition_hash<>p.definition_hash OR n.from_time<>p.from_time OR n.to_time<>p.to_time
    OR n.complete<>p.complete OR n.created_at<>p.created_at OR n.receipt_hash<>p.receipt_hash
    OR CAST(n.receipt_json AS BINARY)<>CAST(p.receipt_json AS BINARY));
-- B4
SELECT @cursor_id, @batch_end, @stop_id;
SET @cursor_id = @batch_end;
