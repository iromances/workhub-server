package cn.aslight.workhub.dao.skill;

import cn.aslight.workhub.model.skill.SkillEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 技能（REQ-e28a2785）。公开技能的 {@code owner_key} 是空串，私人技能的 {@code owner_key} 是作者账号。
 * 公开技能按「scope + owner_key + skill_code」全局唯一，所以同一个目录名在运行目录里不会撞。
 */
@Mapper
public interface SkillMapper {

    String COLUMNS = """
            id, skill_code, name, description, scope, owner_key, status, current_version_id, current_version_no, source,
            source_origin, created_by, created_at, updated_at, version
            """;

    /**
     * 列表的可见范围：传 PERSONAL 只看自己的私人技能，传 COMPANY 只看公开技能，
     * 不传就看「公开技能 + 这个人的私人技能」。别人的私人技能在任何情况下都查不到。
     */
    String VISIBILITY = """
            <choose>
              <when test="scope == 'PERSONAL'">AND scope = 'PERSONAL' AND owner_key = #{ownerKey}</when>
              <when test="scope == 'COMPANY'">AND scope = 'COMPANY'</when>
              <otherwise>AND (scope = 'COMPANY' OR (scope = 'PERSONAL' AND owner_key = #{ownerKey}))</otherwise>
            </choose>
            """;

    String FILTERS = """
            <if test="keyword != null">
              AND (name LIKE CONCAT('%', #{keyword}, '%') OR skill_code LIKE CONCAT('%', #{keyword}, '%')
                   OR description LIKE CONCAT('%', #{keyword}, '%'))
            </if>
            <if test="status != null">AND status = #{status}</if>
            """;

    @Select("SELECT " + COLUMNS + " FROM pm_skill WHERE id = #{id}")
    SkillEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_skill WHERE scope = 'COMPANY' AND owner_key = '' AND skill_code = #{skillCode}")
    SkillEntity findCompanyByCode(@Param("skillCode") String skillCode);

    @Select("SELECT " + COLUMNS + " FROM pm_skill WHERE scope = 'PERSONAL' AND owner_key = #{ownerKey} AND skill_code = #{skillCode}")
    SkillEntity findPersonalByCode(@Param("ownerKey") String ownerKey, @Param("skillCode") String skillCode);

    /** 公开技能里或某个人已经占用的目录名，复制时给新目录名加后缀用。 */
    @Select("""
            <script>
            SELECT skill_code FROM pm_skill
            WHERE skill_code IN
            <foreach collection="skillCodes" item="skillCode" open="(" separator="," close=")">#{skillCode}</foreach>
            <choose>
              <when test="scope == 'PERSONAL'">AND scope = 'PERSONAL' AND owner_key = #{ownerKey}</when>
              <otherwise>AND scope = 'COMPANY' AND owner_key = ''</otherwise>
            </choose>
            </script>
            """)
    List<String> findTakenCodes(@Param("scope") String scope, @Param("ownerKey") String ownerKey,
                                @Param("skillCodes") List<String> skillCodes);

    /** 列表。关键字匹配名称、目录名和「什么时候用」。 */
    @Select("<script>SELECT " + COLUMNS + " FROM pm_skill WHERE 1 = 1" + VISIBILITY + FILTERS
            + " ORDER BY updated_at DESC, id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<SkillEntity> findPage(@Param("scope") String scope, @Param("ownerKey") String ownerKey,
                               @Param("keyword") String keyword, @Param("status") String status,
                               @Param("limit") int limit, @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) FROM pm_skill WHERE 1 = 1" + VISIBILITY + FILTERS + "</script>")
    long count(@Param("scope") String scope, @Param("ownerKey") String ownerKey,
               @Param("keyword") String keyword, @Param("status") String status);

    /** 某个 AI 场景或某个数字员工引用的、启用的技能。运行时解析技能用。 */
    @Select("""
            SELECT s.id, s.skill_code, s.name, s.description, s.scope, s.owner_key, s.status, s.current_version_id,
                   s.current_version_no, s.source, s.source_origin, s.created_by, s.created_at, s.updated_at, s.version
            FROM pm_skill s
            JOIN pm_skill_ref r ON r.skill_id = s.id
            WHERE r.ref_type = #{refType} AND r.ref_key = #{refKey} AND s.status = 'ENABLED'
            ORDER BY s.scope ASC, s.id
            """)
    List<SkillEntity> findEnabledByRef(@Param("refType") String refType, @Param("refKey") String refKey);

    /** 按编号取启用的技能。文本块会去掉行尾空格，{@code SELECT} 必须单独一行才不会和列名粘在一起。 */
    @Select("""
            <script>
            SELECT
            """ + COLUMNS + """
            FROM pm_skill WHERE status = 'ENABLED' AND id IN
            <foreach collection="skillIds" item="skillId" open="(" separator="," close=")">#{skillId}</foreach>
            ORDER BY scope ASC, id
            </script>
            """)
    List<SkillEntity> findEnabledByIds(@Param("skillIds") List<Long> skillIds);

    @Insert("""
            INSERT INTO pm_skill (skill_code, name, description, scope, owner_key, status, current_version_no, source,
                source_origin, created_by)
            VALUES (#{skillCode}, #{name}, #{description}, #{scope}, #{ownerKey}, #{status}, #{currentVersionNo}, #{source},
                #{sourceOrigin}, #{createdBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SkillEntity entity);

    /** 只改名称和「什么时候用」，正文没变时用；带版本号。 */
    @Update("""
            UPDATE pm_skill
            SET name = #{name}, description = #{description}, version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int update(@Param("id") Long id, @Param("name") String name, @Param("description") String description,
               @Param("expectedVersion") Long expectedVersion);

    /** 改名称、「什么时候用」，并指向新的当前版本；带版本号。新建、改正文、回退都走它。 */
    @Update("""
            UPDATE pm_skill
            SET name = #{name}, description = #{description}, current_version_id = #{versionId},
                current_version_no = #{versionNo}, version = version + 1
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateWithCurrentVersion(@Param("id") Long id, @Param("name") String name, @Param("description") String description,
                                 @Param("versionId") Long versionId, @Param("versionNo") int versionNo,
                                 @Param("expectedVersion") Long expectedVersion);

    @Update("UPDATE pm_skill SET status = #{status}, version = version + 1 WHERE id = #{id} AND version = #{expectedVersion}")
    int updateStatus(@Param("id") Long id, @Param("status") String status, @Param("expectedVersion") Long expectedVersion);

    /** 私人技能发布为公开技能：归属改掉，作者不变。 */
    @Update("UPDATE pm_skill SET scope = 'COMPANY', owner_key = '', version = version + 1"
            + " WHERE id = #{id} AND version = #{expectedVersion}")
    int publish(@Param("id") Long id, @Param("expectedVersion") Long expectedVersion);
}
