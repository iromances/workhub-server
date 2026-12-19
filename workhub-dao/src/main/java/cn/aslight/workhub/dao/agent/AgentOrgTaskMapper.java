package cn.aslight.workhub.dao.agent;

import cn.aslight.workhub.model.agent.AgentOrgTaskEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 组织任务（REQ-2f35ccc2）：派发与汇报的记录。状态变更都带 OPEN 条件，收尾只生效一次。 */
@Mapper
public interface AgentOrgTaskMapper {
    String COLUMNS = "id, kind, relation_id, from_agent_id, to_agent_id, line_code, env_code, title, content, due_at, "
            + "report_back, origin_task_id, origin_run_id, hop, status, result_text, reported, conversation_id, run_id, "
            + "requested_by, created_at, updated_at";

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_task WHERE id=#{id}")
    AgentOrgTaskEntity find(@Param("id") String id);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_task WHERE id=#{id} FOR UPDATE")
    AgentOrgTaskEntity lock(@Param("id") String id);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_task WHERE run_id=#{runId}")
    AgentOrgTaskEntity findByRun(@Param("runId") String runId);

    /** 某员工发出或收到的最近任务；status 为空时不限状态。 */
    @Select("""
            <script>
            SELECT id, kind, relation_id, from_agent_id, to_agent_id, line_code, env_code, title, content, due_at,
              report_back, origin_task_id, origin_run_id, hop, status, result_text, reported, conversation_id, run_id,
              requested_by, created_at, updated_at
            FROM pm_agent_org_task
            WHERE (from_agent_id=#{agentId} OR to_agent_id=#{agentId})
            <if test="status != null">AND status=#{status}</if>
            ORDER BY created_at DESC, id DESC LIMIT #{limit}
            </script>
            """)
    List<AgentOrgTaskEntity> listByAgent(@Param("agentId") String agentId, @Param("status") String status, @Param("limit") int limit);

    /** 对账用：未结束的任务数量受单条关系未结束数的约束，一次最多取 100 条。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_org_task WHERE status='OPEN' ORDER BY created_at, id LIMIT 100")
    List<AgentOrgTaskEntity> listOpen();

    @Insert("""
            INSERT INTO pm_agent_org_task(id,kind,relation_id,from_agent_id,to_agent_id,line_code,env_code,title,content,due_at,
              report_back,origin_task_id,origin_run_id,hop,status,reported,conversation_id,run_id,requested_by,created_at,updated_at)
            VALUES (#{id},#{kind},#{relationId},#{fromAgentId},#{toAgentId},#{lineCode},#{envCode},#{title},#{content},#{dueAt},
              #{reportBack},#{originTaskId},#{originRunId},#{hop},#{status},#{reported},#{conversationId},#{runId},#{requestedBy},#{createdAt},#{updatedAt})
            """)
    int insert(AgentOrgTaskEntity entity);

    /** 入队后回填会话与首条轮次；任务已结束或已有轮次时不生效。 */
    @Update("UPDATE pm_agent_org_task SET conversation_id=#{conversationId}, run_id=#{runId}, updated_at=#{updatedAt} "
            + "WHERE id=#{id} AND status='OPEN' AND run_id IS NULL")
    int bind(@Param("id") String id, @Param("conversationId") String conversationId, @Param("runId") String runId,
             @Param("updatedAt") LocalDateTime updatedAt);

    /** 收尾：只对未结束的任务生效一次。 */
    @Update("UPDATE pm_agent_org_task SET status=#{status}, result_text=#{resultText}, updated_at=#{updatedAt} "
            + "WHERE id=#{id} AND status='OPEN'")
    int finish(@Param("id") String id, @Param("status") String status, @Param("resultText") String resultText,
               @Param("updatedAt") LocalDateTime updatedAt);

    @Update("UPDATE pm_agent_org_task SET reported=#{reported}, updated_at=#{updatedAt} WHERE id=#{id}")
    int markReported(@Param("id") String id, @Param("reported") String reported, @Param("updatedAt") LocalDateTime updatedAt);

    @Select("SELECT COUNT(*) FROM pm_agent_org_task WHERE origin_run_id=#{runId}")
    long countByOriginRun(@Param("runId") String runId);

    @Select("SELECT COUNT(*) FROM pm_agent_org_task WHERE relation_id=#{relationId} AND status='OPEN'")
    long countOpenByRelation(@Param("relationId") String relationId);

    @Select("SELECT COUNT(*) FROM pm_agent_org_task WHERE relation_id=#{relationId} AND created_at>=#{from}")
    long countByRelationSince(@Param("relationId") String relationId, @Param("from") LocalDateTime from);

    @Select("SELECT COUNT(*) FROM pm_agent_org_task WHERE to_agent_id=#{agentId} AND kind='REPORT' AND status='OPEN'")
    long countOpenReportsTo(@Param("agentId") String agentId);

    /** REQ-8537152e：某个时间之后发给这位负责人的、标题带指定前缀的回报条数，用来限制每个对账窗口只唤起一次。 */
    @Select("SELECT COUNT(*) FROM pm_agent_org_task WHERE to_agent_id=#{agentId} AND kind='REPORT' AND title LIKE CONCAT(#{prefix}, '%') AND created_at>=#{from}")
    long countReportsToSince(@Param("agentId") String agentId, @Param("prefix") String prefix, @Param("from") LocalDateTime from);

    @Delete("DELETE FROM pm_agent_org_task WHERE conversation_id=#{conversationId}")
    int deleteByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_org_task WHERE from_agent_id=#{agentId} OR to_agent_id=#{agentId}")
    int deleteByAgent(@Param("agentId") String agentId);
}
