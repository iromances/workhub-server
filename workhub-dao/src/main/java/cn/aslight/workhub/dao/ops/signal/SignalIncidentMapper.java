package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalEventView;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 信号事件 Mapper（REQ-8537152e）。唯一键 (business_line_code, environment_code, fingerprint, active_key)：
 * active_key 为 0 的行占住“同范围同指纹只有一个未结束事件”的位置，事件结束后把 active_key 改成本行 id。
 */
@Mapper
public interface SignalIncidentMapper {
    String COLUMNS = """
            id, signal_type, source_code, monitor_type, object_key, fingerprint, business_line_code, environment_code, service_name,
            status, reason, active_key, first_seen_at, last_seen_at, signal_count, peak_per_minute, window_counts,
            representative_signal_id, representative_message, exception_class, app_frame, logger_name, message_template,
            previous_incident_id, related_ticket_id, current_batch_id, last_batch_id, last_dispatched_at, next_dispatch_at,
            pending_dispatch, pending_since, dispatch_count, direct_notified_at, verification_result, verification_summary, verified_at,
            dismissed_by, dismissed_at, dismiss_reason, created_at, updated_at,
            activity, spike_count, spiked_at, below_since, fell_at, recurrence_count, stopped_at, stop_reason, stopped_by, disposition,
            last_observed_at, recovered_through, normal_count
            """;

