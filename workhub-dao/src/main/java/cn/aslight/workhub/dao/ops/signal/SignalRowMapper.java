package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.model.ops.signal.SignalRowEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 信号表 ops_system_alert_event 的归并侧读写（REQ-8537152e）：按自增 ID 水位读增量、写回指纹与事件、按指纹取原始行，
 * 以及统一入口的写入。ELK 采集自己的写入路径不经过这里。
 */
@Mapper
public interface SignalRowMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, subsystem_name, service_name, log_level, event_category, title, message,
            error_type, stack_trace, trace_id, request_id, occurred_at, source_type, source_event_id, fingerprint, incident_id, created_at
            """;

    /** 水位之后的信号行（上限 maxId，避免读到自己刚写入的行）；归并任务单次最多 20000 行。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_system_alert_event
             WHERE id > #{afterId} AND id <= #{maxId}
             ORDER BY id
             LIMIT #{limit}
            """)
    List<SignalRowEntity> findAfter(@Param("afterId") long afterId, @Param("maxId") long maxId, @Param("limit") int limit);

    @Select("SELECT COALESCE(MAX(id), 0) FROM ops_system_alert_event")
    long findMaxId();

    @Select("SELECT COUNT(*) FROM ops_system_alert_event WHERE id > #{afterId} AND id <= #{maxId}")
    long countBetween(@Param("afterId") long afterId, @Param("maxId") long maxId);

    @Update("""
            <script>
            UPDATE ops_system_alert_event SET fingerprint = #{fingerprint}, incident_id = #{incidentId}
             WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int updateMergeResult(@Param("ids") List<Long> ids, @Param("fingerprint") String fingerprint, @Param("incidentId") Long incidentId);

    @Select("SELECT " + COLUMNS + " FROM ops_system_alert_event WHERE incident_id = #{id} ORDER BY id DESC LIMIT #{limit}")
    List<SignalRowEntity> findByIncident(@Param("id") long id, @Param("limit") int limit);

    /** 同范围同指纹的原始信号行，按时间倒序。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_system_alert_event
             WHERE business_line_code = #{line} AND environment_code = #{environment} AND fingerprint = #{fingerprint}
             ORDER BY id DESC
             LIMIT #{limit}
            """)
    List<SignalRowEntity> findByFingerprint(@Param("line") String line, @Param("environment") String environment,
                                            @Param("fingerprint") String fingerprint, @Param("limit") int limit);

    @Select("SELECT " + COLUMNS + " FROM ops_system_alert_event WHERE id = #{id}")
    SignalRowEntity findById(@Param("id") long id);

    /** 统一入口的写入：必须带源内唯一 ID，重复写入由唯一键 (source_event_id, business_line_code, environment_code, service_name) 拒绝。 */
    @Insert("""
            INSERT INTO ops_system_alert_event(business_line_code, environment_code, subsystem_name, service_name, log_level,
                                               event_category, title, message, error_type, stack_trace, trace_id, request_id,
                                               occurred_at, source_type, source_event_id, created_at)
            VALUES (#{businessLineCode}, #{environmentCode}, #{subsystemName}, #{serviceName}, #{logLevel},
                    #{eventCategory}, #{title}, #{message}, #{errorType}, #{stackTrace}, #{traceId}, #{requestId},
                    #{occurredAt}, #{sourceType}, #{sourceEventId}, #{createdAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SignalRowEntity entity);

    /** 某服务在 10 分钟窗口内不同指纹数的峰值（按库端本地时间切窗口），给运行指标用。 */
    @Select("""
            SELECT service_name AS serviceName, COUNT(DISTINCT fingerprint) AS total
              FROM ops_system_alert_event
             WHERE created_at >= #{since}
               AND fingerprint IS NOT NULL
             GROUP BY service_name
             ORDER BY total DESC
             LIMIT #{limit}
            """)
    List<cn.aslight.workhub.dao.ops.signal.SignalFingerprintMapper.ServiceCardinality> cardinalitySince(@Param("since") LocalDateTime since, @Param("limit") int limit);
}
