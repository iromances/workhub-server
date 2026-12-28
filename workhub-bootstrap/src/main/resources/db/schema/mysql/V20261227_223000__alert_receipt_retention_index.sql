-- 按范围和窗口扫描清理资格，避免逐页回表读取 LONGTEXT。InnoDB 二级索引已包含主键 id。
CREATE INDEX idx_alert_receipt_retention
    ON ops_system_alert_collection_page (scope_id, window_id, created_at, to_time, complete, page_number);
