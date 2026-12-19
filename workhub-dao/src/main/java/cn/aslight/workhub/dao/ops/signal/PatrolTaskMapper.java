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

/** 巡检任务记录 Mapper（REQ-8537152e）。信号核实以批次为单位一条，定时与即时派发的轮次各一条，创建时带应检清单快照。 */
@Mapper
public interface PatrolTaskMapper {
    String COLUMNS = """
            id, task_no, trigger_type, business_line_code, environment_code, service_name, window_start, window_end,
            required_checks_json, due_at, agent_id, batch_id, status, missing_json, run_id, report_id, created_at, started_at,
            ended_at, exception_reported_at, exception_checked_at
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

    /** 推进任务状态；缺项另由 updateMissing 写，这里传空表示不动它。 */
    @Update("""
            UPDATE ops_patrol_task
               SET status = #{status}, run_id = COALESCE(#{runId}, run_id), report_id = COALESCE(#{reportId}, report_id),
                   started_at = COALESCE(started_at, #{startedAt}), ended_at = #{endedAt},
                   missing_json = COALESCE(#{missingJson}, missing_json)
             WHERE id = #{id}
            """)
    int updateStatus(@Param("id") long id, @Param("status") String status, @Param("runId") String runId,
                     @Param("reportId") String reportId, @Param("startedAt") LocalDateTime startedAt,
                     @Param("endedAt") LocalDateTime endedAt, @Param("missingJson") String missingJson);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_task WHERE run_id = #{runId} ORDER BY id")
    List<PatrolTaskEntity> listByRun(@Param("runId") String runId);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_task WHERE id = #{id} FOR UPDATE")
    PatrolTaskEntity lockById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_task WHERE status IN ('QUEUED', 'RUNNING') ORDER BY created_at, id")
    List<PatrolTaskEntity> listUnfinished();

    /** 某个时间之后创建的任务，按创建先后。 */
    @Select("SELECT " + COLUMNS + " FROM ops_patrol_task WHERE created_at >= #{since} ORDER BY created_at, id")
    List<PatrolTaskEntity> listSince(@Param("since") LocalDateTime since);

    @Select("SELECT DISTINCT agent_id FROM ops_patrol_task WHERE created_at >= #{since} AND agent_id IS NOT NULL")
    List<String> listAgentsSince(@Param("since") LocalDateTime since);

    /**
     * 还没做过例外检查的任务：失败、被取消、已交报告的，以及过了截止时间仍在排队或执行的。即时派发的任务有自己的回报，不在此列。
     * 检查做完都会写 exception_checked_at，所以每轮看到的只有新变化的任务。
     */
    @Select("SELECT " + COLUMNS + """
              FROM ops_patrol_task
             WHERE exception_checked_at IS NULL
               AND trigger_type <> 'MANUAL'
               AND (status IN ('FAILED', 'CANCELLED', 'REPORTED')
                    OR (status IN ('QUEUED', 'RUNNING') AND due_at IS NOT NULL AND due_at < #{now}))
             ORDER BY created_at, id
             LIMIT #{limit}
            """)
    List<PatrolTaskEntity> listUnhandled(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /** 写回缺项；传空表示没有缺项。 */
    @Update("UPDATE ops_patrol_task SET missing_json = #{missingJson} WHERE id = #{id}")
    int updateMissing(@Param("id") long id, @Param("missingJson") String missingJson);

    /** 例外真的回报给了巡检负责人；回报了就算检查完了，已经回报过的不再改。 */
    @Update("""
            UPDATE ops_patrol_task SET exception_reported_at = #{now}, exception_checked_at = #{now}
             WHERE id = #{id} AND exception_reported_at IS NULL
            """)
    int markExceptionReported(@Param("id") long id, @Param("now") LocalDateTime now);

    /** 例外的检查做完了但没有回报（无需回报，或者没有可用的负责人、汇报到了上限）；已经检查过的不再改。 */
    @Update("UPDATE ops_patrol_task SET exception_checked_at = #{now} WHERE id = #{id} AND exception_checked_at IS NULL")
    int markExceptionChecked(@Param("id") long id, @Param("now") LocalDateTime now);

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
