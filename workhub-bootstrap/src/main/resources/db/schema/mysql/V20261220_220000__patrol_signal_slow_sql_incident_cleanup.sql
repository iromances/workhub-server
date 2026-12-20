-- REQ-8537152e v1.11：删除存量的慢 SQL 事件及其关联数据。
-- v1.9 把慢 SQL 登记为默认停用的内置信号源，此后新入库的慢 SQL 不再归并；在此之前由慢 SQL 归并成的事件留在表里
-- （Design §13.2 的「存量」）。需求发起人指示把它们从信号事件里删掉，关联数据一并删，物理删除（T-27）。
-- 范围是「信号功能为慢 SQL 产生过的数据」：在没有跑过信号功能的环境里每条语句都是空操作，所以可以随发布执行。
-- 事件行上的来源仍是 ELK，不能按来源删。这里按原始行回填的事件识别：ops_system_alert_event 里类别为 SLOW_SQL 的行所指向的事件，
-- 且这个事件名下的原始行都是慢 SQL；混了错误日志的事件及其关联数据不动。
-- 随事件一起删除：指纹字典里对应的条目；批次里指向这些事件的明细；删完明细后一个事件都不剩的批次（只核实过慢 SQL 的批次）及其巡检任务。
-- 不动：核实过别的类别的事件的批次（事件数按剩余明细重算）；慢 SQL 的原始行（它们是系统预警的数据，只清掉挂的事件，
-- 要删用系统预警自带的清理功能）；数字员工的会话、轮次与报告（值班会话按业务线共用）；工单及其日志、复查与回执
-- （还没开始任何环节的慢 SQL 工单由一次性维护命令 SlowSqlTicketCleanupCli 删，它靠原始行上留下的指纹认工单）。
-- 带条件的写入，可重复执行；不改表结构。

-- 1. 批次里指向慢 SQL 事件的明细
DELETE FROM ops_signal_batch_item
 WHERE incident_id IN (
   SELECT slow.incident_id FROM (
     SELECT e.incident_id
       FROM ops_system_alert_event e
      WHERE e.incident_id IS NOT NULL
      GROUP BY e.incident_id
     HAVING SUM(CASE WHEN e.event_category = 'SLOW_SQL' THEN 1 ELSE 0 END) = COUNT(*)
   ) slow
 );

-- 2. 核实过别的类别的事件的批次：事件数按剩余明细重算
UPDATE ops_signal_batch b
   SET b.incident_count = (SELECT COUNT(*) FROM ops_signal_batch_item i WHERE i.batch_id = b.id)
 WHERE b.incident_count <> (SELECT COUNT(*) FROM ops_signal_batch_item i WHERE i.batch_id = b.id);

-- 3. 只核实过慢 SQL 的批次（上一步之后一个明细都不剩的）的巡检任务
DELETE FROM ops_patrol_task
 WHERE batch_id IN (
   SELECT b.id FROM ops_signal_batch b
    WHERE NOT EXISTS (SELECT 1 FROM ops_signal_batch_item i WHERE i.batch_id = b.id)
 );

-- 4. 只核实过慢 SQL 的批次
DELETE FROM ops_signal_batch
 WHERE NOT EXISTS (SELECT 1 FROM ops_signal_batch_item i WHERE i.batch_id = ops_signal_batch.id);

-- 5. 指纹字典里这些事件的条目（同业务线、同环境、同服务、同指纹）
DELETE FROM ops_signal_fingerprint
 WHERE EXISTS (
   SELECT 1 FROM (
     SELECT i.business_line_code, i.environment_code, i.service_name, i.fingerprint
       FROM ops_signal_incident i
      WHERE i.id IN (
        SELECT slow.incident_id FROM (
          SELECT e.incident_id
            FROM ops_system_alert_event e
           WHERE e.incident_id IS NOT NULL
           GROUP BY e.incident_id
          HAVING SUM(CASE WHEN e.event_category = 'SLOW_SQL' THEN 1 ELSE 0 END) = COUNT(*)
        ) slow
      )
   ) d
    WHERE d.business_line_code = ops_signal_fingerprint.business_line_code
      AND d.environment_code = ops_signal_fingerprint.environment_code
      AND d.service_name = ops_signal_fingerprint.service_name
      AND d.fingerprint = ops_signal_fingerprint.fingerprint
 );

-- 6. 慢 SQL 事件
DELETE FROM ops_signal_incident
 WHERE id IN (
   SELECT slow.incident_id FROM (
     SELECT e.incident_id
       FROM ops_system_alert_event e
      WHERE e.incident_id IS NOT NULL
      GROUP BY e.incident_id
     HAVING SUM(CASE WHEN e.event_category = 'SLOW_SQL' THEN 1 ELSE 0 END) = COUNT(*)
   ) slow
 );

-- 7. 清掉慢 SQL 原始行上挂的事件（事件已经不在了的才清）。指纹留着：SlowSqlTicketCleanupCli 靠它认出慢 SQL 的工单
UPDATE ops_system_alert_event e
   SET e.incident_id = NULL
 WHERE e.event_category = 'SLOW_SQL'
   AND e.incident_id IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM ops_signal_incident i WHERE i.id = e.incident_id);
