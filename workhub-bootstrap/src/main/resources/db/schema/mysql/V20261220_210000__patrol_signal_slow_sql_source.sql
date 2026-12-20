-- REQ-8537152e v1.9：慢 SQL 不参与巡检。
-- 系统预警的采集按过滤规则把日志分两类写入 ops_system_alert_event：event_category 为 SYSTEM_ERROR 或 SLOW_SQL，source_type 都是 ELK；
-- 阶段 2 只登记了「ELK 错误日志」一个来源，慢 SQL 因此跟着错误日志一起被归并成事件、派人核实。
-- 这里把慢 SQL 登记为独立的内置信号源并默认停用：归并任务按来源的启用开关决定处理还是越过（ELK 来源里类别为 SLOW_SQL 的行算这个来源）。
-- 慢 SQL 仍由系统预警采集，留在「系统预警 → 慢 SQL」。带条件的定值写入，可重复执行；不改表结构。

INSERT INTO ops_signal_source (source_code, source_name, signal_type, collect_mode, default_interval_seconds, enabled, description, created_at, updated_at)
SELECT * FROM (
  SELECT 'ELK_SLOW_SQL' AS source_code, '慢 SQL' AS source_name, 'LOG' AS signal_type, 'SCHEDULED' AS collect_mode, 60 AS default_interval_seconds, 0 AS enabled,
         '系统预警的过滤规则归入「慢 SQL」的日志，由 ElkAlertCollectJob 写入、不经统一入口；默认停用，即不参与巡检，只留在「系统预警 → 慢 SQL」。启用后下一轮归并生效' AS description,
         NOW() AS created_at, NOW() AS updated_at
) AS s
WHERE NOT EXISTS (
  SELECT 1 FROM ops_signal_source existing WHERE existing.source_code = s.source_code
);
