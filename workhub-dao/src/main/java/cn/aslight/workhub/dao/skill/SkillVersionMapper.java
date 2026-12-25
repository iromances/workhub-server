package cn.aslight.workhub.dao.skill;

import cn.aslight.workhub.model.skill.SkillModels;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 技能的版本（REQ-e28a2785）。只增不删；回退也是生成一个新版本。 */
@Mapper
public interface SkillVersionMapper {

    @Select("SELECT id, skill_id, version_no, body_md, body_hash, change_note, created_by, created_at"
            + " FROM pm_skill_version WHERE skill_id = #{skillId} ORDER BY version_no DESC")
    List<SkillModels.Version> findBySkillId(@Param("skillId") Long skillId);

    @Select("SELECT id, skill_id, version_no, body_md, body_hash, change_note, created_by, created_at"
            + " FROM pm_skill_version WHERE id = #{id}")
    SkillModels.Version findById(@Param("id") Long id);

    @Select("SELECT id, skill_id, version_no, body_md, body_hash, change_note, created_by, created_at"
            + " FROM pm_skill_version WHERE skill_id = #{skillId} AND version_no = #{versionNo}")
    SkillModels.Version find(@Param("skillId") Long skillId, @Param("versionNo") int versionNo);

    @Insert("INSERT INTO pm_skill_version (skill_id, version_no, body_md, body_hash, change_note, created_by)"
            + " VALUES (#{skillId}, #{versionNo}, #{bodyMd}, #{bodyHash}, #{changeNote}, #{createdBy})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SkillModels.Version version);
}
