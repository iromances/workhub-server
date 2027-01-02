package cn.aslight.workhub.dao.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolDelivery;
import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface PatrolDeliveryMapper {
    @Insert("""
            INSERT INTO ops_patrol_delivery(event_id, assessment_id, channel, target, kind, severity, status,
                     next_attempt_at, created_at, updated_at)
            VALUES (#{eventId}, #{assessmentId}, #{channel}, #{target}, #{kind}, #{severity}, 'PENDING',
                    #{createdAt}, #{createdAt}, #{createdAt})
            """)
    int insert(PatrolDelivery row);

    @Select("SELECT id FROM ops_patrol_delivery WHERE event_id = #{eventId} AND status = 'PENDING' ORDER BY id")
    List<Long> forEvent(long eventId);

    /** 先短暂锁处置再锁投递，与决定事务的顺序一致。外部调用期间不持锁。 */
    @Select("""
            SELECT id FROM ops_patrol_assessment WHERE id =
               (SELECT assessment_id FROM ops_patrol_delivery WHERE id = #{id}) FOR UPDATE
            """)
    Long lockAssessment(long id);

    /** 同一处置可恢复后再报。只让本轮首报以来、同一渠道同一目标的未决回执阻止重发。 */
    @Select("""
            SELECT COUNT(*) FROM ops_patrol_delivery d
             WHERE d.assessment_id = #{assessmentId} AND d.channel = #{channel} AND d.target = #{target}
               AND d.severity = #{severity} AND d.kind IN ('ALERT', 'UPGRADE', 'REMINDER')
               AND d.status IN ('SENDING', 'UNKNOWN') AND d.event_id < #{eventId}
               AND NOT EXISTS (SELECT 1 FROM ops_patrol_delivery p
                                WHERE p.assessment_id = d.assessment_id AND p.severity = 'P0'
                                  AND p.kind IN ('ALERT','UPGRADE')
                                  AND p.event_id > d.event_id AND p.event_id < #{eventId})
            """)
    int unsettled(PatrolDelivery row);

    @Select("SELECT * FROM ops_patrol_delivery WHERE id = #{id} FOR UPDATE")
    PatrolDelivery lock(long id);

    @Select("SELECT * FROM ops_patrol_delivery WHERE assessment_id = #{id} ORDER BY id DESC LIMIT 100")
    List<PatrolDelivery> list(long id);

    record PriorNotice(long version, LocalDateTime noticeAt) {}

    /** 旧快照没有通知时钟，优先承接本轮最后一次有效投递。尚未送达过时，只接续一条首报。 */
    @Select("""
            SELECT e.version, MAX(COALESCE(d.sent_at, d.created_at)) AS notice_at
              FROM ops_patrol_delivery d JOIN ops_patrol_assessment_event e ON e.id = d.event_id
             WHERE d.assessment_id = #{id} AND d.severity = 'P0' AND e.current_severity = 'P0'
               AND ((d.kind IN ('ALERT','UPGRADE','REMINDER') AND d.status IN ('SENT','SENDING','UNKNOWN'))
                 OR (d.kind IN ('ALERT','UPGRADE') AND d.status IN ('PENDING','RETRY')))
               AND NOT EXISTS (SELECT 1 FROM ops_patrol_assessment_event r WHERE r.assessment_id = #{id}
                              AND r.version > e.version AND (r.current_severity <> 'P0'
                              OR r.action IN ('RESTORE_SIGNAL','RECHECK_RESOLVED','REOPEN','RESTORE_ROUND')))
             GROUP BY e.version
             ORDER BY MAX(CASE WHEN d.status IN ('SENT','SENDING','UNKNOWN') THEN 1 ELSE 0 END) DESC, e.version DESC
             LIMIT 1
            """)
    PriorNotice previousP0(long id);

    /** 各渠道共用一次提醒。延迟投递时以本次最后一个实际送达为准。 */
    @Select("""
            SELECT MAX(d.sent_at) FROM ops_patrol_delivery d
              JOIN ops_patrol_assessment_event e ON e.id = d.event_id
             WHERE e.assessment_id = #{id} AND e.version = #{version} AND d.status = 'SENT'
            """)
    LocalDateTime lastSent(@Param("id") long id, @Param("version") long version);

    @Select("""
            SELECT COUNT(*) FROM ops_patrol_delivery d
              JOIN ops_patrol_assessment_event e ON e.id = d.event_id
             WHERE e.assessment_id = #{id} AND e.version = #{version}
               AND d.status IN ('PENDING','RETRY','SENDING')
            """)
    int inFlight(@Param("id") long id, @Param("version") long version);

    @Select("""
            SELECT id FROM ops_patrol_delivery WHERE status IN ('PENDING','RETRY') AND next_attempt_at <= #{now}
               AND id > #{after} ORDER BY id LIMIT #{limit}
            """)
    List<Long> ready(@Param("now") LocalDateTime now, @Param("after") long after, @Param("limit") int limit);

    @Select("""
            SELECT id FROM ops_patrol_delivery WHERE status = 'SENDING' AND lease_until <= #{now}
               AND id > #{after} ORDER BY id LIMIT #{limit}
            """)
    List<Long> expired(@Param("now") LocalDateTime now, @Param("after") long after, @Param("limit") int limit);

    @Update("""
            UPDATE ops_patrol_delivery SET status = 'SENDING', lease_token = #{token}, lease_until = #{until},
                   attempt_count = attempt_count + 1, updated_at = #{now}
             WHERE id = #{id} AND status IN ('PENDING','RETRY') AND next_attempt_at <= #{now}
            """)
    int claim(@Param("id") long id, @Param("now") LocalDateTime now, @Param("token") String token,
              @Param("until") LocalDateTime until);

    @Update("""
            UPDATE ops_patrol_delivery SET status = #{status}, next_attempt_at = #{next}, lease_token = NULL,
                   lease_until = NULL, receipt = #{receipt}, sent_at = #{sent}, updated_at = #{now}
             WHERE id = #{id} AND status = 'SENDING' AND lease_token = #{token}
            """)
    int complete(@Param("id") long id, @Param("token") String token, @Param("status") String status,
                 @Param("receipt") String receipt, @Param("next") LocalDateTime next, @Param("sent") LocalDateTime sent,
                 @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ops_patrol_delivery SET status = #{status}, next_attempt_at = #{next}, sent_at = #{sent},
                   receipt = #{receipt}, updated_at = #{now} WHERE id = #{id} AND status IN ('UNKNOWN','FAILED')
            """)
    int confirm(@Param("id") long id, @Param("status") String status, @Param("receipt") String receipt,
                @Param("next") LocalDateTime next, @Param("sent") LocalDateTime sent, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ops_patrol_delivery SET status = 'CANCELLED', next_attempt_at = NULL, receipt = '已被后续决定代替',
                   updated_at = #{now} WHERE assessment_id = #{id} AND status IN ('PENDING','RETRY')
            """)
    int cancelPending(@Param("id") long id, @Param("now") LocalDateTime now);
}
