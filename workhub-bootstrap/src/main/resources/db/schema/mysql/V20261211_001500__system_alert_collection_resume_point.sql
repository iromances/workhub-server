-- REQ-20763a6c：系统预警采集的续读位置（本窗口已提交的页里最旧一条日志的时间）。记录类型按列位置映射，新列必须留在表尾，不要指定插入位置。
ALTER TABLE ops_system_alert_collection_state
    ADD COLUMN read_down_to DATETIME(6) NULL;
