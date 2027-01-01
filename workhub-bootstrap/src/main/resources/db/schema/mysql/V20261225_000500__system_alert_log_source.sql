-- REQ-ac608c0d：系统预警采集的日志来源可选 ELK 或华为云 LTS。来源类型按「关注业务线」范围保存，存量范围全部是 ELK。
-- LTS 的日志流单独存一张表，不占用索引模式列：改回 ELK 时原来的索引模式还在。不触发采集、不回填事件。
ALTER TABLE ops_system_alert_scope
    ADD COLUMN source_type VARCHAR(16) NOT NULL DEFAULT 'ELK';
ALTER TABLE ops_system_alert_scope
    ADD CONSTRAINT chk_ops_system_alert_scope_source CHECK (source_type IN ('ELK', 'LTS'));

CREATE TABLE IF NOT EXISTS `ops_system_alert_scope_stream` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `scope_id` BIGINT NOT NULL,
  `log_group_id` VARCHAR(64) NOT NULL,
  `log_stream_id` VARCHAR(64) NOT NULL,
  `sort_order` INT NOT NULL DEFAULT 0,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ops_alert_scope_stream` (`scope_id`, `log_group_id`, `log_stream_id`),
  KEY `idx_ops_alert_scope_stream_order` (`scope_id`, `sort_order`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 巡检信号来源的编码是固定身份，不改；只把仍是种子值的显示名改成中性的（日志来源现在可以是 ELK 或 LTS），用户改过名字的行不覆盖。
UPDATE ops_signal_source
SET source_name = '错误日志（系统预警采集）',
    description = '每分钟采集一次，未完成区间每 10 秒续读；由系统预警采集任务写入，日志来源可为 ELK 或华为云 LTS，不经统一入口',
    updated_at = NOW()
WHERE source_code = 'ELK' AND source_name = 'ELK 错误日志';
