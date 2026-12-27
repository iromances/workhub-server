package cn.aslight.workhub.dao.ops.signal;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 归并任务水位 Mapper（REQ-8537152e）。推进水位用带旧值的条件更新，失败时水位不动。 */
@Mapper
public interface SignalCursorMapper {
    @Select("SELECT last_id FROM ops_signal_cursor WHERE name = #{name}")
    Long find(@Param("name") String name);

    @Insert("INSERT INTO ops_signal_cursor(name, last_id, updated_at) VALUES (#{name}, #{lastId}, #{now})")
    int insert(@Param("name") String name, @Param("lastId") long lastId, @Param("now") LocalDateTime now);

    /** 只有当前水位仍等于 expected 时才推进；返回 0 表示别的执行器已经动过。 */
    @Update("""
            UPDATE ops_signal_cursor SET last_id = #{lastId}, updated_at = #{now}
             WHERE name = #{name} AND last_id = #{expected}
            """)
    int advance(@Param("name") String name, @Param("expected") long expected, @Param("lastId") long lastId, @Param("now") LocalDateTime now);
    /** 记录首轮尚未结束的执行。并发重试时主键去重，先查最久未核对的编号。 */
    @Insert("""
            <script>
            INSERT INTO ops_signal_pending_execution(monitor_id, database_name, log_id, checked_at) VALUES
            <foreach collection="ids" item="id" separator=",">(#{monitor}, #{db}, #{id}, #{now})</foreach>
            ON DUPLICATE KEY UPDATE checked_at = #{now}
            </script>
            """)
    void trackExecutions(@Param("monitor") long monitor, @Param("db") String db,
                         @Param("ids") List<Long> ids, @Param("now") LocalDateTime now);

    @Select("""
            SELECT log_id FROM ops_signal_pending_execution
             WHERE monitor_id = #{monitor} AND database_name = #{db}
             ORDER BY checked_at, log_id LIMIT #{limit}
            """)
    List<Long> pendingExecutions(@Param("monitor") long monitor, @Param("db") String db, @Param("limit") int limit);

    @Delete("""
            <script>
            DELETE FROM ops_signal_pending_execution
             WHERE monitor_id = #{monitor} AND database_name = #{db}
               AND log_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    void finishExecutions(@Param("monitor") long monitor, @Param("db") String db, @Param("ids") List<Long> ids);
}
