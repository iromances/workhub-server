package cn.aslight.workhub.dao.ops;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** 只读采集进度。窗口搬迁只更新物理分区键，不改原始时间或证据正文。 */
@Mapper
public interface SystemAlertReceiptCleanupMapper {
    record Scope(long scopeId, String windowId, LocalDateTime toTime, String status) {}
    record End(String windowId, long pageNumber) {}
    record PageProof(String id, long pageNumber, String receiptHash) {}
    record Window(long scopeId, String windowId, long pages, LocalDateTime lastWritten,
                  LocalDateTime toTime, int completed, long lastPage) {}

    @Select("SELECT scope_id, window_id, to_time, status FROM ops_system_alert_collection_state")
    List<Scope> scopes();

    // 与采集 owned()/claim() 争用同一行。只对分区内已经完成的范围加锁，冲突直接放弃维护。
    @Select("""
            SELECT scope_id, window_id, to_time, status FROM ops_system_alert_collection_state
            WHERE scope_id = #{scopeId} FOR UPDATE NOWAIT
            """)
    Scope guard(long scopeId);

    @Select("""
            <script>
            SELECT window_id, page_number FROM ops_system_alert_collection_page
            WHERE scope_id = #{scopeId} AND complete = 1
            <if test="cutoff != null">
                AND created_at &lt; #{cutoff} AND to_time &lt; #{cutoff} AND page_number &lt;= #{maxPages}
            </if>
            ORDER BY to_time DESC, created_at DESC, id DESC LIMIT #{limit}
            </script>
            """)
    @Options(timeout = 15)
    List<End> recentEnds(@Param("scopeId") long scopeId, @Param("cutoff") LocalDateTime cutoff,
                         @Param("maxPages") int maxPages, @Param("limit") int limit);

    // 使用真实分区上下界。最早的 RANGE 分区同时接收比首日更早的存量窗口。
    @Select("""
            SELECT scope_id, window_id, COUNT(*) AS pages, MAX(created_at) AS last_written,
                   MAX(to_time) AS to_time, MAX(complete) AS completed, MAX(page_number) AS last_page
            FROM ops_system_alert_collection_page
            WHERE partition_date >= #{lower} AND partition_date < #{upper}
            GROUP BY scope_id, window_id
            """)
    @Options(timeout = 15)
    List<Window> windows(@Param("lower") LocalDate lower, @Param("upper") LocalDate upper);

    @Update("""
            UPDATE ops_system_alert_collection_page SET partition_date = #{target}
            WHERE partition_date >= #{lower} AND partition_date < #{upper}
              AND scope_id = #{window.scopeId} AND window_id = #{window.windowId} AND to_time = #{window.toTime}
            """)
    @Options(timeout = 10)
    int move(@Param("window") Window window, @Param("lower") LocalDate lower,
             @Param("upper") LocalDate upper, @Param("target") LocalDate target);

    @Select("""
            SELECT id, page_number, receipt_hash FROM ops_system_alert_collection_page
            WHERE window_id = #{window.windowId} AND scope_id = #{window.scopeId}
              AND partition_date >= #{lower} AND partition_date < #{upper} AND to_time = #{window.toTime}
            ORDER BY page_number, id
            """)
    List<PageProof> proofs(@Param("window") Window window, @Param("lower") LocalDate lower,
                           @Param("upper") LocalDate upper);
}
