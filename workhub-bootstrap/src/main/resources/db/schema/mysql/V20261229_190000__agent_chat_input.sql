-- 同轮补充独立于问答消息对。结果与阻断标志复用 pm_agent_event 的唯一事件键。
CREATE TABLE IF NOT EXISTS pm_agent_chat_input (
  id VARCHAR(36) PRIMARY KEY,
  conversation_id VARCHAR(64) NOT NULL,
  run_id VARCHAR(64) NOT NULL,
  request_key VARCHAR(64) NOT NULL,
  ordinal INT NOT NULL,
  sender VARCHAR(128) NOT NULL,
  content TEXT NOT NULL,
  status VARCHAR(24) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  UNIQUE (conversation_id, request_key),
  UNIQUE (run_id, ordinal)
);
