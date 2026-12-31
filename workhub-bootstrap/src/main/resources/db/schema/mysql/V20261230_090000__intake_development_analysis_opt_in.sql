-- 在开始澄清时记录本轮选择。旧单不自动发起任务拆解，历史原始字段保留。
ALTER TABLE pm_intake_record
    ADD COLUMN ai_development_analysis_enabled TINYINT(1) NOT NULL DEFAULT 0
    COMMENT '人工确认澄清完成后自动分析研发任务';
