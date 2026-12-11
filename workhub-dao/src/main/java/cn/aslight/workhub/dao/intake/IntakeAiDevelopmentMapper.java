package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeAiDevelopmentEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 需求 AI 分支开发执行记录 Mapper。
 */
@Mapper
public interface IntakeAiDevelopmentMapper {

    @Select("""
            SELECT id, intake_id, development_branch, agent_id, agent_conversation_id, request_key,
                   execution_status, execution_message, created_by, updated_by, created_at, updated_at
            FROM pm_intake_ai_development WHERE agent_conversation_id = #{conversationId}
            """)
    IntakeAiDevelopmentEntity findByAgentConversationId(@Param("conversationId") String taskId);

    @Select("""
            SELECT id, intake_id, development_branch, agent_id, agent_conversation_id, request_key,
                   execution_status, execution_message, created_by, updated_by, created_at, updated_at
            FROM pm_intake_ai_development
            WHERE intake_id = #{intakeId}
            """)
    IntakeAiDevelopmentEntity findByIntakeId(@Param("intakeId") Long intakeId);

    @Select("""
            SELECT id, intake_id, development_branch, agent_id, agent_conversation_id, request_key,
                   execution_status, execution_message, created_by, updated_by, created_at, updated_at
            FROM pm_intake_ai_development
            WHERE intake_id = #{intakeId}
            FOR UPDATE
            """)
    IntakeAiDevelopmentEntity lockByIntakeId(@Param("intakeId") Long intakeId);

    @Insert("""
            INSERT INTO pm_intake_ai_development (
                intake_id, development_branch, agent_id, agent_conversation_id, request_key,
                execution_status, execution_message, created_by, updated_by
            ) VALUES (
                #{intakeId}, #{developmentBranch}, #{agentId}, #{agentConversationId}, #{requestKey},
                #{executionStatus}, #{executionMessage}, #{createdBy}, #{updatedBy}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(IntakeAiDevelopmentEntity entity);

    @Update("""
            UPDATE pm_intake_ai_development
            SET development_branch = #{developmentBranch},
                agent_id = #{agentId},
                agent_conversation_id = #{agentConversationId},
                execution_status = #{executionStatus},
                execution_message = #{executionMessage},
                updated_by = #{updatedBy},
                updated_at = CURRENT_TIMESTAMP
            WHERE intake_id = #{intakeId}
            """)
    int updateByIntakeId(IntakeAiDevelopmentEntity entity);

    @Update("""
            UPDATE pm_intake_ai_development
            SET execution_status = 'FAILED', execution_message = #{message},
                updated_by = #{operator}, updated_at = CURRENT_TIMESTAMP
            WHERE intake_id = #{intakeId} AND execution_status = 'PENDING'
            """)
    int failPending(@Param("intakeId") Long intakeId, @Param("message") String message,
                    @Param("operator") String operator);

    /** 监测已启动的记录；失败记录在同一会话重试后重新纳入，旧失败不重复同步（按会话最新轮次）。 */
    @Select("""
            SELECT d.intake_id AS intakeId,
                   d.agent_conversation_id AS agentConversationId,
                   d.execution_status AS executionStatus,
                   r.status AS latestRunStatus
            FROM pm_intake_ai_development d
            LEFT JOIN pm_agent_run r ON r.id =
                (SELECT latest.id FROM pm_agent_run latest WHERE latest.conversation_id = d.agent_conversation_id ORDER BY latest.created_at DESC LIMIT 1)
            WHERE d.agent_conversation_id IS NOT NULL
              AND (d.execution_status IN ('PENDING', 'SUCCEEDED')
                OR (d.execution_status = 'FAILED' AND r.status NOT IN ('FAILED', 'CANCELLED')))
            LIMIT 50
            """)
    java.util.List<java.util.Map<String, Object>> findWatchTargets();
}
