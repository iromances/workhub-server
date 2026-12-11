-- REQ-c051a911：订正 V20261210_233000 的数据搬迁结果。
-- 职责执行任务规格里的 webhookUrl / objective 为 JSON null 时，MySQL 的 JSON_UNQUOTE(JSON_EXTRACT(...)) 得到的是
-- 四个字符的字符串 'null'，而不是空值，搬迁后会被当成“已配置预警地址 / 定时指令”。这里改回 NULL。
-- 幂等：只改恰好等于 'null' 的值；预警地址密文以 enc: 开头，定时指令不会只有这四个字符，不会误伤。
UPDATE pm_agent_definition SET alert_webhook = NULL WHERE alert_webhook = 'null';
UPDATE pm_agent_definition SET schedule_instruction = NULL WHERE schedule_instruction = 'null';
