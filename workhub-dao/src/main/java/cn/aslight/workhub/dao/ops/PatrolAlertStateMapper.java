package cn.aslight.workhub.dao.ops;

import cn.aslight.workhub.model.ops.PatrolAlertStateEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 巡检通报状态 Mapper（REQ-8537152e）。同一业务线、环境与问题签名只有一条状态。 */
@Mapper
public interface PatrolAlertStateMapper {
    String FIND = """
            SELECT id, business_line_code, environment_code, signature, severity, alert_count,
                   first_alerted_at, last_alerted_at, resolved_at, ticket_id, last_reminded_at
              FROM ops_patrol_alert_state
             WHERE business_line_code = #{line} AND environment_code = #{env} AND signature = #{signature}
            """;

    @Select(FIND)
    PatrolAlertStateEntity find(@Param("line") String line, @Param("env") String env, @Param("signature") String signature);

    @Select(FIND + " FOR UPDATE")
    PatrolAlertStateEntity lock(@Param("line") String line, @Param("env") String env, @Param("signature") String signature);

    /** 先用唯一键串行化不同报告的并发首报。没有成功渠道就回滚整个占位事务。 */
    @Insert("""
            INSERT INTO ops_patrol_alert_state(business_line_code, environment_code, signature,
                    severity, alert_count, first_alerted_at, last_alerted_at)
            VALUES (#{line}, #{env}, #{signature}, 'P0', 0, #{now}, #{now})
            ON DUPLICATE KEY UPDATE id = id
            """)
    int ensure(@Param("line") String line, @Param("env") String env,
               @Param("signature") String signature, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ops_patrol_alert_state
               SET severity = 'P0', ticket_id = #{ticketId}, last_alerted_at = #{now}, alert_count = alert_count + 1,
                   resolved_at = NULL, last_reminded_at = NULL
             WHERE id = #{id}
            """)
    int markAlerted(@Param("id") Long id, @Param("ticketId") Long ticketId, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_patrol_alert_state SET resolved_at = #{resolvedAt} WHERE id = #{id} AND resolved_at IS NULL")
    int markResolved(@Param("id") Long id, @Param("resolvedAt") LocalDateTime resolvedAt);

    @Update("UPDATE ops_patrol_alert_state SET last_reminded_at = #{now}, ticket_id = #{ticketId} WHERE id = #{id}")
    int markReminded(@Param("id") Long id, @Param("ticketId") Long ticketId, @Param("now") LocalDateTime now);

    record Candidate(long stateId, long ticketId) {}

    /** 超时提醒独立于两级升级。按通报状态游标分页，接管后的工单只由受管处置负责。 */
    @Select("""
            SELECT s.id AS state_id, MAX(t.id) AS ticket_id
              FROM ops_patrol_alert_state s JOIN pm_iteration_ticket t
                ON t.business_line_code = s.business_line_code AND t.environment_code = s.environment_code
               AND t.signature = s.signature AND t.source_type = 'AGENT_PATROL'
               AND (s.ticket_id = t.id OR (s.ticket_id IS NULL AND s.last_alerted_at >= t.created_at))
             WHERE s.severity = 'P0' AND s.resolved_at IS NULL AND s.id > #{after}
               AND t.severity = 'P0' AND t.assessment_id IS NULL AND t.status NOT IN ('RELEASED','CLOSED')
               AND ((t.acknowledged_at IS NULL AND t.respond_due_at <= #{now}) OR t.resolve_due_at <= #{now})
               AND NOT EXISTS (SELECT 1 FROM ops_patrol_assessment a WHERE a.business_line_code = s.business_line_code
                                AND a.environment_code = s.environment_code AND a.signature = s.signature AND a.active_key = 0)
             GROUP BY s.id ORDER BY s.id LIMIT #{limit}
            """)
    List<Candidate> overdue(@Param("after") long after, @Param("now") LocalDateTime now, @Param("limit") int limit);
}
