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
