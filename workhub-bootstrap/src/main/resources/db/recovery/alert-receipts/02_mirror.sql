-- 手工执行，先核对影子表、分区边界、磁盘余量和触发器权限。短连接，仅用于本次维护。
SET SESSION lock_wait_timeout = 2;
-- 在启用镜像前先固定正在使用的窗口及同一结束时间的续读前身。
INSERT INTO wh_receipt_move_keep(scope_id, window_id)
SELECT DISTINCT p.scope_id, p.window_id
FROM ops_system_alert_collection_state s JOIN ops_system_alert_collection_page p
ON p.scope_id=s.scope_id AND p.to_time=s.to_time;
INSERT INTO wh_receipt_move_scope(scope_id)
SELECT scope_id FROM ops_system_alert_collection_state;

-- 原表回执只追加。镜像失败将使原页事务一同回滚，必须监控失败率并按 README 及时撤销。
CREATE TRIGGER wh_receipt_mirror_ai AFTER INSERT ON ops_system_alert_collection_page
FOR EACH ROW INSERT INTO ops_system_alert_collection_page_next
(id,scope_id,window_id,page_number,definition_hash,from_time,to_time,complete,receipt_json,receipt_hash,created_at)
VALUES (NEW.id,NEW.scope_id,NEW.window_id,NEW.page_number,NEW.definition_hash,NEW.from_time,
        NEW.to_time,NEW.complete,NEW.receipt_json,NEW.receipt_hash,NEW.created_at);
