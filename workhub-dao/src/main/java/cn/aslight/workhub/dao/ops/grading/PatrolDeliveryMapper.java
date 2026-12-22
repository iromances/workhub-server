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

    @Insert("""
            INSERT INTO ops_patrol_delivery(event_id, assessment_id, channel, target, kind, severity, status,
                     next_attempt_at, created_at, updated_at)
            VALUES (#{eventId}, #{assessmentId}, 'INBOX', #{target}, 'BACKUP', #{severity}, 'PENDING',
                    #{createdAt}, #{createdAt}, #{createdAt})
            ON DUPLICATE KEY UPDATE event_id = event_id
            """)
    int backup(PatrolDelivery row);

    @Select("SELECT id FROM ops_patrol_delivery WHERE event_id = #{eventId} AND status = 'PENDING' ORDER BY id")
    List<Long> forEvent(long eventId);

    /** 先短暂锁处置再锁投递，与决定事务的顺序一致。外部调用期间不持锁。 */
    @Select("""
            SELECT id FROM ops_patrol_assessment WHERE id =
               (SELECT assessment_id FROM ops_patrol_delivery WHERE id = #{id}) FOR UPDATE
            """)
    Long lockAssessment(long id);

    @Select("""
            SELECT COUNT(*) FROM ops_patrol_delivery
             WHERE assessment_id = #{assessmentId} AND channel = #{channel} AND target = #{target}
               AND severity = #{severity} AND kind IN ('ALERT', 'WARNING', 'UPGRADE')
               AND status IN ('SENDING', 'UNKNOWN') AND id != #{id}
            """)
    int unsettled(PatrolDelivery row);

    @Select("SELECT * FROM ops_patrol_delivery WHERE id = #{id} FOR UPDATE")
    PatrolDelivery lock(long id);

    @Select("SELECT * FROM ops_patrol_delivery WHERE assessment_id = #{id} ORDER BY id DESC LIMIT 100")
    List<PatrolDelivery> list(long id);

    @Select("""
            SELECT COUNT(*) FROM ops_patrol_delivery WHERE assessment_id = #{id} AND channel = #{channel}
              AND target = #{target} AND severity = #{level} AND status = 'SENT'
              AND kind IN ('ALERT','WARNING','UPGRADE') AND sent_at > #{since}
              AND NOT EXISTS (SELECT 1 FROM ops_patrol_delivery r WHERE r.assessment_id = #{id}
                   AND r.kind = 'RECOVERY' AND r.channel = #{channel} AND r.target = #{target}
                   AND r.event_id > ops_patrol_delivery.event_id)
            """)
    int recent(@Param("id") long id, @Param("channel") String channel, @Param("target") String target,
               @Param("level") String level, @Param("since") LocalDateTime since);

    record Recipient(String channel, String target, String severity) {}
    @Select("""
            SELECT d.channel, d.target, d.severity FROM ops_patrol_delivery d
             WHERE d.assessment_id = #{id} AND d.status = 'SENT' AND d.kind IN ('ALERT','WARNING','UPGRADE','BACKUP','REMINDER')
               AND NOT EXISTS (SELECT 1 FROM ops_patrol_delivery r WHERE r.assessment_id = d.assessment_id
                      AND r.channel = d.channel AND r.target = d.target AND r.event_id > d.event_id
                      AND (r.kind = 'RECOVERY' OR (r.status = 'SENT' AND r.kind IN ('ALERT','WARNING','UPGRADE','BACKUP','REMINDER'))))
            """)
    List<Recipient> notified(long id);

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
                   AND (#{preserveRecovery} = FALSE OR kind != 'RECOVERY')
            """)
    int cancelPending(@Param("id") long id, @Param("now") LocalDateTime now, @Param("preserveRecovery") boolean preserveRecovery);

    @Update("""
            UPDATE ops_patrol_delivery SET status = 'CANCELLED', next_attempt_at = NULL, receipt = '已再次发现异常',
                   updated_at = #{now} WHERE assessment_id = #{id} AND kind = 'RECOVERY' AND status IN ('PENDING','RETRY')
            """)
    int cancelRecovery(@Param("id") long id, @Param("now") LocalDateTime now);
}
