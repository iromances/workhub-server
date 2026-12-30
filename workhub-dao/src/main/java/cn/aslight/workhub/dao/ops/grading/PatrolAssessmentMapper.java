package cn.aslight.workhub.dao.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolEvent;
import cn.aslight.workhub.model.ops.grading.PatrolMetrics;
import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** 锁顺序为业务线、活动处置、当前工单，事件和投递同事务追加。 */
@Mapper
public interface PatrolAssessmentMapper {
    record Row(Long id, String stateJson) {}
    record Times(LocalDateTime detected, LocalDateTime evaluateAt, LocalDateTime due, LocalDateTime respondDue,
                 LocalDateTime acknowledged, LocalDateTime created, LocalDateTime updated,
                 LocalDateTime startDue, LocalDateTime started) {
        public Times(PatrolAssessment a) {
            this(utc(a.detectedAt), utc(a.nextEvaluateAt), utc(a.nextDueAt), utc(a.timing.respondDueAt()),
                    utc(a.acknowledgedAt), utc(a.createdAt), utc(a.updatedAt), utc(a.timing.startDueAt()), utc(a.startedAt));
        }
        private static LocalDateTime utc(Instant instant) {
            return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        }
    }

    @Select("SELECT id, state_json FROM ops_patrol_assessment WHERE id = #{id}")
    Row find(long id);

    @Select("SELECT id, state_json FROM ops_patrol_assessment WHERE id = #{id} FOR UPDATE")
    Row lock(long id);

    @Select("""
            SELECT id, state_json FROM ops_patrol_assessment
             WHERE business_line_code = #{line} AND environment_code = #{env} AND signature = #{signature}
             ORDER BY CASE WHEN active_key = 0 THEN 0 ELSE 1 END, id DESC LIMIT 1 FOR UPDATE
            """)
    Row lockLatest(@Param("line") String line, @Param("env") String env, @Param("signature") String signature);

    @Select("""
            SELECT id FROM ops_patrol_assessment
             WHERE business_line_code = #{line} AND environment_code = #{env} AND signature = #{signature}
               AND active_key = 0
            """)
    Long active(@Param("line") String line, @Param("env") String env, @Param("signature") String signature);

