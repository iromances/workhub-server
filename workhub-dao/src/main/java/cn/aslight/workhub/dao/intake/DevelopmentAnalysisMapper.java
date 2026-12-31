package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.DevelopmentAnalysisEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 研发分析草稿数据访问接口。
 */
@Mapper
public interface DevelopmentAnalysisMapper {
    @Select("SELECT raw_output FROM pm_intake_development_analysis WHERE intake_id=#{intakeId} AND input_fingerprint=#{fingerprint} AND analysis_status='FAILED' AND recovery_pending=1 AND raw_output IS NOT NULL AND id=(SELECT MAX(id) FROM pm_intake_development_analysis WHERE intake_id=#{intakeId} AND input_fingerprint=#{fingerprint}) LIMIT 1")
    String findRecoverableOutput(Long intakeId, String fingerprint);

    @Update("UPDATE pm_intake_development_analysis SET raw_output=#{output}, input_fingerprint=#{fingerprint}, recovery_pending=1 WHERE id=#{id} AND analysis_status='RUNNING' AND " + IntakeMapper.FRESH_RUN)
    int saveRawOutput(Long id, String fingerprint, String output);

    @Update("UPDATE pm_intake_development_analysis SET recovery_pending=0 WHERE id=#{id} AND analysis_status='RUNNING' AND " + IntakeMapper.FRESH_RUN)
    int completeRawFormatting(Long id);



    /** 正式发布在独立事务中锁定当前分析，避免迟到回调覆盖新的人工修改。 */
    @Select("SELECT id FROM pm_intake_development_analysis WHERE id = #{id} FOR UPDATE")
    Long lockForKnowledgeArchive(Long id);

    @Select("""
            SELECT a.id, a.intake_id, a.project_id, a.business_line_code, bl.business_line_name AS business_line,
                   a.repository_url, a.analysis_status, a.analysis_message, a.error_stack,
                   a.started_at, a.finished_at,
                   CASE WHEN JSON_VALID(a.draft_json) THEN JSON_SET(JSON_REMOVE(a.draft_json, '$.businessLine'), '$.businessLineCode', a.business_line_code, '$.businessLine', bl.business_line_name) ELSE a.draft_json END AS draft_json,
                   a.zentao_sync_status, a.zentao_sync_message, a.created_by, a.updated_by, a.created_at, a.updated_at
            FROM pm_intake_development_analysis a
            LEFT JOIN pm_business_line bl
              ON CAST(bl.business_line_code AS BINARY) = CAST(a.business_line_code AS BINARY)
            WHERE a.id = #{id}
            """)
    DevelopmentAnalysisEntity findById(Long id);

    @Select("""
            SELECT a.id, a.intake_id, a.project_id, a.business_line_code, bl.business_line_name AS business_line,
                   a.repository_url, a.analysis_status, a.analysis_message, a.error_stack,
                   a.started_at, a.finished_at,
                   CASE WHEN JSON_VALID(a.draft_json) THEN JSON_SET(JSON_REMOVE(a.draft_json, '$.businessLine'), '$.businessLineCode', a.business_line_code, '$.businessLine', bl.business_line_name) ELSE a.draft_json END AS draft_json,
                   a.zentao_sync_status, a.zentao_sync_message, a.created_by, a.updated_by, a.created_at, a.updated_at
            FROM pm_intake_development_analysis a
            LEFT JOIN pm_business_line bl
              ON CAST(bl.business_line_code AS BINARY) = CAST(a.business_line_code AS BINARY)
            WHERE a.intake_id = #{intakeId}
            ORDER BY a.id DESC
            LIMIT 1
            """)
    DevelopmentAnalysisEntity findLatestByIntakeId(Long intakeId);

    @Select("""
            SELECT a.id, a.intake_id, a.project_id, a.business_line_code, bl.business_line_name AS business_line,
                   a.repository_url, a.analysis_status, a.analysis_message, a.error_stack,
                   a.started_at, a.finished_at,
                   CASE WHEN JSON_VALID(a.draft_json) THEN JSON_SET(JSON_REMOVE(a.draft_json, '$.businessLine'), '$.businessLineCode', a.business_line_code, '$.businessLine', bl.business_line_name) ELSE a.draft_json END AS draft_json,
                   a.zentao_sync_status, a.zentao_sync_message, a.created_by, a.updated_by, a.created_at, a.updated_at
            FROM pm_intake_development_analysis a
            LEFT JOIN pm_business_line bl
              ON CAST(bl.business_line_code AS BINARY) = CAST(a.business_line_code AS BINARY)
            WHERE a.intake_id = #{intakeId}
            ORDER BY a.id DESC
            """)
    List<DevelopmentAnalysisEntity> listByIntakeId(Long intakeId);

