package cn.aslight.workhub.dao.mcp;

import cn.aslight.workhub.model.mcp.McpRolePolicyEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 角色级 MCP 能力授权策略数据访问接口。
 */
@Mapper
public interface McpRolePolicyMapper {

    @Select("""
            SELECT id,
                   role_id,
                   enabled,
                   capability_groups_json,
                   allowed_tools_override_json,
                   denied_tools_json,
                   business_line_scope,
                   business_line_codes_json,
                   allow_prod_env,
                   allow_write_tools,
                   client_tiers_json,
                   remark,
                   updated_by,
                   created_at,
                   updated_at
            FROM mcp_role_policy
            ORDER BY role_id ASC
            """)
    List<McpRolePolicyEntity> findAll();

    @Select("""
            SELECT id,
                   role_id,
                   enabled,
                   capability_groups_json,
                   allowed_tools_override_json,
                   denied_tools_json,
                   business_line_scope,
                   business_line_codes_json,
                   allow_prod_env,
                   allow_write_tools,
                   client_tiers_json,
                   remark,
                   updated_by,
                   created_at,
                   updated_at
            FROM mcp_role_policy
            WHERE role_id = #{roleId}
            """)
    McpRolePolicyEntity findByRoleId(@Param("roleId") Long roleId);

    @Select("""
            <script>
            SELECT p.id,
                   p.role_id,
                   p.enabled,
                   p.capability_groups_json,
                   p.allowed_tools_override_json,
                   p.denied_tools_json,
                   p.business_line_scope,
                   p.business_line_codes_json,
                   p.allow_prod_env,
                   p.allow_write_tools,
                   p.client_tiers_json,
                   p.remark,
                   p.updated_by,
                   p.created_at,
                   p.updated_at
            FROM mcp_role_policy p
            JOIN sys_role r ON r.id = p.role_id
            WHERE p.enabled = 1
              AND r.enabled = 1
              AND p.role_id IN
              <foreach collection="roleIds" item="roleId" open="(" separator="," close=")">
                #{roleId}
              </foreach>
            ORDER BY p.role_id ASC
            </script>
            """)
    List<McpRolePolicyEntity> findEnabledByRoleIds(@Param("roleIds") List<Long> roleIds);

    @Insert("""
            INSERT INTO mcp_role_policy (
              role_id,
              enabled,
              capability_groups_json,
              allowed_tools_override_json,
              denied_tools_json,
              business_line_scope,
              business_line_codes_json,
              allow_prod_env,
              allow_write_tools,
              client_tiers_json,
              remark,
              updated_by
            ) VALUES (
              #{roleId},
              #{enabled},
              #{capabilityGroupsJson},
              #{allowedToolsOverrideJson},
              #{deniedToolsJson},
              #{businessLineScope},
              #{businessLineCodesJson},
              #{allowProdEnv},
              #{allowWriteTools},
              #{clientTiersJson},
              #{remark},
              #{updatedBy}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(McpRolePolicyEntity entity);

    @Update("""
            UPDATE mcp_role_policy
            SET enabled = #{enabled},
                capability_groups_json = #{capabilityGroupsJson},
                allowed_tools_override_json = #{allowedToolsOverrideJson},
                denied_tools_json = #{deniedToolsJson},
                business_line_scope = #{businessLineScope},
                business_line_codes_json = #{businessLineCodesJson},
                allow_prod_env = #{allowProdEnv},
                allow_write_tools = #{allowWriteTools},
                client_tiers_json = #{clientTiersJson},
                remark = #{remark},
                updated_by = #{updatedBy},
                updated_at = CURRENT_TIMESTAMP
            WHERE role_id = #{roleId}
            """)
    int updateByRoleId(McpRolePolicyEntity entity);

    @Delete("DELETE FROM mcp_role_policy WHERE role_id = #{roleId}")
    int deleteByRoleId(@Param("roleId") Long roleId);
}
