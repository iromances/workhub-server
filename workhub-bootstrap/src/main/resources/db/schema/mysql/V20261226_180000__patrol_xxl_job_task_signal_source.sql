-- REQ-c7c6b289：xxl-job 任务失败按任务进信号事件。
-- 整库状态来源 XXL_JOB 只在一条服务监测配置的状态翻转时出一个事件：一条业务线里多个系统的许多任务共用一个状态，
-- 事件里没有系统和任务；状态判定看最近 7 天，首次翻红后别的任务再失败也不再触发。
-- 这里停用它，改由任务失败采集（OPS_XXL_JOB_SIGNAL_COLLECT、OPS_XXL_JOB_FAILURE_MONITOR）按任务、按异常写入日志类信号。
-- 第一段登记任务失败的日志类来源并默认启用；第二段停用整库状态来源。都是带条件的定值写入，可重复执行；不改表结构。
-- 历史的整库状态事件、批次与巡检任务不删。要恢复整库信号：在信号源页启用 XXL_JOB、停用 XXL_JOB_TASK。

INSERT INTO ops_signal_source (source_code, source_name, signal_type, collect_mode, default_interval_seconds, enabled, description, created_at, updated_at)
SELECT * FROM (
  SELECT 'XXL_JOB_TASK' AS source_code, 'xxljob 任务失败' AS source_name, 'LOG' AS signal_type, 'SCHEDULED' AS collect_mode, 60 AS default_interval_seconds, 1 AS enabled,
         'xxl-job 每条失败的执行日志（执行失败、调度失败）经统一入口写入，另有卡死与静默任务；归并按「系统 × 任务 × 异常」成事件，不直通通报。停用后采集不写入、水位不前进' AS description,
         NOW() AS created_at, NOW() AS updated_at
) AS s
WHERE NOT EXISTS (
  SELECT 1 FROM ops_signal_source existing WHERE existing.source_code = s.source_code
);

UPDATE ops_signal_source
   SET enabled = 0, updated_at = NOW()
 WHERE source_code = 'XXL_JOB' AND enabled = 1;