    /** 同范围同指纹的未结束事件（活跃或已停止但没有被新事件接替）。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND fingerprint = #{fingerprint} AND active_key = 0
            """)
    SignalIncidentEntity findOpen(@Param("line") String line, @Param("environment") String environment,
                                  @Param("fingerprint") String fingerprint);

    @Select("SELECT " + COLUMNS + " FROM ops_signal_incident WHERE id = #{id}")
    SignalIncidentEntity findById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM ops_signal_incident WHERE id = #{id} FOR UPDATE")
    SignalIncidentEntity lockById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND fingerprint = #{fingerprint} AND active_key = 0 FOR UPDATE
            """)
    SignalIncidentEntity lockOpen(@Param("line") String line, @Param("environment") String environment,
                                  @Param("fingerprint") String fingerprint);

    @Insert("""
            INSERT INTO ops_signal_incident(signal_type, source_code, monitor_type, object_key, fingerprint, business_line_code,
                                            environment_code, service_name, status, reason, active_key, first_seen_at, last_seen_at,
                                            signal_count, peak_per_minute, window_counts, representative_signal_id, representative_message,
                                            exception_class, app_frame, logger_name, message_template, previous_incident_id,
                                            recurrence_count, last_observed_at, recovered_through, created_at, updated_at)
            VALUES (#{signalType}, #{sourceCode}, #{monitorType}, #{objectKey}, #{fingerprint}, #{businessLineCode},
                    #{environmentCode}, #{serviceName}, #{status}, #{reason}, 0, #{firstSeenAt}, #{lastSeenAt},
                    #{signalCount}, #{peakPerMinute}, #{windowCounts}, #{representativeSignalId}, #{representativeMessage},
                    #{exceptionClass}, #{appFrame}, #{loggerName}, #{messageTemplate}, #{previousIncidentId},
                    #{recurrenceCount}, #{lastObservedAt}, #{recoveredThrough}, #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SignalIncidentEntity entity);

    /** 新信号到达：累加次数与峰值、刷新最近出现、按需更新代表性日志。 */
    @Update("""
            UPDATE ops_signal_incident
               SET signal_count = signal_count + #{count},
                   last_seen_at = #{lastSeenAt}, normal_count = 0, last_normal_at = NULL,
                   last_observed_at = GREATEST(COALESCE(last_observed_at, #{observedAt}), #{observedAt}),
                   peak_per_minute = GREATEST(peak_per_minute, #{peak}),
                   window_counts = #{windowCounts},
                   representative_signal_id = COALESCE(#{representativeSignalId}, representative_signal_id),
                   representative_message = COALESCE(#{representativeMessage}, representative_message),
                   updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int accumulate(@Param("id") long id, @Param("count") long count, @Param("lastSeenAt") LocalDateTime lastSeenAt,
                   @Param("observedAt") LocalDateTime observedAt, @Param("peak") int peak, @Param("windowCounts") String windowCounts,
                   @Param("representativeSignalId") Long representativeSignalId, @Param("representativeMessage") String representativeMessage,
                   @Param("updatedAt") LocalDateTime updatedAt);

    /** 已经停止但又来了新信号：旧事件让出位置，新事件另建并关联它。 */
    @Update("UPDATE ops_signal_incident SET active_key = id, pending_dispatch = 0, next_dispatch_at = NULL WHERE id = #{id}")
    int release(@Param("id") long id);

    @Update("UPDATE ops_signal_incident SET reason = #{reason}, updated_at = #{now} WHERE id = #{id}")
    int updateReason(@Param("id") long id, @Param("reason") String reason, @Param("now") LocalDateTime now);

    /**
     * 这个范围里等着派发的事件退回普通的活跃事件：没有能接收批次的巡检员工时用，以后再来新信号会重新判断。
     * 重派等待的时间不动。返回退回的行数。
     */
    @Update("""
            UPDATE ops_signal_incident
               SET pending_dispatch = 0, pending_since = NULL, updated_at = #{now}
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND pending_dispatch = 1 AND current_batch_id IS NULL
            """)
    int withdrawPending(@Param("line") String line, @Param("environment") String environment, @Param("now") LocalDateTime now);

    /** 置为待派时记下开始等待的时间（攒批窗口从这里起算）；取消待派时清空。 */
    @Update("""
            UPDATE ops_signal_incident
               SET pending_dispatch = #{pending},
                   pending_since = CASE WHEN #{pendingAsInt} = 1 THEN COALESCE(pending_since, #{now}) ELSE NULL END,
                   next_dispatch_at = CASE WHEN #{pendingAsInt} = 1 THEN #{nextDispatchAt} ELSE next_dispatch_at END,
                   updated_at = #{now}
             WHERE id = #{id}
            """)
    int updatePending(@Param("id") long id, @Param("pending") boolean pending, @Param("pendingAsInt") int pendingAsInt,
                      @Param("nextDispatchAt") LocalDateTime nextDispatchAt, @Param("now") LocalDateTime now);

    /** 结束一轮，保留最近一轮的占位直至复现，以便串行判定晚到的信号。 */
    @Update("""
            UPDATE ops_signal_incident
               SET status = 'STOPPED', stopped_at = #{now}, stopped_by = #{operator}, stop_reason = #{reason}, disposition = #{disposition},
                   recovered_through = #{through}, pending_dispatch = 0, current_batch_id = NULL, pending_since = NULL,
                   next_dispatch_at = NULL, below_since = NULL, normal_count = 0, updated_at = #{now}
             WHERE id = #{id} AND status = 'ACTIVE' AND active_key = 0
            """)
    int stop(@Param("id") long id, @Param("now") LocalDateTime now, @Param("operator") String operator,
             @Param("reason") String reason, @Param("through") LocalDateTime through, @Param("disposition") String disposition);

    @Update("""
            UPDATE ops_signal_incident SET activity = #{activity}, spike_count = #{spikeCount}, spiked_at = #{spikedAt},
                   below_since = #{belowSince}, fell_at = #{fellAt}, updated_at = #{updatedAt}
             WHERE id = #{id} AND status = 'ACTIVE'
            """)
    int updateActivity(SignalIncidentEntity incident);

    @Update("UPDATE ops_signal_incident SET normal_count = #{count} WHERE id = #{id} AND status = 'ACTIVE'")
    int normalCount(@Param("id") long id, @Param("count") int count);

    /** 只读当前代表行，防止把其他轮次的任务恢复证据套到本轮。 */
    record TaskWatch(Long id, Long signalId, String sourceEventId, String title, String errorType, String message,
                     LocalDateTime occurredAt, String serviceName) { }

    @Select("""
            SELECT i.id, e.id AS signalId, e.source_event_id AS sourceEventId, e.title, e.error_type AS errorType,
                   e.message, e.occurred_at AS occurredAt, e.service_name AS serviceName
              FROM ops_signal_incident i JOIN ops_system_alert_event e ON e.id = i.representative_signal_id AND e.incident_id = i.id
             WHERE i.business_line_code = #{line} AND i.environment_code = #{env} AND i.status = 'ACTIVE'
               AND i.source_code = 'XXL_JOB_TASK' AND i.active_key = 0
               AND SUBSTRING(e.source_event_id, 1, LENGTH(#{database}) + 1) = CONCAT(#{database}, ':')
             ORDER BY i.id
            """)
    List<TaskWatch> taskWatches(@Param("line") String line, @Param("env") String env, @Param("database") String database);

    @Select("""
            SELECT source_event_id FROM ops_system_alert_event
             WHERE incident_id = #{id} AND source_type = 'XXL_JOB_TASK' AND error_type = 'STUCK'
             ORDER BY id
            """)
    List<String> stuckExecutions(@Param("id") long id);

    @Select("""
            SELECT id FROM ops_signal_incident
             WHERE source_code = 'XXL_JOB_TASK' AND business_line_code = 'BL000000' AND service_name = 'xxljob-collect'
               AND logger_name = '采集通道不可用' AND environment_code = #{environment} AND status = 'ACTIVE'
             ORDER BY id
            """)
    List<Long> channelIncidents(@Param("environment") String environment);

    @Insert("""
            INSERT INTO ops_signal_failed_monitor(environment_code, monitor_id, failed_at)
            VALUES (#{environment}, #{monitor}, #{now})
            ON DUPLICATE KEY UPDATE failed_at = #{now}
            """)
    void rememberFailure(@Param("environment") String environment, @Param("monitor") Long monitor, @Param("now") LocalDateTime now);

    @Select("SELECT monitor_id FROM ops_signal_failed_monitor WHERE environment_code = #{environment} FOR UPDATE")
    List<Long> failedMonitors(@Param("environment") String environment);

    @Delete("DELETE FROM ops_signal_failed_monitor WHERE environment_code = #{environment} AND failed_at <= #{now}")
    void clearFailures(@Param("environment") String environment, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ops_signal_incident SET normal_count = normal_count + 1, last_normal_at = #{round}
             WHERE id = #{id} AND status = 'ACTIVE' AND (last_normal_at IS NULL OR last_normal_at < #{round})
            """)
    int recordNormal(@Param("id") long id, @Param("round") LocalDateTime round);

    @Select("SELECT id FROM ops_signal_incident WHERE status = 'ACTIVE' AND activity = 'SPIKE' ORDER BY id")
    List<Long> spiking();

    @Select("SELECT id FROM ops_signal_incident WHERE related_ticket_id = #{ticketId} AND status = 'ACTIVE' ORDER BY id")
    List<Long> activeForTicket(@Param("ticketId") long ticketId);

    /** 尚无专属恢复依据的第三方日志类来源沿用原静默规则。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE status = 'ACTIVE' AND last_seen_at < #{threshold} AND pending_dispatch = 0 AND current_batch_id IS NULL
               AND signal_type = 'LOG' AND source_code NOT IN ('ELK','ELK_SLOW_SQL','XXL_JOB_TASK')
            """)
    List<SignalIncidentEntity> listStale(@Param("threshold") LocalDateTime threshold);

    /** 进入批次：清掉待派标记，记下当前批次；同一事件不会再进入别的未结束批次。 */
    @Update("""
            UPDATE ops_signal_incident
               SET pending_dispatch = 0, pending_since = NULL, current_batch_id = #{batchId}, last_batch_id = #{batchId},
                   last_dispatched_at = #{now}, dispatch_count = dispatch_count + 1, updated_at = #{now}
             WHERE id = #{id} AND status = 'ACTIVE' AND active_key = 0 AND pending_dispatch = 1 AND current_batch_id IS NULL
            """)
    int markDispatched(@Param("id") long id, @Param("batchId") long batchId, @Param("now") LocalDateTime now);

    /** 已被后续事件接替的旧事件只解除本批次关联，不再重派或改变新事件。 */
    @Update("UPDATE ops_signal_incident SET current_batch_id = NULL WHERE id = #{id} AND current_batch_id = #{batchId}")
    int detachBatch(@Param("id") long id, @Param("batchId") long batchId);

    /** 核实待办与物理状态独立。重派不能把已停止的事件重新标为活跃。 */
    @Update("""
            UPDATE ops_signal_incident
               SET current_batch_id = NULL,
                   pending_dispatch = #{pending},
                   pending_since = CASE WHEN #{pending} = 1 THEN #{now} ELSE NULL END,
                   next_dispatch_at = CASE WHEN #{pending} = 1 THEN #{nextDispatchAt} ELSE NULL END,
                   last_seen_at = GREATEST(last_seen_at, #{extendSeenAt}),
                   verified_at = #{verifiedAt},
                   verification_result = #{result},
                   verification_summary = #{summary},
                   updated_at = #{now}
             WHERE id = #{id}
            """)
    int settleAfterBatch(@Param("id") long id, @Param("pending") int pending, @Param("nextDispatchAt") LocalDateTime nextDispatchAt,
                         @Param("extendSeenAt") LocalDateTime extendSeenAt, @Param("verifiedAt") LocalDateTime verifiedAt,
                         @Param("result") String result, @Param("summary") String summary, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ops_signal_incident
               SET status = 'STOPPED', stopped_at = #{now}, recovered_through = #{now}, stopped_by = 'system',
                   disposition = 'SILENCE', stop_reason = '达到该日志来源的静默时长', pending_dispatch = 0, pending_since = NULL,
                   next_dispatch_at = NULL, below_since = NULL, updated_at = #{now}
             WHERE id = #{id} AND status = 'ACTIVE' AND last_seen_at < #{threshold}
               AND signal_type = 'LOG' AND source_code NOT IN ('ELK','ELK_SLOW_SQL','XXL_JOB_TASK')
               AND pending_dispatch = 0 AND current_batch_id IS NULL
            """)
    int stopIfQuiet(@Param("id") long id, @Param("threshold") LocalDateTime threshold, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_signal_incident SET related_ticket_id = #{ticketId}, updated_at = #{now} WHERE id = #{id} AND active_key = 0 AND status = 'ACTIVE'")
    int updateTicket(@Param("id") long id, @Param("ticketId") Long ticketId, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_signal_incident SET direct_notified_at = #{now}, updated_at = #{now} WHERE id = #{id}")
    int markDirectNotified(@Param("id") long id, @Param("now") LocalDateTime now);

    /** 人工标为噪声：事件关闭，不再派。 */
    @Update("""
            UPDATE ops_signal_incident
               SET status = 'STOPPED', disposition = 'NOISE', stopped_at = #{now}, stopped_by = #{operator},
                   stop_reason = LEFT(#{reason}, 1000), active_key = id, pending_dispatch = 0, pending_since = NULL, next_dispatch_at = NULL, current_batch_id = NULL,
                   dismissed_by = #{operator}, dismissed_at = #{now}, dismiss_reason = #{reason}, updated_at = #{now}
             WHERE id = #{id} AND status = 'ACTIVE'
            """)
    int dismiss(@Param("id") long id, @Param("operator") String operator, @Param("reason") String reason, @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND fingerprint = #{fingerprint} AND status = 'ACTIVE'
             ORDER BY id
            """)
    List<SignalIncidentEntity> listOpenByFingerprint(@Param("line") String line, @Param("environment") String environment,
                                                     @Param("fingerprint") String fingerprint);

    /** 等待派发的事件：待派标记为真，且重派间隔已过（攒批窗口由调用方按 pendingSince 判断）。按首次出现先后。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE status = 'ACTIVE' AND pending_dispatch = 1 AND (next_dispatch_at IS NULL OR next_dispatch_at <= #{now})
             ORDER BY first_seen_at, id
             LIMIT #{limit}
            """)
    List<SignalIncidentEntity> listPending(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("""
            SELECT COUNT(*) FROM ops_signal_incident
             WHERE business_line_code = #{line} AND environment_code = #{environment} AND pending_dispatch = 1
            """)
    long countPending(@Param("line") String line, @Param("environment") String environment);

    /** 同范围同指纹的其他事件（前序事件与历史核实结论），按最近出现倒序。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND fingerprint = #{fingerprint} AND id < #{exceptId} AND status != 'MERGED'
             ORDER BY id DESC LIMIT #{limit}
            """)
    List<SignalIncidentEntity> listRelated(@Param("line") String line, @Param("environment") String environment,
                                           @Param("fingerprint") String fingerprint, @Param("exceptId") long exceptId, @Param("limit") int limit);

    /** 同一个指纹在各业务线的事件（跨线关联）。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE fingerprint = #{fingerprint} AND business_line_code <> #{line}
             ORDER BY last_seen_at DESC LIMIT #{limit}
            """)
    List<SignalIncidentEntity> listOtherLines(@Param("fingerprint") String fingerprint, @Param("line") String line, @Param("limit") int limit);

    @Select("""
            SELECT i.* FROM ops_signal_incident i JOIN ops_signal_batch_item bi ON bi.incident_id = i.id
             WHERE bi.batch_id = #{batchId}
             ORDER BY bi.position
            """)
    List<SignalIncidentEntity> listByBatch(@Param("batchId") long batchId);

    String FILTERS = """
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="status != null and status != ''">
                <foreach collection='status.split(",")' item="phase" open="AND (" separator=" OR " close=")">
                  <choose>
                    <when test="phase == 'UNVERIFIED'">
                      status = 'ACTIVE' AND (verification_result = 'UNVERIFIED' OR pending_dispatch = 1 OR current_batch_id IS NOT NULL)
                    </when>
                    <when test="phase == 'DISCOVERED'">status = 'ACTIVE' AND signal_count = 1 AND recurrence_count = 0</when>
                    <when test="phase == 'RECURRENT'">status = 'ACTIVE' AND signal_count = 1 AND recurrence_count > 0</when>
                    <when test="phase == 'SPIKE' or phase == 'FALLING'">status = 'ACTIVE' AND activity = #{phase}</when>
                    <when test="phase == 'LIVE'">status = 'ACTIVE' AND signal_count > 1 AND activity = 'NORMAL'</when>
                    <otherwise>status = #{phase}</otherwise>
                  </choose>
                </foreach>
              </if>
              <if test="reason != null and reason != ''"> AND reason = #{reason}</if>
              <if test="serviceName != null and serviceName != ''"> AND service_name = #{serviceName}</if>
              <if test="keyword != null and keyword != ''">
                AND (fingerprint LIKE CONCAT(#{keyword}, '%') OR representative_message LIKE CONCAT('%', #{keyword}, '%')
                     OR exception_class LIKE CONCAT('%', #{keyword}, '%'))
              </if>
             </where>
            """;

    record ActivityRange(LocalDateTime firstSeenAt, LocalDateTime firstSampleAt, long expectedCount) {}
    record ActivityCount(int slot, long hits) {}

    // 和事件列表使用同一业务线、环境、指纹。先按事件编号限定轮次，再汇总完整明细。
    String TREND_ROUNDS = """
             WHERE i.business_line_code = #{event.businessLineCode} AND i.environment_code = #{event.environmentCode}
               AND i.fingerprint = #{event.fingerprint} AND i.id &lt;= #{event.id}
            """;
    String TREND_SCOPE = " JOIN ops_signal_incident i ON i.id = s.incident_id " + TREND_ROUNDS;

    // 与分段统计共用样本，避免早期登记滞后漏掉第一批信号，恢复翻转不算异常。
    String TREND_SAMPLES = """
               <choose>
                <when test="event.signalType == 'STATE'">
                  SELECT LEAST(s.created_at, s.processed_at) AS sampled_at FROM ops_monitor_status_transition s
            """ + TREND_SCOPE + """
                   AND s.to_status = 'ERROR'
                  UNION ALL
                  SELECT LEAST(s.confirmed_at, s.confirmation_processed_at) AS sampled_at FROM ops_monitor_status_transition s
            """ + TREND_SCOPE + """
                   AND s.to_status = 'ERROR' AND s.confirmation_processed_at IS NOT NULL
                </when>
                <otherwise>
                  SELECT s.created_at AS sampled_at FROM ops_system_alert_event s
            """ + TREND_SCOPE + """
                </otherwise>
               </choose>
            """;

    @Select("<script>SELECT MIN(i.first_seen_at) AS first_seen_at, "
            + "(SELECT MIN(sampled_at) FROM (" + TREND_SAMPLES + ") samples) AS first_sample_at, "
            + "SUM(i.signal_count) AS expected_count FROM ops_signal_incident i " + TREND_ROUNDS + "</script>")
    ActivityRange activityRange(@Param("event") SignalIncidentEntity event);

    @Select("<script>" + """
            SELECT FLOOR(TIMESTAMPDIFF(SECOND, CAST(#{start} AS DATETIME), sampled_at) / #{step}) AS slot, COUNT(*) AS hits
              FROM (
            """ + TREND_SAMPLES + """
              ) samples
             WHERE sampled_at BETWEEN #{start} AND #{end}
             GROUP BY slot ORDER BY slot
            </script>
            """)
    List<ActivityCount> activityCounts(@Param("event") SignalIncidentEntity event, @Param("start") LocalDateTime start,
                                       @Param("end") LocalDateTime end, @Param("step") long step);

    // 按事件分组，先取当前轮次，再做状态、原因、关键词筛选与分页。旧轮不能把已复现的事件带回“已停止”中。
    // 仅按轮次自增编号确定先后，补采日志可能改变旧轮的 last_seen_at。
    String EVENT_GROUPS = """
            FROM ops_signal_incident i
            JOIN (
                SELECT business_line_code AS group_line, environment_code AS group_env, fingerprint AS group_fp,
                       MIN(id) AS event_id,
                       COALESCE(MAX(CASE WHEN status = 'ACTIVE' THEN id END),
                                MAX(CASE WHEN status != 'MERGED' THEN id END)) AS latest_incident_id,
                       COUNT(CASE WHEN status != 'MERGED' THEN 1 END) AS round_count,
                       COUNT(CASE WHEN status = 'MERGED' THEN 1 END) AS merged_count,
                       SUM(signal_count) AS total_signal_count, COUNT(DISTINCT related_ticket_id) AS ticket_count,
                       MIN(first_seen_at) AS event_first_seen_at
                  FROM ops_signal_incident
                 GROUP BY business_line_code, environment_code, fingerprint
            ) g
            """;

    String EVENT_HEADS = EVENT_GROUPS + " ON i.id = g.latest_incident_id ";

    @Select("<script>SELECT i.*, g.* " + EVENT_HEADS + FILTERS + """
             ORDER BY i.last_seen_at DESC, i.id DESC LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SignalEventView> listEvents(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
                                     @Param("status") String status, @Param("reason") String reason, @Param("serviceName") String serviceName,
                                     @Param("keyword") String keyword, @Param("limit") int limit, @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) " + EVENT_HEADS + FILTERS + "</script>")
    long countEvents(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
                     @Param("status") String status, @Param("reason") String reason, @Param("serviceName") String serviceName,
                     @Param("keyword") String keyword);

    /** 旧链接仍打开原轮次，摘要指向同一事件的最新轮次。 */
    @Select("""
            SELECT i.*, g.*,
                   (SELECT COUNT(*) FROM ops_signal_incident h
                     WHERE h.business_line_code = i.business_line_code AND h.environment_code = i.environment_code
                       AND h.fingerprint = i.fingerprint AND h.id < i.id) AS history_total
            """ + EVENT_GROUPS + """
                ON i.business_line_code = g.group_line AND i.environment_code = g.group_env AND i.fingerprint = g.group_fp
             WHERE i.id = #{id}
            """)
    SignalEventView findEventMember(@Param("id") long id);

    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND fingerprint = #{fingerprint} AND id < #{exceptId}
             ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}
            """)
    List<SignalIncidentEntity> listHistory(@Param("line") String line, @Param("environment") String environment,
                                            @Param("fingerprint") String fingerprint, @Param("exceptId") long exceptId,
                                            @Param("limit") int limit, @Param("offset") long offset);

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_signal_incident
            """ + FILTERS + """
             ORDER BY last_seen_at DESC, id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SignalIncidentEntity> list(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
                                    @Param("status") String status, @Param("reason") String reason, @Param("serviceName") String serviceName,
                                    @Param("keyword") String keyword, @Param("limit") int limit, @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM ops_signal_incident
            """ + FILTERS + """
            </script>
            """)
    long count(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
               @Param("status") String status, @Param("reason") String reason, @Param("serviceName") String serviceName,
               @Param("keyword") String keyword);
}
