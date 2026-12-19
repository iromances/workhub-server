package cn.aslight.workhub.dao.ops;

import cn.aslight.workhub.model.ops.PatrolAlertStateEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/** 巡检通报状态 Mapper（REQ-8537152e）。 */
@Mapper
public interface PatrolAlertStateMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, signature, severity, alert_count,
            first_alerted_at, last_alerted_at, resolved_at
            """;

    @Select("SELECT " + COLUMNS + """
              FROM ops_patrol_alert_state
             WHERE business_line_code = #{businessLineCode}
               AND environment_code = #{environmentCode}
               AND signature = #{signature}
            """)
    PatrolAlertStateEntity find(@Param("businessLineCode") String businessLineCode,
                                @Param("environmentCode") String environmentCode,
                                @Param("signature") String signature);

    @Insert("""
            INSERT INTO ops_patrol_alert_state(
              business_line_code, environment_code, signature, severity, alert_count,
              first_alerted_at, last_alerted_at, resolved_at
            ) VALUES (
              #{businessLineCode}, #{environmentCode}, #{signature}, #{severity}, #{alertCount},
              #{firstAlertedAt}, #{lastAlertedAt}, #{resolvedAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(PatrolAlertStateEntity entity);

    /** 再次通报：刷新级别与最近通报时间、累加次数，并清空恢复时间（重新进入通报中）。 */
    @Update("""
            UPDATE ops_patrol_alert_state
               SET severity = #{severity},
                   last_alerted_at = #{lastAlertedAt},
                   alert_count = alert_count + 1,
                   resolved_at = NULL
             WHERE id = #{id}
            """)
    int markAlerted(@Param("id") Long id,
                    @Param("severity") String severity,
                    @Param("lastAlertedAt") LocalDateTime lastAlertedAt);

    @Update("UPDATE ops_patrol_alert_state SET resolved_at = #{resolvedAt} WHERE id = #{id}")
    int markResolved(@Param("id") Long id, @Param("resolvedAt") LocalDateTime resolvedAt);
}
