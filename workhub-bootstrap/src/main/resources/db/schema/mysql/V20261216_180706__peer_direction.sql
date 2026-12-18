-- 已登记的连接维持原双向协议，变更须重新核验和复核。
ALTER TABLE pm_collab_peer
  ADD COLUMN flow_mode VARCHAR(8) NOT NULL DEFAULT 'BOTH' INVISIBLE,
  ADD COLUMN pending_mode VARCHAR(8) NULL INVISIBLE;
