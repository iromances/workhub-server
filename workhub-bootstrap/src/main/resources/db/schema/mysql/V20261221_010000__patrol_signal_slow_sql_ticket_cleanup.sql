-- REQ-8537152e v1.15：删除还没开始任何环节的慢 SQL 工单，随应用启动执行。
-- v1.11 的迁移（V20261220_220000）删了存量的慢 SQL 事件及其关联数据，工单当时留给一次性维护命令删
-- （那条迁移的注释里写的 SlowSqlTicketCleanupCli）。需求发起人指示改成启动时自动执行，工单的清理因此改进这条迁移，命令去掉。
-- 怎么认工单：v1.11 的迁移之后，慢 SQL 的原始行上还挂着事件的，都是混了错误日志的事件留下的。所以类别为 SLOW_SQL、
-- 指纹还在、事件已清空的原始行，就是已经删掉的慢 SQL 事件的指纹；工单的业务线与签名等于其中某一行的业务线与指纹，就是慢 SQL 工单。
-- 只删没动过的（判据同 v1.11）：状态仍是待开发；没有开发、验收、上线检查的会话；流转日志只有建单那一条；
-- 没有复查记录、回流提议，也没有协作平台的交接记录。动过的工单留下，由人按原流程处理。
-- 第 2、3 条删的是第 1 条删完工单之后找不到工单的流转日志与回执。系统里没有删工单的路径，正常情况下原本不会有这样的行；
-- 两条都带着「有慢 SQL 指纹」的条件，所以没有归并过慢 SQL 的环境里三条都是空操作，可以随发布执行。
-- 单表 DELETE 的子查询里不再读正在删的那张表（MySQL 不允许），所以工单的判据只在第 1 条里写一次。
-- 不动：动过的慢 SQL 工单；别的签名的工单；混了错误日志的事件的工单；站内通知；数字员工的会话、轮次与报告。
-- 带条件的写入，可重复执行；不改表结构。删掉的行无法恢复，要留底须在执行之前按 T-31 的查询导出。

-- 1. 没动过的慢 SQL 工单
DELETE FROM pm_iteration_ticket
 WHERE status = 'PENDING_DEV'
   AND dev_conversation_id IS NULL
   AND acceptance_conversation_id IS NULL
   AND release_check_conversation_id IS NULL
   AND EXISTS (
     SELECT 1 FROM ops_system_alert_event e
      WHERE e.event_category = 'SLOW_SQL'
        AND e.fingerprint IS NOT NULL
        AND e.incident_id IS NULL
        AND e.business_line_code = pm_iteration_ticket.business_line_code
        AND e.fingerprint = pm_iteration_ticket.signature
   )
   AND NOT EXISTS (
     SELECT 1 FROM pm_iteration_ticket_log l
      WHERE l.ticket_id = pm_iteration_ticket.id
        AND l.action_type <> 'CREATE'
   )
   AND NOT EXISTS (SELECT 1 FROM ops_ticket_recheck r WHERE r.ticket_id = pm_iteration_ticket.id)
   AND NOT EXISTS (SELECT 1 FROM ops_patrol_required_check c WHERE c.source_ticket_id = pm_iteration_ticket.id)
   AND NOT EXISTS (
     SELECT 1 FROM pm_collab_handoff h
      WHERE CAST(h.ticket_id AS DECIMAL(32, 0)) = pm_iteration_ticket.id
   );

-- 2. 它们的流转日志：工单删了之后找不到工单的日志
DELETE FROM pm_iteration_ticket_log
 WHERE EXISTS (
     SELECT 1 FROM ops_system_alert_event e
      WHERE e.event_category = 'SLOW_SQL'
        AND e.fingerprint IS NOT NULL
        AND e.incident_id IS NULL
   )
   AND NOT EXISTS (SELECT 1 FROM pm_iteration_ticket t WHERE t.id = pm_iteration_ticket_log.ticket_id);

-- 3. 它们的回执
DELETE FROM pm_collab_disposition
 WHERE EXISTS (
     SELECT 1 FROM ops_system_alert_event e
      WHERE e.event_category = 'SLOW_SQL'
        AND e.fingerprint IS NOT NULL
        AND e.incident_id IS NULL
   )
   AND ticket_id IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM pm_iteration_ticket t WHERE t.id = pm_collab_disposition.ticket_id);
