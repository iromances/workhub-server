-- REQ-8537152e 缺陷修正：事件表 ops_signal_incident 的 window_counts 原为 VARCHAR(1000)，只放得下约 55 个分钟桶；
-- 归并却保留最近 24 小时的每分钟计数（SignalSupport.MINUTE_COUNT_RETENTION = 1440，最多 1441 个桶，约 26KB）。
-- 一个事件持续出现超过约 55 个不同的分钟后，归并累加时写入超长报错，整轮归并回滚，30 秒一次反复失败，所有业务线的信号都不再处理。
-- 把这一列加宽为 TEXT（65535 字节，放得下满一个保留周期的分钟桶）。只改列的类型，已有的值原样保留；可重复执行。

ALTER TABLE `ops_signal_incident` MODIFY COLUMN `window_counts` TEXT NULL;
