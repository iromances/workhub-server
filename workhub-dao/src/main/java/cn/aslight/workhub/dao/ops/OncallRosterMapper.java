package cn.aslight.workhub.dao.ops;

import cn.aslight.workhub.model.ops.OncallRosterEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 值班与责任表 Mapper（REQ-8537152e）。 */
@Mapper
public interface OncallRosterMapper {
    String COLUMNS = """
            id, business_line_code, environment_code, role, user_name, enabled, remark,
            created_by, created_at, updated_at
            """;

    @Select("<script>SELECT " + COLUMNS + """
              FROM ops_oncall_roster
             <where>
              <if test="businessLineCode != null and businessLineCode != ''"> AND business_line_code = #{businessLineCode}</if>
             </where>
             ORDER BY business_line_code, environment_code,
                      CASE role WHEN 'PRIMARY' THEN 0 WHEN 'BACKUP' THEN 1 WHEN 'DEV_OWNER' THEN 2 ELSE 3 END, id
            </script>
            """)
    List<OncallRosterEntity> list(@Param("businessLineCode") String businessLineCode);

    @Select("SELECT " + COLUMNS + " FROM ops_oncall_roster WHERE id = #{id}")
    OncallRosterEntity findById(@Param("id") Long id);

    /** 某业务线在某环境（空串为全部环境）下某一角色的全部启用记录，按创建先后。 */
    @Select("SELECT " + COLUMNS + """
              FROM ops_oncall_roster
             WHERE business_line_code = #{businessLineCode}
               AND environment_code = #{environmentCode}
               AND role = #{role}
               AND enabled = 1
             ORDER BY id
            """)
    List<OncallRosterEntity> listEnabled(@Param("businessLineCode") String businessLineCode,
                                         @Param("environmentCode") String environmentCode,
                                         @Param("role") String role);

    @Select("""
            SELECT COUNT(*) FROM ops_oncall_roster
             WHERE business_line_code = #{businessLineCode}
               AND environment_code = #{environmentCode}
               AND role = #{role}
               AND user_name = #{userName}
            """)
    long countByScopeRoleUser(@Param("businessLineCode") String businessLineCode,
                              @Param("environmentCode") String environmentCode,
                              @Param("role") String role,
                              @Param("userName") String userName);

    @Insert("""
            INSERT INTO ops_oncall_roster(
              business_line_code, environment_code, role, user_name, enabled, remark, created_by, created_at, updated_at
            ) VALUES (
              #{businessLineCode}, #{environmentCode}, #{role}, #{userName}, #{enabled}, #{remark}, #{createdBy}, #{createdAt}, #{updatedAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(OncallRosterEntity entity);

    /** 只更新是否启用与备注；业务线、环境、角色、用户是唯一键，不可修改。 */
    @Update("""
            UPDATE ops_oncall_roster
               SET enabled = #{enabled}, remark = #{remark}, updated_at = #{updatedAt}
             WHERE id = #{id}
            """)
    int update(OncallRosterEntity entity);

    @Delete("DELETE FROM ops_oncall_roster WHERE id = #{id}")
    int delete(@Param("id") Long id);
}
