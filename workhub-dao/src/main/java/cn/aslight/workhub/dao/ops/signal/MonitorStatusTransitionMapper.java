package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 监测状态翻转流水 Mapper（REQ-8537152e）。归并任务以流水 ID 为水位，只处理 ID 大于水位的行。 */
@Mapper
public interface MonitorStatusTransitionMapper {
    String COLUMNS = """
            id, monitor_type, monitor_id, object_key, business_line_code, environment_code, from_status, to_status,
            message, occurred_at, incident_id, processed_at, created_at
            """;

    @Insert("""
            INSERT INTO ops_monitor_status_transition(monitor_type, monitor_id, object_key, business_line_code, environment_code,
                                                      from_status, to_status, message, occurred_at, incident_id, processed_at)
            VALUES (#{monitorType}, #{monitorId}, #{objectKey}, #{businessLineCode}, #{environmentCode},
                    #{fromStatus}, #{toStatus}, #{message}, #{occurredAt}, #{incidentId}, #{processedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(MonitorStatusTransitionEntity entity);

    /** 水位之后的流水，按 ID 升序。已处理过的（processed_at 非空）不再读。 */
    @Select("SELECT " + COLUMNS + " FROM ops_monitor_status_transition WHERE id > #{afterId} AND processed_at IS NULL ORDER BY id LIMIT #{limit}")
    List<MonitorStatusTransitionEntity> findUnprocessedAfter(@Param("afterId") long afterId, @Param("limit") int limit);

    @Update("""
            UPDATE ops_monitor_status_transition
               SET processed_at = #{processedAt}, incident_id = #{incidentId}
             WHERE id = #{id}
            """)
    int markProcessed(@Param("id") long id, @Param("processedAt") LocalDateTime processedAt, @Param("incidentId") Long incidentId);

    @Select("SELECT COALESCE(MAX(id), 0) FROM ops_monitor_status_transition")
    long findMaxId();

    @Select("SELECT " + COLUMNS + """
              FROM ops_monitor_status_transition
             WHERE business_line_code = #{line} AND environment_code = #{environment}
               AND monitor_type = #{monitorType} AND object_key = #{objectKey}
             ORDER BY id DESC LIMIT 1
            """)
    MonitorStatusTransitionEntity findLatest(@Param("line") String line, @Param("environment") String environment,
                                               @Param("monitorType") String monitorType, @Param("objectKey") String objectKey);

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_monitor_status_transition
             <where>
              <if test="monitorType != null and monitorType != ''"> AND monitor_type = #{monitorType}</if>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
             </where>
             ORDER BY id DESC
             LIMIT #{limit}
            </script>
            """)
    List<MonitorStatusTransitionEntity> listRecent(@Param("monitorType") String monitorType, @Param("businessLineCode") String businessLineCode,
                                                   @Param("environmentCode") String environmentCode, @Param("limit") int limit);
}
