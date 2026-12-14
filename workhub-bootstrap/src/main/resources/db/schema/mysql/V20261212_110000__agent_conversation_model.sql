-- REQ-a94537c5：数字员工会话级模型与推理档位覆盖（空表示沿用员工或 AI 接入默认值）。记录类型按列位置映射，新列留在表尾。
ALTER TABLE pm_agent_conversation
    ADD COLUMN model VARCHAR(128) NULL;

ALTER TABLE pm_agent_conversation
    ADD COLUMN reasoning_level VARCHAR(32) NULL;
