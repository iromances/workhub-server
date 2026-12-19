-- REQ-8537152e 联调修正：把「例外已回报」与「例外已检查」分开记。
-- 此前 exception_reported_at 同时承担两个意思：真的向巡检负责人发出了回报，以及检查过但无需回报或发不出。任务表的「例外回报」列因此会把正常交了报告的任务显示成「已回报」。
-- 1. ops_patrol_task 新增 exception_checked_at：例外的检查做完了的时间（回报了、无需回报、没有可用的负责人或汇报到了上限），之后的对账轮次不再看这个任务。
-- 2. exception_reported_at 从此只在真的发出回报时写。已有的行按原值回填「已检查」，不改「已回报」的值。
-- 只新增可空列，不删表、不删列、不改既有列。

ALTER TABLE ops_patrol_task ADD COLUMN exception_checked_at DATETIME NULL;

UPDATE ops_patrol_task SET exception_checked_at = exception_reported_at WHERE exception_reported_at IS NOT NULL;
