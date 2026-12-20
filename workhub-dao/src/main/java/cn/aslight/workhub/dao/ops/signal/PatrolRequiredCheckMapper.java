package cn.aslight.workhub.dao.ops.signal;

import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 应检清单 Mapper（REQ-8537152e）。业务线、环境、检查项代码联合唯一。 */
@Mapper
public interface PatrolRequiredCheckMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, check_code, category, title, params_json, evidence_requirement,
            default_severity, enabled, sort_order, origin, source_ticket_id, proposed_by, remark, created_by, updated_by,
            created_at, updated_at
            """;

    @Select("SELECT " + COLUMNS + " FROM ops_patrol_required_check WHERE id = #{id}")
    PatrolRequiredCheckEntity findById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + """
              FROM ops_patrol_required_check
             WHERE business_line_code = #{line} AND environment_code = #{environment} AND check_code = #{code}
            """)
    PatrolRequiredCheckEntity find(@Param("line") String line, @Param("environment") String environment, @Param("code") String code);

    /** 某条业务线在某个环境下启用的检查项，按排序号与创建先后。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_patrol_required_check
             WHERE business_line_code = #{line} AND environment_code = #{environment} AND enabled = 1
             ORDER BY sort_order, id
            """)
    List<PatrolRequiredCheckEntity> listEnabled(@Param("line") String line, @Param("environment") String environment);

    /** 这个范围（业务线可为 {@code *}、环境可为空串）下配过的检查项数，含停用与待确认的。 */
    @Select("SELECT COUNT(*) FROM ops_patrol_required_check WHERE business_line_code = #{line} AND environment_code = #{environment}")
    long countByScope(@Param("line") String line, @Param("environment") String environment);

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_patrol_required_check
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
              <if test="environmentCode != null and environmentCode != ''"> AND environment_code = #{environmentCode}</if>
              <if test="pending != null and pending"> AND enabled = 0 AND proposed_by IS NOT NULL</if>
             </where>
             ORDER BY business_line_code, environment_code, sort_order, id
            </script>
    """)
    List<PatrolRequiredCheckEntity> list(@Param("businessLineCode") String businessLineCode,
                                         @Param("environmentCode") String environmentCode,
                                         @Param("pending") Boolean pendingOnlyProposals);

    @Insert("""
            INSERT INTO ops_patrol_required_check(business_line_code, environment_code, check_code, category, title, params_json,
                                                   evidence_requirement, default_severity, enabled, sort_order, origin, source_ticket_id,
                                                   proposed_by, remark, created_by, updated_by, created_at, updated_at)
            VALUES (#{businessLineCode}, #{environmentCode}, #{checkCode}, #{category}, #{title}, #{paramsJson},
                    #{evidenceRequirement}, #{defaultSeverity}, #{enabled}, #{sortOrder}, #{origin}, #{sourceTicketId},
                    #{proposedBy}, #{remark}, #{createdBy}, #{updatedBy}, #{createdAt}, #{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(PatrolRequiredCheckEntity entity);

    /** 业务线、环境、编号与其余字段都更新。前三项联合唯一，改成与另一个检查项都相同时由服务层先查一遍给出提示。 */
    @Update("""
            UPDATE ops_patrol_required_check
               SET business_line_code = #{businessLineCode}, environment_code = #{environmentCode}, check_code = #{checkCode},
                   category = #{category}, title = #{title}, params_json = #{paramsJson}, evidence_requirement = #{evidenceRequirement},
                   default_severity = #{defaultSeverity}, enabled = #{enabled}, sort_order = #{sortOrder}, remark = #{remark},
                   updated_by = #{updatedBy}, updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int update(PatrolRequiredCheckEntity entity);

    @Delete("DELETE FROM ops_patrol_required_check WHERE id = #{id}")
    int delete(@Param("id") long id);
}
