package cn.aslight.workhub.dao.skill;

import cn.aslight.workhub.model.skill.SkillModels;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 技能的引用（REQ-e28a2785）：哪个 AI 场景或数字员工用了这个技能。 */
@Mapper
public interface SkillRefMapper {

    @Select("SELECT id, skill_id, ref_type, ref_key, created_by, created_at FROM pm_skill_ref"
            + " WHERE skill_id = #{skillId} ORDER BY id")
    List<SkillModels.Ref> findBySkillId(@Param("skillId") Long skillId);

    @Select("SELECT id, skill_id, ref_type, ref_key, created_by, created_at FROM pm_skill_ref"
            + " WHERE skill_id = #{skillId} AND ref_type = #{refType} AND ref_key = #{refKey}")
    SkillModels.Ref find(@Param("skillId") Long skillId, @Param("refType") String refType, @Param("refKey") String refKey);

    /** 这些场景或员工各自绑了哪些技能。 */
    @Select("""
            <script>
            SELECT id, skill_id, ref_type, ref_key, created_by, created_at FROM pm_skill_ref
            WHERE ref_type = #{refType} AND ref_key IN
            <foreach collection="refKeys" item="refKey" open="(" separator="," close=")">#{refKey}</foreach>
            ORDER BY id
            </script>
            """)
    List<SkillModels.Ref> findByTargets(@Param("refType") String refType, @Param("refKeys") List<String> refKeys);

    /** 每个技能被引用的次数。 */
    @Select("""
            <script>
            SELECT skill_id AS id, COUNT(*) AS total FROM pm_skill_ref WHERE skill_id IN
            <foreach collection="skillIds" item="skillId" open="(" separator="," close=")">#{skillId}</foreach>
            GROUP BY skill_id
            </script>
            """)
    List<SkillModels.Count> countBySkillIds(@Param("skillIds") List<Long> skillIds);

    @Insert("INSERT INTO pm_skill_ref (skill_id, ref_type, ref_key, created_by)"
            + " VALUES (#{skillId}, #{refType}, #{refKey}, #{createdBy})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SkillModels.Ref ref);

    @Delete("DELETE FROM pm_skill_ref WHERE id = #{id} AND skill_id = #{skillId}")
    int delete(@Param("id") Long id, @Param("skillId") Long skillId);
}
