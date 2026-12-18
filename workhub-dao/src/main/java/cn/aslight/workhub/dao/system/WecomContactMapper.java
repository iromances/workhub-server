package cn.aslight.workhub.dao.system;

import cn.aslight.workhub.model.system.WecomDepartmentEntity;
import cn.aslight.workhub.model.system.WecomMemberDepartmentRow;
import cn.aslight.workhub.model.system.WecomMemberEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 企微通讯录镜像的数据访问接口（REQ-1c3cc2f0）。写入都是按主键的单行操作，由同步服务先比较再调用，没有变化的行不写。
 */
@Mapper
public interface WecomContactMapper {

    String MEMBER_COLUMNS = "wecom_userid, name, position, wecom_status, main_department_id, active, first_seen_at, last_seen_at";

    String MEMBER_WITH_DEPARTMENTS_FROM = """
            FROM sys_wecom_member m
            LEFT JOIN sys_wecom_member_department md ON md.wecom_userid = m.wecom_userid
            LEFT JOIN sys_wecom_department d ON d.id = md.department_id
            """;

    @Select("SELECT id, name, parent_id, sort_order, last_seen_at FROM sys_wecom_department")
    List<WecomDepartmentEntity> findDepartments();

    @Select("SELECT " + MEMBER_COLUMNS + " FROM sys_wecom_member")
    List<WecomMemberEntity> findMembers();

    @Insert("""
            INSERT INTO sys_wecom_department (id, name, parent_id, sort_order, last_seen_at)
            VALUES (#{id}, #{name}, #{parentId}, #{sortOrder}, #{lastSeenAt})
            """)
    int insertDepartment(WecomDepartmentEntity entity);

    @Update("""
            UPDATE sys_wecom_department
            SET name = #{name}, parent_id = #{parentId}, sort_order = #{sortOrder}, last_seen_at = #{lastSeenAt}
            WHERE id = #{id}
            """)
    int updateDepartment(WecomDepartmentEntity entity);

    @Insert("""
            INSERT INTO sys_wecom_member (wecom_userid, name, position, wecom_status, main_department_id, active,
                                         first_seen_at, last_seen_at)
            VALUES (#{wecomUserid}, #{name}, #{position}, #{wecomStatus}, #{mainDepartmentId}, #{active},
                    #{firstSeenAt}, #{lastSeenAt})
            """)
    int insertMember(WecomMemberEntity entity);

    @Update("""
            UPDATE sys_wecom_member
            SET name = #{name}, position = #{position}, wecom_status = #{wecomStatus},
                main_department_id = #{mainDepartmentId}, active = #{active}, last_seen_at = #{lastSeenAt}
            WHERE wecom_userid = #{wecomUserid}
            """)
    int updateMember(WecomMemberEntity entity);

    /** 把本轮没有返回的成员置为离开；已经是离开状态的行不受影响。 */
    @Update("""
            <script>
            UPDATE sys_wecom_member SET active = 0
            WHERE wecom_userid IN
            <foreach collection="userids" item="userid" open="(" separator="," close=")">#{userid}</foreach>
            </script>
            """)
    int markMembersLeft(@Param("userids") List<String> userids);

    @Delete("DELETE FROM sys_wecom_member_department WHERE wecom_userid = #{wecomUserid}")
    int deleteMemberDepartments(@Param("wecomUserid") String wecomUserid);

    @Insert("""
            <script>
            INSERT INTO sys_wecom_member_department (wecom_userid, department_id) VALUES
            <foreach collection="departmentIds" item="departmentId" separator=",">
              (#{wecomUserid}, #{departmentId})
            </foreach>
            </script>
            """)
    int insertMemberDepartments(@Param("wecomUserid") String wecomUserid,
                                @Param("departmentIds") List<Long> departmentIds);

    /** 成员及其部门的联查行，同一成员的部门按排序值、部门ID升序；部门表里没有的部门只有 ID、没有名称。 */
    @Select("""
            <script>
            SELECT m.wecom_userid, m.name, m.position, m.wecom_status, m.main_department_id, m.active,
                   d.id AS department_id, d.name AS department_name, d.sort_order AS department_sort_order
            """ + MEMBER_WITH_DEPARTMENTS_FROM + """
            WHERE m.wecom_userid IN
            <foreach collection="userids" item="userid" open="(" separator="," close=")">#{userid}</foreach>
            ORDER BY m.wecom_userid, d.sort_order, d.id
            </script>
            """)
    List<WecomMemberDepartmentRow> findMembersWithDepartments(@Param("userids") List<String> userids);

    @Select("""
            SELECT m.wecom_userid, m.name, m.position, m.wecom_status, m.main_department_id, m.active,
                   d.id AS department_id, d.name AS department_name, d.sort_order AS department_sort_order
            """ + MEMBER_WITH_DEPARTMENTS_FROM + """
            WHERE m.active = 1 AND m.wecom_userid = #{wecomUserid}
            ORDER BY d.sort_order, d.id
            """)
    List<WecomMemberDepartmentRow> findActiveMemberWithDepartments(@Param("wecomUserid") String wecomUserid);

    @Select("""
            SELECT m.wecom_userid, m.name, m.position, m.wecom_status, m.main_department_id, m.active,
                   d.id AS department_id, d.name AS department_name, d.sort_order AS department_sort_order
            """ + MEMBER_WITH_DEPARTMENTS_FROM + """
            WHERE m.active = 1 AND m.name = #{name}
            ORDER BY m.wecom_userid, d.sort_order, d.id
            """)
    List<WecomMemberDepartmentRow> findActiveMembersByNameWithDepartments(@Param("name") String name);
}
