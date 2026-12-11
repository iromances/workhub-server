package cn.aslight.workhub.dao.agent;

import org.apache.ibatis.annotations.*;
import java.util.List;

/** 对话轮次与业务监测正式批次的关联（run_business_monitor 提交时写入；监测页据此列出关联的数字员工轮次）。 */
@Mapper
public interface AgentMonitorRunMapper {
    @Select("SELECT monitor_run_id FROM pm_agent_monitor_run WHERE agent_run_id=#{runId} AND config_id=#{configId}")
    Long find(@Param("runId") String runId, @Param("configId") Long configId);

    @Insert("INSERT INTO pm_agent_monitor_run(agent_run_id,config_id,monitor_run_id) VALUES(#{runId},#{configId},#{monitorRunId})")
    void insert(@Param("runId") String runId, @Param("configId") Long configId, @Param("monitorRunId") Long monitorRunId);

    @Select("SELECT monitor_run_id FROM pm_agent_monitor_run WHERE agent_run_id=#{runId} ORDER BY config_id")
    List<Long> runs(String runId);

    @Select("SELECT agent_run_id FROM pm_agent_monitor_run WHERE monitor_run_id=#{monitorRunId} ORDER BY created_at")
    List<String> agents(Long monitorRunId);

    @Delete("DELETE FROM pm_agent_monitor_run WHERE agent_run_id IN (SELECT id FROM pm_agent_run WHERE conversation_id=#{conversationId})")
    int deleteByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_monitor_run WHERE agent_run_id IN (SELECT id FROM pm_agent_run WHERE agent_id=#{agentId})")
    int deleteByAgent(@Param("agentId") String agentId);
}
