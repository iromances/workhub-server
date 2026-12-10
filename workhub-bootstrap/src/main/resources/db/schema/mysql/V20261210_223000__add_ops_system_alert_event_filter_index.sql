-- REQ-08f7650f：系统预警页默认筛选（环境 + 级别 + 事件类别）的总数与分页只走此覆盖索引；列顺序决定覆盖范围，不要调整。
ALTER TABLE `ops_system_alert_event`
  ADD KEY `idx_ops_system_alert_event_env_level_category_time` (`environment_code`, `log_level`, `event_category`, `occurred_at`);
