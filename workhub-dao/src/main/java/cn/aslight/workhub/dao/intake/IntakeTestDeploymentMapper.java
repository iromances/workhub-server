package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeTestDeployment.Row;
import org.apache.ibatis.annotations.*;
import java.util.List;

/** 测试发布尝试独立持久化，活动 Job 唯一键防止并发重复发布。 */
@Mapper
public interface IntakeTestDeploymentMapper {
    @Insert("""
        INSERT INTO pm_intake_test_deployment(id,intake_id,active_key,plan_json,status,requested_by)
        VALUES(#{id},#{intakeId},#{activeKey},#{planJson},'PENDING',#{requestedBy})
        """)
    int insert(Row row);
    @Select("SELECT * FROM pm_intake_test_deployment WHERE id=#{id}")
    Row find(String id);
    @Select("""
        SELECT * FROM pm_intake_test_deployment WHERE intake_id=#{intakeId}
        ORDER BY created_at DESC, id DESC LIMIT 20
        """)
    List<Row> history(Long intakeId);
    /**
     * 按实际目标先查活动任务，再查最近完成的记录，保留失败、并发交错和同秒冲突的证据。
     * 同一目标即使改过绑定 ID 或 Job，也不能跳过新记录沿用旧的成功版本。
     */
    @Select("""
        SELECT * FROM pm_intake_test_deployment
        WHERE JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.businessLineCode')) = #{businessLineCode}
          AND JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.environmentCode')) = #{environmentCode}
          AND JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.projectPath')) = #{projectPath}
          AND JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.deployTarget')) = #{deployTarget}
        ORDER BY CASE WHEN active_key IS NOT NULL THEN 0 ELSE 1 END, updated_at DESC, created_at DESC, id DESC LIMIT 2
        """)
    List<Row> latestForTarget(@Param("businessLineCode") String businessLineCode,
                              @Param("environmentCode") String environmentCode,
                              @Param("projectPath") String projectPath,
                              @Param("deployTarget") String deployTarget);
    @Select("""
        SELECT * FROM pm_intake_test_deployment WHERE status IN ('PENDING','QUEUED','RUNNING')
        ORDER BY created_at LIMIT 30
        """)
    List<Row> pending();
    @Update("""
        UPDATE pm_intake_test_deployment SET status='PREPARING',updated_at=CURRENT_TIMESTAMP
        WHERE id=#{id} AND status='PENDING'
        """)
    int claim(String id);
    @Update("""
        UPDATE pm_intake_test_deployment SET plan_json=#{planJson},status=#{status},queue_id=#{queueId},
        build_number=#{buildNumber},build_url=#{buildUrl},actual_sha=#{actualSha},message=#{message},
        active_key=#{activeKey},updated_at=CURRENT_TIMESTAMP
        WHERE id=#{id} AND active_key IS NOT NULL
          AND status IN ('PREPARING','SUBMITTING','QUEUED','RUNNING')
          AND (build_number IS NULL OR build_number=#{buildNumber})
        """)
    int update(Row row);
    @Update("""
        UPDATE pm_intake_submit_test_review SET jenkins_environment_code=#{environment},
        jenkins_build_number=#{row.buildNumber},jenkins_build_url=#{row.buildUrl},jenkins_build_status=#{row.status},
        updated_at=CURRENT_TIMESTAMP WHERE intake_id=#{row.intakeId}
          AND EXISTS (SELECT 1 FROM pm_intake_test_deployment WHERE id=#{row.id} AND status=#{row.status})
        """)
    int updateReview(@Param("row") Row row, @Param("environment") String environment);
    @Update("""
        UPDATE pm_intake_test_deployment SET status='UNKNOWN',
        message='发布准备或提交被中断，请人工核对；未自动重发',updated_at=CURRENT_TIMESTAMP
        WHERE status IN ('PREPARING','SUBMITTING') AND updated_at < DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 10 MINUTE)
        """)
    int markInterrupted();

    /** 旧发布没有此行，巡检不能自行补建确认资格。 */
    @Insert("INSERT INTO pm_intake_test_input_confirmation(deployment_id,state) VALUES(#{id},'ARMED')")
    int armInput(String id);

    record InputConfirmation(String state, String inputId, String reasonCode) {}

    @Select("SELECT state,input_id,reason_code FROM pm_intake_test_input_confirmation WHERE deployment_id=#{id}")
    InputConfirmation inputConfirmation(String id);

    /** 仅当原发布仍在跟踪同一构建时才能离开 ARMED。多个巡检者只有一个能够取得发送资格。 */
    @Update("""
        UPDATE pm_intake_test_input_confirmation
        SET state=#{state},queue_id=#{row.queueId},build_number=#{row.buildNumber},input_id=#{inputId},
            reason_code=#{reason},claimed_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP
        WHERE deployment_id=#{row.id} AND state='ARMED'
          AND EXISTS (SELECT 1 FROM pm_intake_test_deployment
                      WHERE id=#{row.id} AND status='RUNNING' AND active_key=#{row.activeKey}
                        AND queue_id=#{row.queueId} AND build_number=#{row.buildNumber})
        """)
    int decideInput(@Param("row") Row row, @Param("inputId") String inputId,
                    @Param("state") String state, @Param("reason") String reason);

    @Update("""
        UPDATE pm_intake_test_input_confirmation
        SET state=CASE WHEN state='CONTINUED' THEN state ELSE #{state} END,
            reason_code=#{reason},updated_at=CURRENT_TIMESTAMP
        WHERE deployment_id=#{id} AND input_id=#{inputId} AND reason_code='CLAIMED'
          AND state IN ('SENDING','CONTINUED')
        """)
    int finishInput(@Param("id") String id, @Param("inputId") String inputId,
                    @Param("state") String state, @Param("reason") String reason);

    @Update("""
        UPDATE pm_intake_test_input_confirmation SET state='CONTINUED',updated_at=CURRENT_TIMESTAMP
        WHERE deployment_id=#{id} AND state IN ('SENDING','ACCEPTED','UNCERTAIN','MANUAL')
        """)
    int inputContinued(String id);

    @Update("""
        UPDATE pm_intake_test_input_confirmation
        SET state=CASE WHEN state='ARMED' THEN 'CLOSED' ELSE 'CONTINUED' END,updated_at=CURRENT_TIMESTAMP
        WHERE deployment_id=#{id} AND state NOT IN ('CLOSED','CONTINUED')
        """)
    int closeInput(String id);
}
