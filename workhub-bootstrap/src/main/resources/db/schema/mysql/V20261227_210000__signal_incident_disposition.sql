-- 标噪声是处置方式，保留字典和操作记录。
ALTER TABLE ops_signal_incident ADD COLUMN disposition VARCHAR(16) NULL;
UPDATE ops_signal_incident
   SET status = 'STOPPED', disposition = 'NOISE', stopped_at = dismissed_at,
       stopped_by = dismissed_by, stop_reason = LEFT(dismiss_reason, 1000),
       active_key = id, pending_dispatch = 0, pending_since = NULL, next_dispatch_at = NULL, current_batch_id = NULL
 WHERE status = 'DISMISSED';
UPDATE ops_signal_incident
   SET disposition = CASE
       WHEN stop_reason = '第三方日志核实通过' AND stopped_by = 'system' THEN 'VERIFIED'
       WHEN stop_reason = '达到该日志来源的静默时长' AND stopped_by = 'system' THEN 'SILENCE'
       WHEN source_code IN ('ELK','ELK_SLOW_SQL') AND stop_reason LIKE '工单 %' THEN 'TICKET'
       WHEN source_code IN ('ELK','ELK_SLOW_SQL') THEN 'MANUAL'
       WHEN stopped_by = 'system' THEN 'AUTO'
       ELSE NULL END
 WHERE status = 'STOPPED' AND disposition IS NULL AND stopped_at IS NOT NULL AND stop_reason IS NOT NULL;
