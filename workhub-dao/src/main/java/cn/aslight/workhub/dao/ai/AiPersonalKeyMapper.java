package cn.aslight.workhub.dao.ai;

import cn.aslight.workhub.model.ai.AiPersonalKeyEntity;
import org.apache.ibatis.annotations.*;

import java.util.List;

/** 个人 AI 密钥表（REQ-d3447596）：一人至多一行；另带归属人名下私有员工的清单查询，供影响清单与密钥解析使用。 */
@Mapper
public interface AiPersonalKeyMapper {
    String COLUMNS = "id, user_id AS userId, secret_encrypted AS secretEncrypted, secret_mask AS secretMask, "
            + "last_used_at AS lastUsedAt, version, create_time AS createTime, create_by AS createBy, "
            + "modify_time AS modifyTime, modify_by AS modifyBy";

    @Select("SELECT " + COLUMNS + " FROM ai_personal_key WHERE user_id=#{userId}")
    AiPersonalKeyEntity findByUserId(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO ai_personal_key(user_id, secret_encrypted, secret_mask, version, create_time, create_by, modify_time, modify_by)
            VALUES (#{userId}, #{secretEncrypted}, #{secretMask}, #{version}, CURRENT_TIMESTAMP, #{createBy}, CURRENT_TIMESTAMP, #{createBy})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AiPersonalKeyEntity entity);

    /** 替换：密文与掩码换成新值，版本加一。 */
    @Update("""
            UPDATE ai_personal_key SET secret_encrypted=#{secretEncrypted}, secret_mask=#{secretMask}, version=version+1,
              modify_time=CURRENT_TIMESTAMP, modify_by=#{operator}
            WHERE id=#{id}
            """)
    int replaceSecret(@Param("id") Long id, @Param("secretEncrypted") String secretEncrypted,
                      @Param("secretMask") String secretMask, @Param("operator") String operator);

    /** 删除：只清空密文与掩码，行保留；返回 0 表示本来就没有密钥。 */
    @Update("""
            UPDATE ai_personal_key SET secret_encrypted=NULL, secret_mask=NULL, modify_time=CURRENT_TIMESTAMP, modify_by=#{operator}
            WHERE id=#{id} AND secret_encrypted IS NOT NULL
            """)
    int clearSecret(@Param("id") Long id, @Param("operator") String operator);

    @Update("UPDATE ai_personal_key SET last_used_at=CURRENT_TIMESTAMP(6) WHERE id=#{id}")
    int touchLastUsed(@Param("id") Long id);

    /** 归属人名下的私有员工。只取密钥解析与影响清单要用的列。 */
    @Select("SELECT id, name, enabled, agent_type AS agentType, owner_name AS ownerName, "
            + "configuration_json AS configurationJson FROM pm_agent_definition "
            + "WHERE owner_name=#{owner} AND agent_type='PRIVATE' ORDER BY created_at DESC, id")
    List<OwnedAgent> listPrivateAgents(@Param("owner") String owner);

    record OwnedAgent(String id, String name, boolean enabled, String agentType, String ownerName,
                      String configurationJson) {
    }
}
