package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchItemEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 信号核实批次 Mapper（REQ-8537152e）。 */
@Mapper
public interface SignalBatchMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, agent_id, conversation_id, source_ref, incident_count, status,
            has_hard_signal, created_at, updated_at, started_at, ended_at, run_id, report_id, fallback_notified_at, fallback_reason,
            result_summary, failure_reason
            """;

    @Insert("""
            INSERT INTO ops_signal_batch(business_line_code, environment_code, agent_id, conversation_id, source_ref,
                                         incident_count, status, has_hard_signal, created_at, updated_at)
            VALUES (#{businessLineCode}, #{environmentCode}, #{agentId}, #{conversationId}, #{sourceRef},
                    #{incidentCount}, #{status}, #{hasHardSignal}, #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SignalBatchEntity entity);

    @Insert("""
            INSERT INTO ops_signal_batch_item(batch_id, incident_id, position)
            VALUES (#{batchId}, #{incidentId}, #{position})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertItem(SignalBatchItemEntity item);

    @Select("SELECT " + COLUMNS + " FROM ops_signal_batch WHERE id = #{id}")
    SignalBatchEntity findById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM ops_signal_batch WHERE id = #{id} FOR UPDATE")
    SignalBatchEntity lockById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM ops_signal_batch WHERE run_id = #{runId} ORDER BY id DESC LIMIT 1")
    SignalBatchEntity findByRunId(@Param("runId") String runId);

    @Select("""
            SELECT id, batch_id, incident_id, position, finding_key
              FROM ops_signal_batch_item WHERE batch_id = #{batchId} ORDER BY position
            """)
    List<SignalBatchItemEntity> listItems(@Param("batchId") long batchId);

    @Update("UPDATE ops_signal_batch_item SET finding_key = #{findingKey} WHERE id = #{id}")
    int updateItemFinding(@Param("id") long id, @Param("findingKey") String findingKey);

    /** 该业务线未结束的批次数（会话位的占用情况）。 */
    @Select("SELECT COUNT(*) FROM ops_signal_batch WHERE business_line_code = #{line} AND environment_code = #{environment} AND status IN ('QUEUED', 'RUNNING')")
    long countUnfinished(@Param("line") String line, @Param("environment") String environment);

    @Select("SELECT COUNT(*) FROM ops_signal_batch WHERE status IN ('QUEUED', 'RUNNING')")
    long countUnfinishedGlobal();

    @Select("SELECT COUNT(*) FROM ops_signal_batch WHERE conversation_id = #{conversationId}")
    long countByConversation(@Param("conversationId") String conversationId);

    /** 未结束的批次，按创建先后；归并任务的每轮扫描据此对账。 */
    @Select("SELECT " + COLUMNS + " FROM ops_signal_batch WHERE status IN ('QUEUED', 'RUNNING') ORDER BY created_at, id")
    List<SignalBatchEntity> listUnfinished();

    @Update("UPDATE ops_signal_batch SET conversation_id = #{conversationId}, run_id = #{runId}, updated_at = #{now} WHERE id = #{id}")
    int bindTurn(@Param("id") long id, @Param("conversationId") String conversationId, @Param("runId") String runId, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_signal_batch SET status = 'RUNNING', started_at = COALESCE(started_at, #{now}), updated_at = #{now} WHERE id = #{id}")
    int markRunning(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ops_signal_batch
               SET status = #{status}, ended_at = #{endedAt}, run_id = COALESCE(#{runId}, run_id),
                   report_id = #{reportId}, result_summary = #{summary}, failure_reason = #{failureReason}, updated_at = #{endedAt}
             WHERE id = #{id} AND status IN ('QUEUED', 'RUNNING')
            """)
    int finish(@Param("id") long id, @Param("status") String status, @Param("endedAt") LocalDateTime endedAt,
               @Param("runId") String runId, @Param("reportId") String reportId, @Param("summary") String summary,
               @Param("failureReason") String failureReason);

    @Update("UPDATE ops_signal_batch SET fallback_notified_at = #{now}, fallback_reason = #{reason}, updated_at = #{now} WHERE id = #{id} AND fallback_notified_at IS NULL")
    int markFallback(@Param("id") long id, @Param("now") LocalDateTime now, @Param("reason") String reason);

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_signal_batch
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="status != null and status != ''"> AND status = #{status}</if>
             </where>
             ORDER BY created_at DESC, id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SignalBatchEntity> list(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
                                 @Param("status") String status, @Param("limit") int limit, @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM ops_signal_batch
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="status != null and status != ''"> AND status = #{status}</if>
             </where>
            </script>
            """)
    long count(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
               @Param("status") String status);
}
