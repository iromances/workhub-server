-- 仅存受控枚举、版本和脱敏的变更结果，不记录原卡片、地址、身份或认证材料。
CREATE TABLE pm_collab_peer_inspection (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  peer_id VARCHAR(36) NOT NULL,
  peer_version BIGINT NOT NULL,
  checked_at DATETIME(6) NOT NULL,
  protocol_ok BOOLEAN NOT NULL,
  address_ok BOOLEAN NOT NULL,
  tenant_ok BOOLEAN NOT NULL,
  skill_ok BOOLEAN NOT NULL,
  identity_ok BOOLEAN NOT NULL,
  card_version VARCHAR(32) NULL,
  accepted BOOLEAN NOT NULL,
  KEY idx_peer_inspection (peer_id,id)
);
