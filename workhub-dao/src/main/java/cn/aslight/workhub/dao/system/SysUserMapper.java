package cn.aslight.workhub.dao.system;

import cn.aslight.workhub.model.system.SysUserEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 系统用户数据访问接口。
 */
@Mapper
public interface SysUserMapper {

    String COLUMNS = """
            id, user_name, display_name, email, mobile, wecom_userid, avatar_url, password_hash, status,
            must_change_password, login_fail_count, locked_until, last_login_at, last_login_ip, deleted, created_at, updated_at
            """;

    String LIST_FILTERS = """
            <if test='keyword != null and keyword != ""'>
            AND (user_name LIKE CONCAT('%', #{keyword}, '%') OR display_name LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            <if test='status != null and status != ""'>
            AND status = #{status}
            </if>
            <if test='wecomUnlinked'>
            AND wecom_userid IS NULL AND user_name != 'admin'
            </if>
            """;

    @Select("<script> SELECT COUNT(*) FROM sys_user WHERE deleted = 0 " + LIST_FILTERS + " </script>")
    long count(@Param("keyword") String keyword,
               @Param("status") String status,
               @Param("wecomUnlinked") boolean wecomUnlinked);

    /** 账号列表分页，按 id 升序；筛选条件与 count 一致。 */
    @Select("<script> SELECT " + COLUMNS + " FROM sys_user WHERE deleted = 0 " + LIST_FILTERS
            + " ORDER BY id ASC LIMIT #{limit} OFFSET #{offset} </script>")
    List<SysUserEntity> findPage(@Param("keyword") String keyword,
                                 @Param("status") String status,
                                 @Param("wecomUnlinked") boolean wecomUnlinked,
                                 @Param("offset") int offset,
                                 @Param("limit") int limit);

    @Select("""
            SELECT id, user_name, display_name, email, mobile, wecom_userid, avatar_url, password_hash, status,
                   must_change_password, login_fail_count, locked_until, last_login_at, last_login_ip, deleted, created_at, updated_at
            FROM sys_user
            WHERE id = #{id}
              AND deleted = 0
            """)
    SysUserEntity findById(@Param("id") Long id);

    @Select("""
            SELECT id, user_name, display_name, email, mobile, wecom_userid, avatar_url, password_hash, status,
                   must_change_password, login_fail_count, locked_until, last_login_at, last_login_ip, deleted, created_at, updated_at
            FROM sys_user
            WHERE user_name = #{userName}
              AND deleted = 0
            LIMIT 1
            """)
    SysUserEntity findByUserName(@Param("userName") String userName);

    /** 按企微 userid 找占用账号；与唯一键 uk_sys_user_wecom_userid 一致，不排除已删除账号。 */
    @Select("SELECT " + COLUMNS + " FROM sys_user WHERE wecom_userid = #{wecomUserid} LIMIT 1")
    SysUserEntity findByWecomUserid(@Param("wecomUserid") String wecomUserid);

    /** 按企微 userid 批量找账号，不排除已删除账号：已删除账号仍占着 userid，同步时不能再给这个 userid 建号。 */
    @Select("""
            <script>
            SELECT
            """ + COLUMNS + """
            FROM sys_user
            WHERE wecom_userid IN
            <foreach collection="userids" item="userid" open="(" separator="," close=")">#{userid}</foreach>
            </script>
            """)
    List<SysUserEntity> findByWecomUserids(@Param("userids") List<String> userids);

    /** 当前页已绑定且没有通讯录镜像的账号。由本地账号反查，不能用任意企微 ID 查询人员。 */
    @Select("""
            <script>
            SELECT u.wecom_userid FROM sys_user u
            WHERE u.deleted = 0 AND u.status = 'ACTIVE' AND u.wecom_userid IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM sys_wecom_member m WHERE m.wecom_userid = u.wecom_userid)
              AND u.id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY u.id
            </script>
            """)
    List<String> findLinkedUseridsWithoutMirror(@Param("ids") List<Long> ids);

    /** 还没有关联企微的账号，不含内置管理员；供同步服务寻找可关联的候选账号。 */
    @Select("SELECT " + COLUMNS + " FROM sys_user WHERE deleted = 0 AND wecom_userid IS NULL AND user_name != 'admin'")
    List<SysUserEntity> findUnlinked();

    /** 全部用户名，含已删除账号；唯一键 uk_sys_user_user_name 同样不排除已删除账号，自动建号时要避开。 */
    @Select("SELECT user_name FROM sys_user")
    List<String> findUserNames();

    @Insert("""
            INSERT INTO sys_user (
                user_name, display_name, email, mobile, wecom_userid, avatar_url, password_hash, status,
                must_change_password, login_fail_count, deleted
            ) VALUES (
                #{userName}, #{displayName}, #{email}, #{mobile}, #{wecomUserid}, #{avatarUrl}, #{passwordHash}, #{status},
                #{mustChangePassword}, 0, 0
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SysUserEntity entity);

    @Update("""
            UPDATE sys_user
            SET display_name = #{displayName},
                email = #{email},
                mobile = #{mobile},
                wecom_userid = #{wecomUserid},
                avatar_url = #{avatarUrl},
                status = #{status},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int update(SysUserEntity entity);

    @Update("""
            UPDATE sys_user
            SET display_name = #{displayName},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updateProfile(@Param("id") Long id, @Param("displayName") String displayName);

    @Update("""
            UPDATE sys_user
            SET avatar_url = #{avatarUrl},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updateAvatar(@Param("id") Long id, @Param("avatarUrl") String avatarUrl);

    @Update("""
            UPDATE sys_user
            SET status = #{status},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Update("""
            UPDATE sys_user
            SET password_hash = #{passwordHash},
                must_change_password = #{mustChangePassword},
                login_fail_count = 0,
                locked_until = NULL,
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updatePassword(@Param("id") Long id,
                       @Param("passwordHash") String passwordHash,
                       @Param("mustChangePassword") boolean mustChangePassword);

    @Update("""
            UPDATE sys_user
            SET login_fail_count = #{loginFailCount},
                locked_until = #{lockedUntil},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updateLoginFailure(@Param("id") Long id,
                           @Param("loginFailCount") int loginFailCount,
                           @Param("lockedUntil") LocalDateTime lockedUntil);

    @Update("""
            UPDATE sys_user
            SET login_fail_count = 0,
                locked_until = NULL,
                last_login_at = CURRENT_TIMESTAMP,
                last_login_ip = #{ip},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int markLoginSuccess(@Param("id") Long id, @Param("ip") String ip);

    @Delete("""
            UPDATE sys_user
            SET deleted = 1,
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int softDelete(@Param("id") Long id);
}
