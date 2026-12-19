package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 巡检任务记录 Mapper（REQ-8537152e）。阶段 2 的信号任务以批次为单位；阶段 3 纳入定时与即时派发。 */
@Mapper
public interface PatrolTaskMapper {
    String COLUMNS = """
            id, task_no, trigger_type, business_line_code, environment_code, service_name, window_start, window_end,
            required_checks_json, due_at, agent_id, batch_id, status, missing_json, run_id, report_id, created_at, started_at, ended_at
            """;

    @Insert("""
            INSERT INTO ops_patrol_task(task_no, trigger_type, business_line_code, environment_code, service_name, window_start,
                                        window_end, required_checks_json, due_at, agent_id, batch_id, status, missing_json,
                                        run_id, report_id, created_at, started_at, ended_at)
            VALUES (#{taskNo}, #{triggerType}, #{businessLineCode}, #{environmentCode}, #{serviceName}, #{windowStart},
                    #{windowEnd}, #{requiredChecksJson}, #{dueAt}, #{agentId}, #{batchId}, #{status}, #{missingJson},
                    #{runId}, #{reportId}, #{createdAt}, #{startedAt}, #{endedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(PatrolTaskEntity entity);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_task WHERE id = #{id}")
    PatrolTaskEntity findById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_task WHERE batch_id = #{batchId} ORDER BY id DESC LIMIT 1")
    PatrolTaskEntity findByBatchId(@Param("batchId") long batchId);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_task WHERE task_no = #{taskNo}")
    PatrolTaskEntity findByTaskNo(@Param("taskNo") String taskNo);

    @Select("SELECT MAX(task_no) FROM ops_patrol_task WHERE task_no LIKE CONCAT(#{prefix}, '%')")
    String findMaxTaskNo(@Param("prefix") String prefix);

    @Update("""
            UPDATE ops_patrol_task
               SET status = #{status}, run_id = COALESCE(#{runId}, run_id), report_id = COALESCE(#{reportId}, report_id),
                   started_at = COALESCE(started_at, #{startedAt}), ended_at = #{endedAt}, missing_json = #{missingJson}
             WHERE id = #{id}
            """)
    int updateStatus(@Param("id") long id, @Param("status") String status, @Param("runId") String runId,
                     @Param("reportId") String reportId, @Param("startedAt") LocalDateTime startedAt,
                     @Param("endedAt") LocalDateTime endedAt, @Param("missingJson") String missingJson);

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_patrol_task
             <where>
              <if test="triggerType != null and triggerType != ''"> AND trigger_type = #{triggerType}</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="status != null and status != ''"> AND status = #{status}</if>
              <if test="since != null"> AND created_at >= #{since}</if>
             </where>
             ORDER BY created_at DESC, id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<PatrolTaskEntity> list(@Param("triggerType") String triggerType, @Param("businessLineCode") String businessLineCode,
                                @Param("environmentCode") String environmentCode, @Param("status") String status,
                                @Param("since") LocalDateTime since, @Param("limit") int limit, @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM ops_patrol_task
             <where>
              <if test="triggerType != null and triggerType != ''"> AND trigger_type = #{triggerType}</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="status != null and status != ''"> AND status = #{status}</if>
              <if test="since != null"> AND created_at >= #{since}</if>
             </where>
            </script>
            """)
    long count(@Param("triggerType") String triggerType, @Param("businessLineCode") String businessLineCode,
               @Param("environmentCode") String environmentCode, @Param("status") String status, @Param("since") LocalDateTime since);
}
