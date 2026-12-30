package cn.aslight.workhub.dao.system;

import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 用户候选数据访问接口。
 *
 * <p>身份唯一来源是账号管理（sys_user），业务表里的 user_name 字符串都以该表为准做展示映射。</p>
 */
@Mapper
public interface UserMapper {

    /**
     * 活跃登录账号候选，作为全系统选人入口的唯一数据源。
     */
    @Select("""
            SELECT user_name AS userName,
                   display_name AS displayName,
                   NULL AS businessLine
            FROM sys_user
            WHERE status = 'ACTIVE'
              AND deleted = 0
            ORDER BY user_name ASC
            """)
    List<UserOptionResponse> findActiveUsers();

    /**
     * 显示名完全相同的启用账号（REQ-d4ba7da5：企微审批表单里填的是姓名）。
     * 返回列表由调用方判断：恰好一个才算对上，没有或重名都换不成账号。
     */
    @Select("""
            SELECT user_name AS userName,
                   display_name AS displayName,
                   NULL AS businessLine
            FROM sys_user
            WHERE status = 'ACTIVE'
              AND deleted = 0
              AND display_name = #{displayName}
            ORDER BY user_name ASC
            """)
    List<UserOptionResponse> findActiveByDisplayName(@Param("displayName") String displayName);

    /**
     * 有某个权限码的启用账号（REQ-d4ba7da5：需求单的开发负责人、质量负责人候选）。
     * 只算启用角色直接授出的权限，不展开停用目录的下级。
     */
    @Select("""
            SELECT DISTINCT u.user_name AS userName,
                   u.display_name AS displayName,
                   NULL AS businessLine
            FROM sys_user u
            JOIN sys_user_role ur ON ur.user_id = u.id
            JOIN sys_role r ON r.id = ur.role_id AND r.enabled = 1
            JOIN sys_role_permission rp ON rp.role_id = r.id
            JOIN sys_permission p ON p.permission_code = rp.permission_code AND p.enabled = 1
            WHERE u.status = 'ACTIVE'
              AND u.deleted = 0
              AND p.permission_code = #{permissionCode}
            ORDER BY u.user_name ASC
            """)
    List<UserOptionResponse> findActiveByPermission(@Param("permissionCode") String permissionCode);

    /**
     * 活跃登录账号的身份三元组（账号名、显示名、邮箱），用于把 git 提交作者对到 WorkHub 账号。
     */
    @Select("""
            SELECT user_name AS userName,
                   display_name AS displayName,
                   email AS email
            FROM sys_user
            WHERE status = 'ACTIVE'
              AND deleted = 0
            ORDER BY user_name ASC
            """)
    List<UserIdentity> findActiveUserIdentities();

    /**
     * 按邮箱找启用的账号（REQ-f28567e3，接入平台发起人解析的第二条规则）。邮箱忽略大小写。
     * 邮箱列没有唯一约束，可能查出多个，调用方要求数量恰好是一个才算对应上。
     */
    @Select("""
            SELECT user_name AS userName,
                   display_name AS displayName,
                   email AS email
            FROM sys_user
            WHERE LOWER(email) = LOWER(#{email})
              AND status = 'ACTIVE'
              AND deleted = 0
            ORDER BY user_name ASC
            """)
    List<UserIdentity> findActiveByEmail(@Param("email") String email);

    /**
     * 按用户名找启用的账号（REQ-f28567e3，接入平台发起人解析的第三条规则）。用户名在库里唯一，最多一条。
     */
    @Select("""
            SELECT user_name AS userName,
                   display_name AS displayName,
                   email AS email
            FROM sys_user
            WHERE user_name = #{userName}
              AND status = 'ACTIVE'
              AND deleted = 0
            """)
    UserIdentity findActiveByUserName(@Param("userName") String userName);

    @Select("""
            SELECT m.member_user_name AS userName,
                   u.display_name AS displayName,
                   bl.business_line_name AS businessLine
            FROM pm_business_line_member m
            JOIN pm_business_line bl ON bl.business_line_code = m.business_line_code
            LEFT JOIN sys_user u ON u.user_name = m.member_user_name AND u.deleted = 0
            WHERE (m.business_line_code = #{businessLine}
                   OR bl.business_line_name = #{businessLine})
              AND m.enabled = 1
            ORDER BY m.id ASC
            """)
    List<UserOptionResponse> findBusinessLineMembers(@Param("businessLine") String businessLine);

    /**
     * 查询指定用户已启用的业务线编码列表（用于角色 MCP 授权的 MEMBER_ONLY 业务线范围判定）。
     */
    @Select("""
            SELECT DISTINCT m.business_line_code
            FROM pm_business_line_member m
            JOIN pm_business_line bl ON bl.business_line_code = m.business_line_code
            WHERE m.member_user_name = #{userName}
              AND m.enabled = 1
              AND bl.enabled = 1
            ORDER BY m.business_line_code ASC
            """)
    List<String> findEnabledBusinessLineCodesByUserName(@Param("userName") String userName);
}
