package cn.aslight.workhub.dao.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolAttempt;
import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface PatrolAttemptMapper {
    @Select("SELECT * FROM ops_ticket_recheck_attempt WHERE id = #{id}")
    PatrolAttempt find(long id);

    @Select("SELECT * FROM ops_ticket_recheck_attempt WHERE id = #{id} FOR UPDATE")
    PatrolAttempt lock(long id);

    @Select("SELECT * FROM ops_ticket_recheck_attempt WHERE run_id = #{runId}")
    PatrolAttempt byRun(String runId);

    @Select("SELECT * FROM ops_ticket_recheck_attempt WHERE assessment_id = #{id} ORDER BY id DESC LIMIT 100")
    List<PatrolAttempt> list(long id);

    @Select("""
            SELECT * FROM ops_ticket_recheck_attempt WHERE assessment_id = #{id} AND trigger_point = #{point}
                AND fix_version = #{fix} ORDER BY attempt_no DESC LIMIT 1
            """)
    PatrolAttempt latest(@Param("id") long id, @Param("point") String point, @Param("fix") String fix);

    @Insert("""
            INSERT INTO ops_ticket_recheck_attempt(assessment_id, ticket_id, trigger_point, fix_version, attempt_no,
                target_env, requested_by, status, evidence_refs, created_at)
            VALUES (#{assessmentId}, #{ticketId}, #{triggerPoint}, #{fixVersion}, #{attemptNo},
                #{targetEnv}, #{requestedBy}, 'QUEUED', #{evidenceRefs}, #{createdAt})
            """)
    int insert(PatrolAttempt attempt);

    @Select("""
            SELECT a.id FROM ops_ticket_recheck_attempt a LEFT JOIN pm_agent_run r ON r.id = a.run_id
             WHERE a.id > #{after} AND (a.status = 'QUEUED' OR
                (a.status = 'RUNNING' AND (r.id IS NULL OR r.status IN ('COMPLETED','FAILED','CANCELLED'))))
             ORDER BY a.id LIMIT #{limit}
            """)
    List<Long> pending(@Param("after") long after, @Param("limit") int limit);

    @Update("""
            UPDATE ops_ticket_recheck_attempt SET run_id = #{runId}, status = 'RUNNING'
             WHERE id = #{id} AND status = 'QUEUED' AND run_id IS NULL
            """)
    int bind(@Param("id") long id, @Param("runId") String runId);

    @Update("""
            UPDATE ops_ticket_recheck_attempt SET status = #{status}, result_summary = #{summary},
                   evidence_refs = #{refs}, completed_at = #{now}
             WHERE id = #{id} AND status IN ('QUEUED', 'RUNNING')
            """)
    int finish(@Param("id") long id, @Param("status") String status, @Param("summary") String summary,
               @Param("refs") String refs, @Param("now") LocalDateTime now);
}