    @Update("""
            UPDATE pm_intake_development_analysis
            SET analysis_status = 'FAILED',
                analysis_message = #{message},
                updated_by = #{updatedBy},
                updated_at = CURRENT_TIMESTAMP
            WHERE intake_id = #{intakeId}
              AND analysis_status IN ('PENDING', 'RUNNING')
            """)
    int failInFlightByIntakeId(@Param("intakeId") Long intakeId,
                               @Param("message") String message,
                               @Param("updatedBy") String updatedBy);

    @Insert("""
            INSERT INTO pm_intake_development_analysis (
                intake_id, project_id, business_line_code, repository_url, analysis_status, analysis_message, draft_json,
                zentao_sync_status, zentao_sync_message, created_by, updated_by
            ) VALUES (
                #{intakeId}, #{projectId}, #{businessLineCode}, #{repositoryUrl}, #{analysisStatus}, #{analysisMessage},
                CASE WHEN JSON_VALID(#{draftJson}) THEN JSON_REMOVE(#{draftJson}, '$.businessLine') ELSE #{draftJson} END,
                #{zentaoSyncStatus}, #{zentaoSyncMessage}, #{createdBy}, #{updatedBy}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(DevelopmentAnalysisEntity entity);

    @Update("""
            UPDATE pm_intake_development_analysis
            SET project_id = #{projectId},
                business_line_code = #{businessLineCode},
                repository_url = #{repositoryUrl},
                analysis_status = #{analysisStatus},
                analysis_message = #{analysisMessage},
                error_stack = #{errorStack},
                started_at = CASE WHEN #{analysisStatus} = 'RUNNING' AND started_at IS NULL THEN CURRENT_TIMESTAMP ELSE started_at END,
                finished_at = CASE WHEN #{analysisStatus} IN ('DRAFT', 'CONFIRMED', 'FAILED') AND finished_at IS NULL THEN CURRENT_TIMESTAMP ELSE finished_at END,
                draft_json = CASE WHEN JSON_VALID(#{draftJson}) THEN JSON_REMOVE(#{draftJson}, '$.businessLine') ELSE #{draftJson} END,
                zentao_sync_status = #{zentaoSyncStatus},
                zentao_sync_message = #{zentaoSyncMessage},
                updated_by = #{updatedBy},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int update(DevelopmentAnalysisEntity entity);

    @Update("""
            UPDATE pm_intake_development_analysis
            SET project_id = #{projectId},
                business_line_code = #{businessLineCode},
                repository_url = #{repositoryUrl},
                analysis_status = #{analysisStatus},
                analysis_message = #{analysisMessage},
                error_stack = #{errorStack},
                started_at = CASE WHEN #{analysisStatus} = 'RUNNING' AND started_at IS NULL THEN CURRENT_TIMESTAMP ELSE started_at END,
                finished_at = CASE WHEN #{analysisStatus} IN ('DRAFT', 'CONFIRMED', 'FAILED') AND finished_at IS NULL THEN CURRENT_TIMESTAMP ELSE finished_at END,
                draft_json = CASE WHEN JSON_VALID(#{draftJson}) THEN JSON_REMOVE(#{draftJson}, '$.businessLine') ELSE #{draftJson} END,
                updated_by = #{updatedBy},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updateExecutionState(DevelopmentAnalysisEntity entity);

    @Update("""
            UPDATE pm_intake_development_analysis
            SET analysis_status = #{analysisStatus},
                analysis_message = #{analysisMessage},
                started_at = CASE WHEN #{analysisStatus} = 'RUNNING' AND started_at IS NULL THEN CURRENT_TIMESTAMP ELSE started_at END,
                finished_at = CASE WHEN #{analysisStatus} IN ('DRAFT', 'CONFIRMED', 'FAILED') AND finished_at IS NULL THEN CURRENT_TIMESTAMP ELSE finished_at END,
                zentao_sync_status = #{zentaoSyncStatus},
                zentao_sync_message = #{zentaoSyncMessage},
                updated_by = #{updatedBy},
                updated_at = CURRENT_TIMESTAMP
            WHERE id = #{id}
            """)
    int updateStatus(@Param("id") Long id,
                     @Param("analysisStatus") String analysisStatus,
                     @Param("analysisMessage") String analysisMessage,
                     @Param("zentaoSyncStatus") String zentaoSyncStatus,
                     @Param("zentaoSyncMessage") String zentaoSyncMessage,
                     @Param("updatedBy") String updatedBy);

}
