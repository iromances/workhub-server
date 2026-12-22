package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 指纹字典 Mapper（REQ-8537152e）。四个键（业务线、环境、服务、指纹）联合唯一，只增不删。 */
@Mapper
public interface SignalFingerprintMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, service_name, fingerprint, signal_type, category, handling_note,
            related_ticket_id, degraded, exception_class, app_frame, logger_name, message_template, representative_message,
            first_seen_at, last_seen_at, total_count, seen_days, recent_day_counts, last_incident_id, verified_count, created_at, updated_at
            """;

    @Select("SELECT " + COLUMNS + """
              FROM ops_signal_fingerprint
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND service_name = #{service} AND fingerprint = #{fingerprint}
            """)
    SignalFingerprintEntity find(@Param("line") String line, @Param("environment") String environment,
                                 @Param("service") String service, @Param("fingerprint") String fingerprint);

    @Select("SELECT " + COLUMNS + " FROM ops_signal_fingerprint WHERE id = #{id}")
    SignalFingerprintEntity findById(@Param("id") Long id);

    @Insert("""
            INSERT INTO ops_signal_fingerprint(business_line_code, environment_code, service_name, fingerprint, signal_type, category,
                                               degraded, exception_class, app_frame, logger_name, message_template, representative_message,
                                               first_seen_at, last_seen_at, total_count, seen_days, recent_day_counts, last_incident_id,
                                               created_at, updated_at)
            VALUES (#{businessLineCode}, #{environmentCode}, #{serviceName}, #{fingerprint}, #{signalType}, #{category},
                    #{degraded}, #{exceptionClass}, #{appFrame}, #{loggerName}, #{messageTemplate}, #{representativeMessage},
                    #{firstSeenAt}, #{lastSeenAt}, #{totalCount}, #{seenDays}, #{recentDayCounts}, #{lastIncidentId},
                    #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SignalFingerprintEntity entity);

    /** 新信号到达：累计次数、刷新最近出现、更新每日次数与最近事件。 */
    @Update("""
            UPDATE ops_signal_fingerprint
               SET total_count = total_count + #{count},
                   last_seen_at = #{lastSeenAt},
                   seen_days = #{seenDays},
                   recent_day_counts = #{recentDayCounts},
                   last_incident_id = #{incidentId},
                   updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int accumulate(@Param("id") long id, @Param("count") long count, @Param("lastSeenAt") LocalDateTime lastSeenAt,
                   @Param("seenDays") int seenDays, @Param("recentDayCounts") String recentDayCounts,
                   @Param("incidentId") long incidentId, @Param("updatedAt") LocalDateTime updatedAt);

    @Update("""
            UPDATE ops_signal_fingerprint
               SET category = #{category}, handling_note = #{note}, related_ticket_id = #{ticketId}, updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int updateCategory(@Param("id") long id, @Param("category") String category, @Param("note") String note,
                       @Param("ticketId") Long ticketId, @Param("updatedAt") LocalDateTime updatedAt);

    /** 只有取得有效结论才累计核实次数。 */
    @Update("UPDATE ops_signal_fingerprint SET verified_count = COALESCE(verified_count, 0) + 1, updated_at = #{now} WHERE id = #{id}")
    int bumpVerified(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_signal_fingerprint SET related_ticket_id = #{ticketId}, updated_at = #{updatedAt} WHERE id = #{id}")
    int updateTicket(@Param("id") long id, @Param("ticketId") Long ticketId, @Param("updatedAt") LocalDateTime updatedAt);

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_signal_fingerprint
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="category != null and category != ''"> AND category = #{category}</if>
              <if test="keyword != null and keyword != ''">
                AND (service_name LIKE CONCAT('%', #{keyword}, '%') OR fingerprint LIKE CONCAT(#{keyword}, '%')
                     OR message_template LIKE CONCAT('%', #{keyword}, '%') OR exception_class LIKE CONCAT('%', #{keyword}, '%'))
              </if>
             </where>
             ORDER BY last_seen_at DESC, id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SignalFingerprintEntity> list(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
                                       @Param("category") String category, @Param("keyword") String keyword,
                                       @Param("limit") int limit, @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM ops_signal_fingerprint
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="category != null and category != ''"> AND category = #{category}</if>
              <if test="keyword != null and keyword != ''">
                AND (service_name LIKE CONCAT('%', #{keyword}, '%') OR fingerprint LIKE CONCAT(#{keyword}, '%')
                     OR message_template LIKE CONCAT('%', #{keyword}, '%') OR exception_class LIKE CONCAT('%', #{keyword}, '%'))
              </if>
             </where>
            </script>
            """)
    long count(@Param("businessLineCode") String businessLineCode, @Param("environmentCode") String environmentCode,
               @Param("category") String category, @Param("keyword") String keyword);

    /** 标噪声仅作用于本业务线和环境。 */
    @Select("SELECT " + COLUMNS + " FROM ops_signal_fingerprint WHERE business_line_code = #{line} AND environment_code = #{environment} AND fingerprint = #{fingerprint} ORDER BY last_seen_at DESC")
    List<SignalFingerprintEntity> listByFingerprint(@Param("line") String line, @Param("environment") String environment,
                                                    @Param("fingerprint") String fingerprint);

    /** 基数监控：某服务的字典里“首次出现在 since 之后”的指纹数超过 limit 的服务，说明对它的日志格式替换不够。 */
    @Select("""
            SELECT service_name AS serviceName, COUNT(*) AS total
              FROM ops_signal_fingerprint
             WHERE first_seen_at >= #{since}
             GROUP BY service_name
            HAVING COUNT(*) > #{limit}
            """)
    List<ServiceCardinality> highCardinalityServices(@Param("since") LocalDateTime since, @Param("limit") int limit);

    /** 服务在一段时间内新出现的指纹数。 */
    record ServiceCardinality(String serviceName, long total) {
    }
}
