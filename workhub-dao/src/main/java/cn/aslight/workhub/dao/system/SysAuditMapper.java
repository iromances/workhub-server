package cn.aslight.workhub.dao.system;

import cn.aslight.workhub.model.system.SysLoginLogResponse;
import cn.aslight.workhub.model.system.SysOperationLogResponse;
import cn.aslight.workhub.model.system.SysUserHistoryRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 系统审计数据访问接口。
 */
@Mapper
public interface SysAuditMapper {

    @Insert("""
            INSERT INTO sys_login_log (user_name, login_result, fail_reason, ip, user_agent)
            VALUES (#{userName}, #{loginResult}, #{failReason}, #{ip}, #{userAgent})
            """)
    int insertLoginLog(@Param("userName") String userName,
                       @Param("loginResult") String loginResult,
                       @Param("failReason") String failReason,
                       @Param("ip") String ip,
                       @Param("userAgent") String userAgent);

    @Insert("""
            INSERT INTO sys_operation_log (
                operator_user_name, permission_code, action_type, target_type, target_id,
                before_snapshot, after_snapshot, result, error_message, ip
            ) VALUES (
                #{operatorUserName}, #{permissionCode}, #{actionType}, #{targetType}, #{targetId},
                #{beforeSnapshot}, #{afterSnapshot}, #{result}, #{errorMessage}, #{ip}
            )
            """)
    int insertOperationLog(@Param("operatorUserName") String operatorUserName,
                           @Param("permissionCode") String permissionCode,
                           @Param("actionType") String actionType,
                           @Param("targetType") String targetType,
                           @Param("targetId") String targetId,
                           @Param("beforeSnapshot") String beforeSnapshot,
                           @Param("afterSnapshot") String afterSnapshot,
                           @Param("result") String result,
                           @Param("errorMessage") String errorMessage,
                           @Param("ip") String ip);

    @Select({
            "<script>",
            "SELECT id, user_name, login_result, fail_reason, ip, user_agent, occurred_at",
            "FROM sys_login_log",
            "<where>",
            "<if test='userName != null and userName != \"\"'>",
            "AND user_name = #{userName}",
            "</if>",
            "<if test='loginResult != null and loginResult != \"\"'>",
            "AND login_result = #{loginResult}",
            "</if>",
            "</where>",
            "ORDER BY occurred_at DESC",
            "LIMIT #{limit}",
            "</script>"
    })
    List<SysLoginLogResponse> findLoginLogs(@Param("userName") String userName,
                                            @Param("loginResult") String loginResult,
                                            @Param("limit") int limit);

    @Select({
            "<script>",
            "SELECT id, operator_user_name, permission_code, action_type, target_type, target_id, before_snapshot, after_snapshot,",
            "result, error_message, ip, occurred_at",
            "FROM sys_operation_log",
            "<where>",
            "<if test='operatorUserName != null and operatorUserName != \"\"'>",
            "AND operator_user_name = #{operatorUserName}",
            "</if>",
            "<if test='permissionCode != null and permissionCode != \"\"'>",
            "AND permission_code = #{permissionCode}",
            "</if>",
            "<if test='result != null and result != \"\"'>",
            "AND result = #{result}",
            "</if>",
            "</where>",
            "ORDER BY occurred_at DESC",
            "LIMIT #{limit}",
            "</script>"
    })
    List<SysOperationLogResponse> findOperationLogs(@Param("operatorUserName") String operatorUserName,
                                                    @Param("permissionCode") String permissionCode,
                                                    @Param("result") String result,
                                                    @Param("limit") int limit);

    /**
     * 账号历史的取数范围：登录日志按账号名、操作日志按 SYS_USER 目标 ID，合并为一个派生表后分页。
     * category 取 ALL、LOGIN、PROFILE、STATUS、ROLE、PASSWORD、OTHER；登录分支只有 ALL 和 LOGIN 时参与，
     * 操作分支在 LOGIN 以外的分类下参与。两个分支都有的列以外恒为空，行映射不依赖列类型。
     */
    String USER_HISTORY_FROM = """
            FROM (
            <if test="includeLogin">
              SELECT 'LOGIN' AS kind, l.id AS log_id, CONCAT('LOGIN_', l.login_result) AS action, l.user_name AS operator_user_name,
                     l.fail_reason AS detail, NULL AS before_snapshot, NULL AS after_snapshot, l.ip, l.user_agent, l.occurred_at
                FROM sys_login_log l
               WHERE l.user_name = #{userName}
            </if>
            <if test="includeLogin and includeOperation">
              UNION ALL
            </if>
            <if test="includeOperation">
              SELECT 'OPERATION' AS kind, o.id AS log_id, o.action_type AS action, o.operator_user_name,
                     o.error_message AS detail, o.before_snapshot, o.after_snapshot, o.ip, NULL AS user_agent, o.occurred_at
                FROM sys_operation_log o
               WHERE o.target_type = 'SYS_USER'
                 AND o.target_id = #{targetId}
              <choose>
                <when test="category == 'PROFILE'">
                  AND o.action_type IN ('CREATE', 'UPDATE', 'UPDATE_PROFILE', 'UPLOAD_AVATAR')
                </when>
                <when test="category == 'STATUS'">
                  AND o.action_type = 'STATUS'
                </when>
                <when test="category == 'ROLE'">
                  AND o.action_type = 'ASSIGN_ROLE'
                </when>
                <when test="category == 'PASSWORD'">
                  AND o.action_type IN ('RESET_PASSWORD', 'UPDATE_PASSWORD', 'CHANGE_PASSWORD')
                </when>
                <when test="category == 'OTHER'">
                  AND o.action_type NOT IN ('CREATE', 'UPDATE', 'UPDATE_PROFILE', 'UPLOAD_AVATAR', 'STATUS', 'ASSIGN_ROLE',
                                           'RESET_PASSWORD', 'UPDATE_PASSWORD', 'CHANGE_PASSWORD')
                </when>
              </choose>
            </if>
            ) h
            """;

    @Select("""
            <script>
            SELECT h.kind, h.log_id, h.action, h.operator_user_name, h.detail, h.before_snapshot, h.after_snapshot,
                   h.ip, h.user_agent, h.occurred_at
            """ + USER_HISTORY_FROM + """
             ORDER BY h.occurred_at DESC, h.kind ASC, h.log_id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<SysUserHistoryRow> findUserHistory(@Param("userName") String userName,
                                            @Param("targetId") String targetId,
                                            @Param("includeLogin") boolean includeLogin,
                                            @Param("includeOperation") boolean includeOperation,
                                            @Param("category") String category,
                                            @Param("offset") int offset,
                                            @Param("limit") int limit);

    @Select("<script> SELECT COUNT(*) " + USER_HISTORY_FROM + " </script>")
    long countUserHistory(@Param("userName") String userName,
                          @Param("targetId") String targetId,
                          @Param("includeLogin") boolean includeLogin,
                          @Param("includeOperation") boolean includeOperation,
                          @Param("category") String category);
}