    @Insert("""
            INSERT INTO ops_patrol_assessment(
                business_line_code, environment_code, signature, active_key, round_no, previous_id, restricted_key,
                ticket_id, incident_id, title, verification_status, handling_status, detected_at, version, state_json,
                created_at, updated_at)
            VALUES (#{a.businessLineCode}, #{a.environmentCode}, #{a.signature}, 0, #{a.roundNo}, #{a.previousId},
                #{a.restrictedKey}, #{a.ticketId}, #{a.incidentId}, #{a.title}, #{a.verificationStatus},
                #{a.handlingStatus}, #{t.detected}, 0, '{}', #{t.created}, #{t.updated})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "a.id")
    int insert(@Param("a") PatrolAssessment assessment, @Param("t") Times times);

    @Update("UPDATE ops_patrol_assessment SET active_key = id WHERE id = #{id} AND version = #{version} AND active_key = 0")
    int release(@Param("id") long id, @Param("version") long version);

    @Update("""
            UPDATE ops_patrol_assessment
               SET business_line_code = #{a.businessLineCode}, environment_code = #{a.environmentCode},
                   signature = #{a.signature}, active_key = #{a.activeKey}, restricted_key = #{a.restrictedKey},
                   ticket_id = #{a.ticketId}, incident_id = #{a.incidentId}, title = #{a.title}, nature = #{a.nature},
                   verification_status = #{a.verificationStatus}, initial_severity = #{a.initialSeverity},
                   needs_verification = #{a.needsVerification}, calendar_missing = #{a.timing.calendarMissing},
                   response_overdue = #{a.responseOverdue}, action_overdue = #{a.actionOverdue}, remediation_overdue = #{a.remediationOverdue},
                   current_severity = #{a.currentSeverity}, peak_severity = #{a.peakSeverity}, alert_severity = #{a.alertSeverity},
                   handling_status = #{a.handlingStatus}, owner_name = #{a.owner}, detected_at = #{t.detected},
                   next_evaluate_at = #{t.evaluateAt}, next_due_at = #{t.due}, respond_due_at = #{t.respondDue},
                   start_due_at = #{t.startDue}, started_at = #{t.started},
                   acknowledged_at = #{t.acknowledged}, version = #{a.version}, state_json = #{json}, updated_at = #{t.updated}
             WHERE id = #{a.id} AND version = #{previous}
            """)
    int update(@Param("a") PatrolAssessment assessment, @Param("t") Times times, @Param("json") String json,
               @Param("previous") long previous);

    @Insert("""
            INSERT INTO ops_patrol_assessment_event(
                source_key, assessment_id, version, action, actor, request_id, request_hash, reason, rule_version,
                policy_version, run_id, finding_key, incident_id, ticket_id, current_severity, handling_status,
                before_json, state_json, created_at)
            VALUES (#{sourceKey}, #{assessmentId}, #{version}, #{action}, #{actor}, #{requestId}, #{requestHash},
                #{reason}, #{ruleVersion}, #{policyVersion}, #{runId}, #{findingKey}, #{incidentId}, #{ticketId},
                #{currentSeverity}, #{handlingStatus}, #{beforeJson}, #{stateJson}, #{createdAt})
            """)
    int append(PatrolEvent event);

    @Select("SELECT * FROM ops_patrol_assessment_event WHERE source_key = #{sourceKey}")
    PatrolEvent event(String sourceKey);

    @Select("SELECT * FROM ops_patrol_assessment_event WHERE source_key = #{sourceKey} FOR UPDATE")
    PatrolEvent lockEvent(String sourceKey);

    @Select("SELECT * FROM ops_patrol_assessment_event WHERE id = #{id}")
    PatrolEvent eventById(long id);

    @Select("""
            SELECT * FROM ops_patrol_assessment_event WHERE assessment_id = #{id} AND version < #{before}
             ORDER BY version DESC LIMIT #{limit}
            """)
    List<PatrolEvent> history(@Param("id") long id, @Param("before") long before, @Param("limit") int limit);

    @Select("SELECT * FROM ops_patrol_assessment_event WHERE run_id = #{runId} AND action IN ('REPORT', 'RESTORE_SIGNAL') ORDER BY id")
    List<PatrolEvent> forReport(String runId);

    record TicketLevel(Long id, String businessLineCode, String environmentCode, String signature,
                       String severity, String sourceType, String initialSeverity, String problemSummary,
                       Long assessmentId, String stateJson) {}

    @Select("""
            <script>SELECT t.id, t.business_line_code, t.environment_code, t.signature, t.severity,
                   t.source_type, t.initial_severity, LEFT(t.problem_summary, 180) AS problem_summary,
                   t.assessment_id, a.state_json
              FROM pm_iteration_ticket t LEFT JOIN ops_patrol_assessment a ON a.id = t.assessment_id
             WHERE t.id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<TicketLevel> ticketLevels(@Param("ids") List<Long> ids);

    record LevelOrigin(Long assessmentId, String action, String stateJson, String beforeJson) {}

    /** 仅取最近一次级别变化的快照。同级补证、较低的重评结果都不能覆盖当时定级的依据。 */
    @Select("""
            <script>SELECT e.assessment_id, e.action, e.state_json,
                    CASE WHEN e.action = 'APPROVE_DOWNGRADE' THEN e.before_json END AS before_json
              FROM ops_patrol_assessment_event e JOIN (
                SELECT h.assessment_id, MAX(h.version) AS v
                  FROM ops_patrol_assessment_event h
                  LEFT JOIN ops_patrol_assessment_event p
                    ON p.assessment_id = h.assessment_id AND p.version = h.version - 1
                 WHERE h.assessment_id IN
                  <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
                   AND h.current_severity IS NOT NULL
                   AND (h.version = 1 OR (p.version IS NOT NULL AND
                        (p.current_severity IS NULL OR p.current_severity != h.current_severity)))
                 GROUP BY h.assessment_id
              ) changes ON e.assessment_id = changes.assessment_id AND e.version = changes.v
            </script>
            """)
    List<LevelOrigin> levelOrigins(@Param("ids") List<Long> ids);

    record Scope(String line, String env, boolean tickets, boolean signals) {}
    record Filter(String line, String env, String severity, String status, String nature, String owner, Long ticketId,
                  Long incidentId, boolean includeClosed, boolean overdue, List<Scope> scopes, boolean restricted,
                  LocalDateTime at, String lane, List<Long> incidentIds) {
        public LocalDateTime soon() { return at.plusHours(1); }
        public Filter withoutLane() {
            if (lane == null) return this;
            return new Filter(line, env, severity, status, nature, owner, ticketId, incidentId, includeClosed,
                    overdue, scopes, restricted, at, null, incidentIds);
        }
    }
    String OVERDUE = """
            (response_overdue = 1 OR remediation_overdue = 1 OR action_overdue = 1
             OR (active_key = 0 AND started_at IS NULL AND start_due_at &lt;= #{f.at})
             OR (active_key = 0 AND acknowledged_at IS NULL AND calendar_missing = 0 AND respond_due_at &lt;= #{f.at}))
            """;
    String FILTER = """
            WHERE (1 = 0
              <foreach collection="f.scopes" item="s">
                OR (business_line_code = #{s.line} AND environment_code = #{s.env} AND restricted_key IS NULL
                    <if test="!s.tickets">AND ticket_id IS NULL</if>
                    <if test="!s.signals">AND ticket_id IS NOT NULL</if>)
              </foreach>
              <if test="f.restricted">OR restricted_key IS NOT NULL</if>
            )
            <if test="!f.includeClosed">AND active_key = 0</if>
            <if test="f.line != null">AND business_line_code = #{f.line}</if>
            <if test="f.env != null">AND environment_code = #{f.env}</if>
            <if test="f.severity != null">AND current_severity = #{f.severity}</if>
            <if test="f.status != null">
              <choose>
                <when test="f.status == 'NEEDS_VERIFICATION'">AND needs_verification = 1</when>
                <otherwise>AND handling_status = #{f.status}</otherwise>
              </choose>
            </if>
            <if test="f.nature != null">AND nature = #{f.nature}</if>
            <if test="f.owner != null">AND owner_name = #{f.owner}</if>
            <if test="f.ticketId != null">
              AND (ticket_id = #{f.ticketId} OR EXISTS (SELECT 1 FROM pm_iteration_ticket t
                WHERE t.id = #{f.ticketId} AND t.assessment_id = ops_patrol_assessment.id))
            </if>
            <if test="f.incidentId != null">AND incident_id = #{f.incidentId}</if>
            <if test="f.incidentIds != null and !f.incidentIds.isEmpty()">
              AND incident_id IN <foreach collection="f.incidentIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </if>
            <if test="f.lane != null">
              <if test="f.lane != 'UNDELIVERED'">AND active_key = 0</if>
              <choose>
                <when test="f.lane == 'UNDELIVERED'">
                  AND EXISTS (SELECT 1 FROM ops_patrol_delivery d WHERE d.assessment_id = ops_patrol_assessment.id
                    AND d.status NOT IN ('SENT', 'CANCELLED'))
                </when>
                <when test="f.lane == 'PENDING'">AND needs_verification = 1</when>
                <when test="f.lane == 'OVERDUE'">AND """ + " " + OVERDUE + """
                </when>
                <when test="f.lane == 'UNCLAIMED'">AND acknowledged_at IS NULL</when>
                <when test="f.lane == 'IMMEDIATE'">
                  AND (current_severity = 'P0' OR alert_severity = 'P0' OR (started_at IS NULL AND start_due_at &lt;= #{f.at}))
                </when>
                <when test="f.lane == 'DUE_SOON'">AND next_due_at &gt; #{f.at} AND next_due_at &lt;= #{f.soon}</when>
                <when test="f.lane == 'RECHECK'">AND handling_status IN ('RECHECKING','AWAITING_CONFIRMATION')</when>
                <when test="f.lane == 'UNSCHEDULED'">AND handling_status = 'IMPROVEMENT'</when>
                <otherwise>AND 1 = 0</otherwise>
              </choose>
            </if>
            <if test="f.overdue">AND """ + " " + OVERDUE + "</if>";
    record Counts(long total, long pending, long unclaimed, long improvements, long overdue, long missedStarts,
                  long immediate, long dueSoon, long rechecks, long unscheduled) {}
    @Select("""
            <script>SELECT COUNT(*) AS total,
                COUNT(CASE WHEN needs_verification = 1 THEN 1 END) AS pending,
                COUNT(CASE WHEN active_key = 0 AND acknowledged_at IS NULL THEN 1 END) AS unclaimed,
                COUNT(CASE WHEN current_severity = 'P3' THEN 1 END) AS improvements,
                COUNT(CASE WHEN
            """ + OVERDUE + """
                    THEN 1 END) AS overdue,
                COUNT(CASE WHEN action_overdue = 1 OR (active_key = 0 AND started_at IS NULL AND start_due_at &lt;= #{f.at})
                    THEN 1 END) AS missedStarts,
                COUNT(CASE WHEN active_key = 0 AND (current_severity = 'P0' OR alert_severity = 'P0'
                    OR (started_at IS NULL AND start_due_at &lt;= #{f.at})) THEN 1 END) AS immediate,
                COUNT(CASE WHEN active_key = 0 AND next_due_at &gt; #{f.at} AND next_due_at &lt;= #{f.soon} THEN 1 END) AS dueSoon,
                COUNT(CASE WHEN active_key = 0 AND handling_status IN ('RECHECKING','AWAITING_CONFIRMATION') THEN 1 END) AS rechecks,
                COUNT(CASE WHEN active_key = 0 AND handling_status = 'IMPROVEMENT' THEN 1 END) AS unscheduled
            FROM ops_patrol_assessment
            """ + FILTER + "</script>")
    Counts counts(@Param("f") Filter filter);

    /** 只按可见处置分组。各个一对多来源独立计数，避免把多个回执与复查次数相乘。 */
    @Select("""
            <script>SELECT a.business_line_code, a.environment_code, e.rule_version,
              COUNT(CASE WHEN a.active_key = 0 THEN 1 END) AS active,
              COUNT(CASE WHEN a.active_key = 0 AND a.needs_verification = 1 THEN 1 END) AS pending,
              COUNT(CASE WHEN a.response_overdue = 1 OR (a.active_key = 0 AND a.acknowledged_at IS NULL
                AND a.calendar_missing = 0 AND a.respond_due_at &lt;= #{f.at}) THEN 1 END) AS response_overdue,
              COUNT(CASE WHEN a.action_overdue = 1 OR (a.active_key = 0 AND a.started_at IS NULL
                AND a.start_due_at &lt;= #{f.at}) THEN 1 END) AS missed_starts,
              COALESCE(SUM(d.outstanding), 0) AS undelivered,
              COALESCE(SUM(d.uncertain), 0) AS unknown_receipts,
              COUNT(CASE WHEN a.ticket_id IS NOT NULL AND (t.id IS NULL OR t.assessment_id IS NULL
                OR t.assessment_id != a.id OR t.severity != a.current_severity) THEN 1 END) AS drift,
              SUM((SELECT COUNT(*) FROM ops_patrol_assessment_event h
                   WHERE h.assessment_id = a.id AND h.action IN ('RETURN','RECHECK_UNRESOLVED'))) AS returned,
              COUNT(CASE WHEN a.previous_id IS NOT NULL THEN 1 END) AS recurrences,
              AVG(TIMESTAMPDIFF(SECOND, a.detected_at, d.first_alert)) AS first_alert_seconds
            FROM (SELECT id, business_line_code, environment_code, version, active_key, ticket_id, needs_verification,
                   detected_at, current_severity, response_overdue, acknowledged_at, calendar_missing, respond_due_at,
                   action_overdue, started_at, start_due_at, previous_id FROM ops_patrol_assessment
            """ + FILTER + """
            ) a JOIN ops_patrol_assessment_event e ON e.assessment_id = a.id AND e.version = a.version
              LEFT JOIN pm_iteration_ticket t ON t.id = a.ticket_id
              LEFT JOIN (
                SELECT assessment_id,
                  COUNT(CASE WHEN status NOT IN ('SENT','CANCELLED') THEN 1 END) AS outstanding,
                  COUNT(CASE WHEN status = 'UNKNOWN' THEN 1 END) AS uncertain,
                  MIN(CASE WHEN status = 'SENT' AND kind IN ('WARNING','ALERT','UPGRADE') THEN sent_at END) AS first_alert
                FROM ops_patrol_delivery GROUP BY assessment_id
              ) d ON d.assessment_id = a.id
            GROUP BY a.business_line_code, a.environment_code, e.rule_version
            ORDER BY a.business_line_code, a.environment_code, e.rule_version
            </script>
            """)
    List<PatrolMetrics> metrics(@Param("f") Filter filter);

    @Select("<script>SELECT COUNT(*) FROM ops_patrol_assessment " + FILTER + "</script>")
    long count(@Param("f") Filter filter);

    @Select("<script>SELECT id, state_json FROM ops_patrol_assessment " + FILTER + """
            ORDER BY CASE COALESCE(LEAST(current_severity, alert_severity), current_severity, alert_severity)
                          WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 3 WHEN 'P3' THEN 4 ELSE 2 END,
                     CASE WHEN next_due_at IS NULL THEN 1 ELSE 0 END, next_due_at, id DESC
            LIMIT #{limit} OFFSET #{offset}</script>
            """)
    List<Row> page(@Param("f") Filter filter, @Param("limit") int limit, @Param("offset") long offset);

    /** 每页一次批量核对终态交付，不能根据最后一次复查的触发点猜测。 */
    @Select("""
            <script>SELECT a.id FROM ops_patrol_assessment a
              JOIN pm_iteration_ticket t ON t.id = a.ticket_id AND t.assessment_id = a.id
             WHERE a.active_key = 0 AND t.status IN ('RELEASED','CLOSED') AND a.id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Long> delivered(@Param("ids") List<Long> ids);

    record Due(Long id, LocalDateTime nextDueAt) {}

    @Select("""
            SELECT id, next_due_at FROM ops_patrol_assessment WHERE (active_key = 0 OR handling_status = 'CLOSED') AND next_due_at <= #{now}
              AND (next_due_at > #{cursor} OR (next_due_at = #{cursor} AND id > #{id}))
             ORDER BY next_due_at, id LIMIT #{limit}
            """)
    List<Due> due(@Param("now") LocalDateTime now, @Param("cursor") LocalDateTime cursor,
                   @Param("id") long id, @Param("limit") int limit);

    @Insert("""
            INSERT INTO ops_patrol_report_intake (run_id, status, next_attempt_at, created_at)
                VALUES (#{runId}, 'PENDING', #{now}, #{now})
            """)
    int enqueue(@Param("runId") String runId, @Param("now") LocalDateTime now);

    @Select("""
            SELECT q.run_id FROM ops_patrol_report_intake q JOIN pm_agent_run r ON r.id = q.run_id
             WHERE q.status = 'PENDING' AND q.next_attempt_at <= #{now} AND r.status = 'COMPLETED'
             ORDER BY q.next_attempt_at, q.run_id LIMIT #{limit}
            """)
    List<String> pending(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("UPDATE ops_patrol_report_intake SET status = 'DONE' WHERE run_id = #{runId} AND status = 'PENDING'")
    int finish(String runId);

    @Update("""
            UPDATE ops_patrol_report_intake SET attempts = attempts + 1, next_attempt_at = #{next}
             WHERE run_id = #{runId} AND status = 'PENDING'
            """)
    int postpone(@Param("runId") String runId, @Param("next") LocalDateTime next);
}
