package cn.aslight.workhub.dao.ops;

import cn.aslight.workhub.model.ops.SystemAlertCollectionState;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface SystemAlertCollectionMapper {
    @Insert("""
        INSERT IGNORE INTO ops_system_alert_collection_state(scope_id,window_id,definition_json,definition_hash,from_time,to_time,
          status,issue_count,page_number,version,updated_at)
        VALUES(#{scopeId},#{windowId},#{definitionJson},#{definitionHash},#{fromTime},#{toTime},'ACTIVE',0,0,0,#{updatedAt})
        """) int ensure(SystemAlertCollectionState value);
    @Select("SELECT * FROM ops_system_alert_collection_state WHERE scope_id=#{id} FOR UPDATE")
    SystemAlertCollectionState lock(Long id);
    @Select("SELECT * FROM ops_system_alert_collection_state WHERE scope_id=#{id}")
    SystemAlertCollectionState find(Long id);
    @Select("""
        SELECT c.scope_id FROM ops_system_alert_collection_state c JOIN ops_system_alert_scope s ON s.id=c.scope_id AND s.enabled=1
        WHERE c.status IN ('ACTIVE','ERROR') AND (c.owner_token IS NULL OR c.lease_until<=#{now})
        ORDER BY c.updated_at,c.scope_id LIMIT 100
        """) List<Long> pending(LocalDateTime now);
    @Update("""
        UPDATE ops_system_alert_collection_state SET window_id=#{windowId},definition_json=#{definitionJson},definition_hash=#{definitionHash},
          from_time=#{fromTime},to_time=#{toTime},position_json=#{positionJson},latest_occurred_at=#{latestOccurredAt},covered_until=#{coveredUntil},
          status=#{status},owner_token=#{ownerToken},lease_until=#{leaseUntil},issue_count=#{issueCount},page_number=#{pageNumber},
          consecutive_failures=#{consecutiveFailures},last_failure_message=#{lastFailureMessage},read_down_to=#{readDownTo},
          version=version+1,updated_at=#{updatedAt}
        WHERE scope_id=#{scopeId} AND version=#{version}
        """) int update(SystemAlertCollectionState value);
    @Insert("""
        INSERT INTO ops_system_alert_collection_page(id,scope_id,window_id,page_number,definition_hash,from_time,to_time,
          complete,receipt_json,receipt_hash,created_at)
        VALUES(#{id},#{scopeId},#{windowId},#{pageNumber},#{definitionHash},#{fromTime},#{toTime},#{complete},#{receiptJson},#{receiptHash},#{createdAt})
        """) int insertPage(Page value);
    // 旧表和分区表共用同一列清单。partition_date 默认取固定 to_time 的 UTC 日期，不参与证据序列化。
    String PAGE_SELECT = "SELECT id,scope_id,window_id,page_number,definition_hash,from_time,to_time,"
            + "complete,receipt_json,receipt_hash,created_at FROM ops_system_alert_collection_page ";
    @Select(PAGE_SELECT + "WHERE window_id=#{id} ORDER BY page_number")
    List<Page> pages(String id);
    @Select(PAGE_SELECT + """
        WHERE scope_id=#{scopeId} AND complete=1
          AND from_time<=#{from} AND to_time>=#{to}
        ORDER BY CASE WHEN window_id=#{preferredWindow} THEN 0 ELSE 1 END,to_time DESC,created_at DESC,id DESC LIMIT 1
        """)
    Page covering(@Param("scopeId") Long scopeId,@Param("from") LocalDateTime from,@Param("to") LocalDateTime to,
            @Param("preferredWindow") String preferredWindow);
    @Select(PAGE_SELECT + "WHERE scope_id=#{id} AND complete=1 ORDER BY to_time DESC,created_at DESC,id DESC LIMIT 1")
    Page latestComplete(Long id);
    @Select("SELECT COALESCE(SUM(OCTET_LENGTH(receipt_json)),0) FROM ops_system_alert_collection_page WHERE window_id=#{id}")
    long receiptBytes(String id);
    @Select(PAGE_SELECT + "WHERE window_id=#{id} ORDER BY page_number LIMIT #{limit}")
    List<Page> boundedPages(@Param("id") String id,@Param("limit") int limit);
    record Page(String id, Long scopeId, String windowId, long pageNumber, String definitionHash, LocalDateTime fromTime,
        LocalDateTime toTime, boolean complete, String receiptJson, String receiptHash, LocalDateTime createdAt) { }
}
