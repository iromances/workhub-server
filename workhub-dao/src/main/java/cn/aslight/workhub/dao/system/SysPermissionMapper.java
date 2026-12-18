package cn.aslight.workhub.dao.system;

import cn.aslight.workhub.model.system.SysPermissionEntity;
import cn.aslight.workhub.model.system.SysRolePermissionEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 系统权限数据访问接口。
 */
@Mapper
public interface SysPermissionMapper {

    String COLUMNS = "id, permission_code, permission_name, permission_type, parent_code, route_path, api_method, api_pattern, "
            + "sort_order, enabled, visible, built_in, remark, created_at, updated_at";

    /** 带表别名 p 的同一组列，供需要自连接或过滤的查询使用。 */
    String P_COLUMNS = "p.id, p.permission_code, p.permission_name, p.permission_type, p.parent_code, p.route_path, p.api_method, "
            + "p.api_pattern, p.sort_order, p.enabled, p.visible, p.built_in, p.remark, p.created_at, p.updated_at";

    /**
     * 停用目录或菜单等于停用它的全部下级：递归算出停用节点的全部下级，这些节点与自身停用的节点都不再下发。
     * 需要放在语句开头，引用时用别名 p 表示当前权限点。
     */
    String NOT_UNDER_DISABLED =
            "WITH RECURSIVE disabled_descendant(permission_code) AS ("
            + "  SELECT permission_code FROM sys_permission WHERE enabled = 0"
            + "  UNION ALL"
            + "  SELECT child.permission_code FROM sys_permission child"
            + "  JOIN disabled_descendant parent ON parent.permission_code = child.parent_code"
            + ") ";

    String EFFECTIVELY_ENABLED =
            "p.enabled = 1 AND NOT EXISTS (SELECT 1 FROM disabled_descendant d WHERE d.permission_code = p.permission_code)";

    /** 权限树：默认只取启用项（上级停用的节点视为停用）并按 sort_order, id 排序；includeDisabled 时连停用项一起返回。 */
    @Select({
            "<script>",
            NOT_UNDER_DISABLED,
            "SELECT " + P_COLUMNS,
            "FROM sys_permission p",
            "<where>",
            "<if test='!includeDisabled'>",
            "AND " + EFFECTIVELY_ENABLED,
            "</if>",
            "</where>",
            "ORDER BY p.sort_order ASC, p.id ASC",
            "</script>"
    })
    List<SysPermissionEntity> findAll(@Param("includeDisabled") boolean includeDisabled);

    /** 侧边栏用：启用的目录与菜单节点。 */
    @Select({
            NOT_UNDER_DISABLED,
            "SELECT " + P_COLUMNS,
            "FROM sys_permission p",
            "WHERE p.permission_type IN ('DIR', 'MENU') AND " + EFFECTIVELY_ENABLED,
            "ORDER BY p.sort_order ASC, p.id ASC"
    })
    List<SysPermissionEntity> findMenuNodes();

    @Select("SELECT " + COLUMNS + " FROM sys_permission WHERE permission_code = #{permissionCode}")
    SysPermissionEntity findByCode(@Param("permissionCode") String permissionCode);

    @Select({
            NOT_UNDER_DISABLED,
            "SELECT p.permission_code",
            "FROM sys_permission p",
            "JOIN sys_role_permission rp ON rp.permission_code = p.permission_code",
            "JOIN sys_role r ON r.id = rp.role_id",
            "JOIN sys_user_role ur ON ur.role_id = r.id",
            "WHERE ur.user_id = #{userId}",
            "  AND r.enabled = 1",
            "  AND " + EFFECTIVELY_ENABLED,
            "ORDER BY p.permission_code ASC"
    })
    List<String> findPermissionCodesByUserId(@Param("userId") Long userId);

    @Select("""
            SELECT p.permission_code
            FROM sys_permission p
            JOIN sys_role_permission rp ON rp.permission_code = p.permission_code
            WHERE rp.role_id = #{roleId}
              AND p.enabled = 1
            ORDER BY p.permission_code ASC
            """)
    List<String> findPermissionCodesByRoleId(@Param("roleId") Long roleId);

    /** 一个角色的全部授权编码，包含树外的历史编码和已停用的编码。 */
    @Select("""
            SELECT permission_code
            FROM sys_role_permission
            WHERE role_id = #{roleId}
            ORDER BY permission_code ASC
            """)
    List<String> findRoleGrantCodes(@Param("roleId") Long roleId);

    /** 全部角色的授权，一次取出。 */
    @Select("""
            SELECT id, role_id, permission_code, created_at
            FROM sys_role_permission
            ORDER BY role_id ASC, permission_code ASC
            """)
    List<SysRolePermissionEntity> findAllRoleGrants();

    /** 仍有该授权的角色数，包含停用角色；删除权限点前据此拦截。 */
    @Select("SELECT COUNT(DISTINCT role_id) FROM sys_role_permission WHERE permission_code = #{permissionCode}")
    int countRoleGrants(@Param("permissionCode") String permissionCode);

    @Select("SELECT COUNT(*) FROM sys_permission WHERE parent_code = #{permissionCode}")
    int countChildren(@Param("permissionCode") String permissionCode);

    @Delete("DELETE FROM sys_role_permission WHERE role_id = #{roleId}")
    int deleteRolePermissions(@Param("roleId") Long roleId);

    @Delete("DELETE FROM sys_role_permission WHERE role_id = #{roleId} AND permission_code = #{permissionCode}")
    int deleteRolePermission(@Param("roleId") Long roleId, @Param("permissionCode") String permissionCode);

    @Insert({
            "<script>",
            "INSERT INTO sys_role_permission (role_id, permission_code) VALUES",
            "<foreach collection='permissionCodes' item='permissionCode' separator=','>",
            "(#{roleId}, #{permissionCode})",
            "</foreach>",
            "</script>"
    })
    int insertRolePermissions(@Param("roleId") Long roleId,
                              @Param("permissionCodes") List<String> permissionCodes);

    @Insert("""
            INSERT INTO sys_permission (permission_code, permission_name, permission_type, parent_code, route_path,
                                        sort_order, enabled, visible, built_in, remark)
            VALUES (#{permissionCode}, #{permissionName}, #{permissionType}, #{parentCode}, #{routePath},
                    #{sortOrder}, #{enabled}, #{visible}, #{builtIn}, #{remark})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SysPermissionEntity entity);

    /** 编码与类型创建后不能修改，不在更新列里。 */
    @Update("""
            UPDATE sys_permission
            SET permission_name = #{permissionName},
                parent_code = #{parentCode},
                route_path = #{routePath},
                visible = #{visible},
                sort_order = #{sortOrder},
                remark = #{remark},
                updated_at = CURRENT_TIMESTAMP
            WHERE permission_code = #{permissionCode}
            """)
    int update(SysPermissionEntity entity);

    @Update("""
            UPDATE sys_permission
            SET enabled = #{enabled},
                updated_at = CURRENT_TIMESTAMP
            WHERE permission_code = #{permissionCode}
            """)
    int updateStatus(@Param("permissionCode") String permissionCode, @Param("enabled") boolean enabled);

    @Update("""
            UPDATE sys_permission
            SET sort_order = #{sortOrder},
                updated_at = CURRENT_TIMESTAMP
            WHERE permission_code = #{permissionCode}
            """)
    int updateSortOrder(@Param("permissionCode") String permissionCode, @Param("sortOrder") int sortOrder);

    @Delete("DELETE FROM sys_permission WHERE permission_code = #{permissionCode}")
    int deleteByCode(@Param("permissionCode") String permissionCode);
}
