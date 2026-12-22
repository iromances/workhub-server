package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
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
            dismissed_by, dismissed_at, dismiss_reason, created_at, updated_at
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

    @Insert("""
            INSERT INTO ops_signal_incident(signal_type, source_code, monitor_type, object_key, fingerprint, business_line_code,
                                            environment_code, service_name, status, reason, active_key, first_seen_at, last_seen_at,
                                            signal_count, peak_per_minute, window_counts, representative_signal_id, representative_message,
                                            exception_class, app_frame, logger_name, message_template, previous_incident_id,
                                            created_at, updated_at)
            VALUES (#{signalType}, #{sourceCode}, #{monitorType}, #{objectKey}, #{fingerprint}, #{businessLineCode},
                    #{environmentCode}, #{serviceName}, #{status}, #{reason}, 0, #{firstSeenAt}, #{lastSeenAt},
                    #{signalCount}, #{peakPerMinute}, #{windowCounts}, #{representativeSignalId}, #{representativeMessage},
                    #{exceptionClass}, #{appFrame}, #{loggerName}, #{messageTemplate}, #{previousIncidentId},
                    #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SignalIncidentEntity entity);

    /** 新信号到达：累加次数与峰值、刷新最近出现、按需更新代表性日志。 */
    @Update("""
            UPDATE ops_signal_incident
               SET signal_count = signal_count + #{count},
                   last_seen_at = #{lastSeenAt},
                   peak_per_minute = GREATEST(peak_per_minute, #{peak}),
                   window_counts = #{windowCounts},
                   representative_signal_id = COALESCE(#{representativeSignalId}, representative_signal_id),
                   representative_message = COALESCE(#{representativeMessage}, representative_message),
                   updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int accumulate(@Param("id") long id, @Param("count") long count, @Param("lastSeenAt") LocalDateTime lastSeenAt,
                   @Param("peak") int peak, @Param("windowCounts") String windowCounts,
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

    @Update("UPDATE ops_signal_incident SET status = 'STOPPED', updated_at = #{now} WHERE id = #{id} AND status = 'ACTIVE'")
    int stop(@Param("id") long id, @Param("now") LocalDateTime now);

    /**
     * 一段时间没有新信号、也不在批次里的活跃事件，是「转为已停止」的候选。各范围的停止时间不同（有信号配置的按配置，
     * 其余按全局默认），由调用方逐个按自己的停止时间判断。
     */
    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE status = 'ACTIVE' AND last_seen_at < #{threshold} AND pending_dispatch = 0 AND current_batch_id IS NULL
            """)
    List<SignalIncidentEntity> listStale(@Param("threshold") LocalDateTime threshold);

    /** 进入批次：清掉待派标记，记下当前批次；同一事件不会再进入别的未结束批次。 */
    @Update("""
            UPDATE ops_signal_incident
               SET pending_dispatch = 0, current_batch_id = #{batchId}, last_batch_id = #{batchId},
                   last_dispatched_at = #{now}, dispatch_count = dispatch_count + 1, updated_at = #{now}
             WHERE id = #{id}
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
               SET status = 'STOPPED', updated_at = #{now}
             WHERE id = #{id} AND status = 'ACTIVE' AND last_seen_at < #{threshold}
            """)
    int stopIfQuiet(@Param("id") long id, @Param("threshold") LocalDateTime threshold, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_signal_incident SET related_ticket_id = #{ticketId}, updated_at = #{now} WHERE id = #{id}")
    int updateTicket(@Param("id") long id, @Param("ticketId") Long ticketId, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_signal_incident SET direct_notified_at = #{now}, updated_at = #{now} WHERE id = #{id}")
    int markDirectNotified(@Param("id") long id, @Param("now") LocalDateTime now);

    /** 人工标为噪声：事件关闭，不再派。 */
    @Update("""
            UPDATE ops_signal_incident
               SET status = 'DISMISSED', active_key = id, pending_dispatch = 0, next_dispatch_at = NULL, current_batch_id = NULL,
                   dismissed_by = #{operator}, dismissed_at = #{now}, dismiss_reason = #{reason}, updated_at = #{now}
             WHERE id = #{id}
            """)
    int dismiss(@Param("id") long id, @Param("operator") String operator, @Param("reason") String reason, @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND fingerprint = #{fingerprint} AND status IN ('ACTIVE', 'STOPPED')
             ORDER BY id
            """)
    List<SignalIncidentEntity> listOpenByFingerprint(@Param("line") String line, @Param("environment") String environment,
                                                     @Param("fingerprint") String fingerprint);

    /** 等待派发的事件：待派标记为真，且重派间隔已过（攒批窗口由调用方按 pendingSince 判断）。按首次出现先后。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_incident
             WHERE pending_dispatch = 1 AND (next_dispatch_at IS NULL OR next_dispatch_at <= #{now})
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
               AND fingerprint = #{fingerprint} AND id <> #{exceptId}
             ORDER BY last_seen_at DESC LIMIT #{limit}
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

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_signal_incident
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <choose>
                <when test="status == 'UNVERIFIED'">
                  AND status IN ('ACTIVE', 'STOPPED')
                  AND (verification_result = 'UNVERIFIED' OR pending_dispatch = 1 OR current_batch_id IS NOT NULL)
                </when>
                <when test="status != null and status != ''"> AND status = #{status}</when>
              </choose>
              <if test="reason != null and reason != ''"> AND reason = #{reason}</if>
              <if test="serviceName != null and serviceName != ''"> AND service_name = #{serviceName}</if>
              <if test="keyword != null and keyword != ''">
                AND (fingerprint LIKE CONCAT(#{keyword}, '%') OR representative_message LIKE CONCAT('%', #{keyword}, '%')
                     OR exception_class LIKE CONCAT('%', #{keyword}, '%'))
              </if>
             </where>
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
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <choose>
                <when test="status == 'UNVERIFIED'">
                  AND status IN ('ACTIVE', 'STOPPED')
                  AND (verification_result = 'UNVERIFIED' OR pending_dispatch = 1 OR current_batch_id IS NOT NULL)
                </when>
                <when test="status != null and status != ''"> AND status = #{status}</when>
              </choose>
              <if test="reason != null and reason != ''"> AND reason = #{reason}</if>
              <if test="serviceName != null and serviceName != ''"> AND service_name = #{serviceName}</if>
              <if test="keyword != null and keyword != ''">
                AND (fingerprint LIKE CONCAT(#{keyword}, '%') OR representative_message LIKE CONCAT('%', #{keyword}, '%')
                     OR exception_class LIKE CONCAT('%', #{keyword}, '%'))
              </if>
             </where>
            </script>
            """)
    long count(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
               @Param("status") String status, @Param("reason") String reason, @Param("serviceName") String serviceName,
               @Param("keyword") String keyword);
}
