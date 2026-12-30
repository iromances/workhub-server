package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.dao.system.SysPermissionMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * Agent 接入里与权限有关的一处查询（REQ-f28567e3 T-08）：谁持有某个权限码。分身密钥失效时要给 agent:integration:manage 的持有人发站内信。
 * 是否算持有与账号权限的计算口径一致（SysPermissionMapper.findPermissionCodesByUserId）：角色启用，权限点及其上级目录都启用。
 */
@Mapper
public interface ImPermissionUserMapper {

    /** 持有 permissionCode 的启用账号名，按账号名排序。 */
    @Select({
            SysPermissionMapper.NOT_UNDER_DISABLED,
            "SELECT DISTINCT u.user_name",
            "FROM sys_user u",
            "JOIN sys_user_role ur ON ur.user_id = u.id",
            "JOIN sys_role r ON r.id = ur.role_id AND r.enabled = 1",
            "JOIN sys_role_permission rp ON rp.role_id = r.id",
            "JOIN sys_permission p ON p.permission_code = rp.permission_code",
            "WHERE rp.permission_code = #{permissionCode}",
            "  AND u.status = 'ACTIVE' AND u.deleted = 0",
            "  AND " + SysPermissionMapper.EFFECTIVELY_ENABLED,
            "ORDER BY u.user_name ASC"
    })
    List<String> listActiveUserNamesWithPermission(@Param("permissionCode") String permissionCode);
}
