package cn.aslight.workhub.dao.agent;

import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 数字员工组织关系（REQ-2f35ccc2）：只做增删查，权限与校验在服务层。 */
@Mapper
public interface AgentOrgRelationMapper {
    String COLUMNS = "id, superior_agent_id, subordinate_agent_id, line_code, duty, created_by, created_at, updated_at";

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_relation WHERE superior_agent_id=#{agentId} ORDER BY created_at, id")
    List<AgentOrgRelationEntity> listSubordinates(@Param("agentId") String agentId);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_relation WHERE subordinate_agent_id=#{agentId} ORDER BY created_at, id")
    List<AgentOrgRelationEntity> listSuperiors(@Param("agentId") String agentId);

    /** 成环与层级校验要看全图；关系数量受上限约束，全量读取。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_relation ORDER BY created_at, id")
    List<AgentOrgRelationEntity> listAll();

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_relation WHERE line_code=#{line} ORDER BY created_at, id")
    List<AgentOrgRelationEntity> listByLine(@Param("line") String line);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_relation WHERE id=#{id}")
    AgentOrgRelationEntity find(@Param("id") String id);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_relation WHERE superior_agent_id=#{superior} AND subordinate_agent_id=#{subordinate} AND line_code=#{line}")
    AgentOrgRelationEntity findPair(@Param("superior") String superior, @Param("subordinate") String subordinate, @Param("line") String line);

    @Select("SELECT COUNT(*) FROM pm_agent_org_relation WHERE superior_agent_id=#{agentId}")
    long countSubordinates(@Param("agentId") String agentId);

    @Select("SELECT COUNT(*) FROM pm_agent_org_relation WHERE subordinate_agent_id=#{agentId}")
    long countSuperiors(@Param("agentId") String agentId);

    @Insert("""
            INSERT INTO pm_agent_org_relation(id,superior_agent_id,subordinate_agent_id,line_code,duty,created_by,created_at,updated_at)
            VALUES (#{id},#{superiorAgentId},#{subordinateAgentId},#{lineCode},#{duty},#{createdBy},#{createdAt},#{updatedAt})
            """)
    int insert(AgentOrgRelationEntity entity);

    @Delete("DELETE FROM pm_agent_org_relation WHERE id=#{id}")
    int delete(@Param("id") String id);

    /** 删除员工作为上级或下级的全部关系，返回条数供审计。 */
    @Delete("DELETE FROM pm_agent_org_relation WHERE superior_agent_id=#{agentId} OR subordinate_agent_id=#{agentId}")
    int deleteByAgent(@Param("agentId") String agentId);
}
