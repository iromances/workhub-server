package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.model.im.AgentImGroupSettingEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 群内模型设置（REQ-f28567e3）。同一个绑定在一个群里只有一行，切换模型用 upsert。列名是改名后的 platform_group_id，属性名沿用 imGroupId，查询里显式起别名。 */
@Mapper
public interface AgentImGroupSettingMapper {

    String COLUMNS = "id, binding_id, platform_group_id AS imGroupId, model, reasoning_level, updated_by, updated_at";

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_group_setting WHERE binding_id=#{bindingId} AND platform_group_id=#{imGroupId}")
    AgentImGroupSettingEntity findByBindingAndGroup(@Param("bindingId") Long bindingId, @Param("imGroupId") String imGroupId);

    /** 某个绑定在各群里的设置，最近改过的在前。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_group_setting WHERE binding_id=#{bindingId} ORDER BY updated_at DESC, id DESC")
    List<AgentImGroupSettingEntity> listByBinding(@Param("bindingId") Long bindingId);

    /** 切换模型：这个绑定在这个群还没有设置时插入，已有就覆盖模型、推理强度、修改人和时间。 */
    @Insert("""
            INSERT INTO pm_agent_integration_group_setting(binding_id,platform_group_id,model,reasoning_level,updated_by,updated_at)
            VALUES (#{bindingId},#{imGroupId},#{model},#{reasoningLevel},#{updatedBy},#{updatedAt})
            ON DUPLICATE KEY UPDATE
              model = VALUES(model),
              reasoning_level = VALUES(reasoning_level),
              updated_by = VALUES(updated_by),
              updated_at = VALUES(updated_at)
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int upsert(AgentImGroupSettingEntity entity);

    @Delete("DELETE FROM pm_agent_integration_group_setting WHERE binding_id=#{bindingId}")
    int deleteByBinding(@Param("bindingId") Long bindingId);
}
