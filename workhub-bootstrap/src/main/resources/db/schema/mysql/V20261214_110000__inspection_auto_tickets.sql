-- REQ-2c66af44 v2.2：巡检问题自动建单并挂到引入问题的开发人员
-- 报告问题行新增「问题引入人」结构（findings[].introducer 原样存为 JSON 文本：仓库、文件、行号、提交、提交时间、作者名、作者邮箱、关联需求、判定依据）
ALTER TABLE pm_agent_report_finding ADD COLUMN introducer_json LONGTEXT NULL;
