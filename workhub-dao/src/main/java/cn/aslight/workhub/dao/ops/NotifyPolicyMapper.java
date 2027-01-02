package cn.aslight.workhub.dao.ops;

import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 通报策略 Mapper（REQ-8537152e）。 */
@Mapper
public interface NotifyPolicyMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, severity, channels,
            respond_minutes, resolve_minutes, suppress_hours, target_type, progress_minutes, overdue_reminder_minutes,
            calendar_version, policy_version, created_by, created_at, updated_at
            """;

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_patrol_notify_policy
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
             </where>
             ORDER BY business_line_code, environment_code,
                      CASE severity WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END
            </script>
            """)
    List<NotifyPolicyEntity> list(@Param("businessLineCode") String businessLineCode);

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_notify_policy WHERE id = #{id}")
    NotifyPolicyEntity findById(@Param("id") Long id);

    /** 精确匹配业务线、环境与级别的策略；调用方负责在“指定环境”与“全部环境（空串）”之间回退。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_patrol_notify_policy
             WHERE business_line_code = #{businessLineCode}
               AND environment_code = #{environmentCode}
               AND severity = #{severity}
            """)
    NotifyPolicyEntity find(@Param("businessLineCode") String businessLineCode,
                            @Param("environmentCode") String environmentCode,
                            @Param("severity") String severity);

    @Insert("""
            INSERT INTO ops_patrol_notify_policy(
              business_line_code, environment_code, severity, channels,
              respond_minutes, resolve_minutes, suppress_hours, target_type, progress_minutes, overdue_reminder_minutes,
              calendar_version, policy_version, created_by, created_at, updated_at
            ) VALUES (
              #{businessLineCode}, #{environmentCode}, #{severity}, #{channels},
              #{respondMinutes}, #{resolveMinutes}, #{suppressHours}, #{targetType}, #{progressMinutes}, #{overdueReminderMinutes},
              #{calendarVersion}, 1, #{createdBy}, #{createdAt}, #{updatedAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(NotifyPolicyEntity entity);

    /** 业务线、环境、级别与渠道、时限都更新。前三项是唯一键，改成与另一条策略都相同时由服务层先查一遍给出提示。 */
    @Update("""
            UPDATE ops_patrol_notify_policy
               SET business_line_code = #{businessLineCode},
                   environment_code = #{environmentCode},
                   severity = #{severity},
                   channels = #{channels},
                   respond_minutes = #{respondMinutes},
                   resolve_minutes = #{resolveMinutes},
                   suppress_hours = #{suppressHours},
                   target_type = #{targetType}, progress_minutes = #{progressMinutes},
                   overdue_reminder_minutes = #{overdueReminderMinutes},
                   calendar_version = #{calendarVersion}, policy_version = COALESCE(policy_version, 0) + 1,
                   updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int update(NotifyPolicyEntity entity);

    @Delete("DELETE FROM ops_patrol_notify_policy WHERE id = #{id}")
    int delete(@Param("id") Long id);
}
