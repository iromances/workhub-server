package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeTestDeployment.Row;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.ReleaseItem;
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
        SELECT d.* FROM pm_intake_test_deployment d
        LEFT JOIN pm_intake_test_release_item i ON i.deployment_id=d.id
        WHERE d.intake_id=#{intakeId}
        ORDER BY d.created_at DESC, i.seq DESC, d.id DESC LIMIT 20 OFFSET #{offset}
        """)
    List<Row> history(@Param("intakeId") Long intakeId, @Param("offset") long offset);
    /**
     * 按实际目标先查活动任务，再查最近完成的记录，保留失败、并发交错和同秒冲突的证据。
     * 同一目标即使改过绑定 ID 或 Job，也不能跳过新记录沿用旧的成功版本。
     */
    @Select("""
        SELECT d.* FROM pm_intake_test_deployment d
        LEFT JOIN pm_intake_test_release_item i ON i.deployment_id=d.id
        WHERE JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.businessLineCode')) = #{businessLineCode}
          AND JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.environmentCode')) = #{environmentCode}
          AND JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.projectPath')) = #{projectPath}
          AND JSON_UNQUOTE(JSON_EXTRACT(plan_json, '$.binding.deployTarget')) = #{deployTarget}
        ORDER BY CASE WHEN active_key IS NOT NULL THEN 0 ELSE 1 END, updated_at DESC, created_at DESC, i.seq DESC, d.id DESC LIMIT 2
        """)
    List<Row> latestForTarget(@Param("businessLineCode") String businessLineCode,
                              @Param("environmentCode") String environmentCode,
                              @Param("projectPath") String projectPath,
                              @Param("deployTarget") String deployTarget);
    /** 先过滤等待共享资源的任务再分页，避免排队的任务挡住正在执行的构建。UNKNOWN 保持活动键。 */
    String BLOCKER = """
        FROM pm_intake_test_release_item prior_item
        JOIN pm_intake_test_deployment prior_job ON prior_job.id=prior_item.deployment_id
        WHERE prior_item.resource_key=i.resource_key AND prior_item.seq<i.seq
          AND (prior_job.active_key IS NOT NULL OR
               TIMESTAMPADD(SECOND,prior_item.gap_seconds,prior_job.updated_at)>CURRENT_TIMESTAMP)
        """;
    String WATCHABLE = """
        SELECT d.* FROM pm_intake_test_deployment d
        LEFT JOIN pm_intake_test_release_item i ON i.deployment_id=d.id
        WHERE (d.status IN ('QUEUED','RUNNING')
           OR (d.status='PENDING' AND (i.resource_key IS NULL OR NOT EXISTS (SELECT 1
        """ + BLOCKER + ")))) ";
    int POLL_PAGE_SIZE = 30;
    String WATCH_ORDER = " ORDER BY d.created_at,d.id LIMIT " + POLL_PAGE_SIZE;
    @Select(WATCHABLE + WATCH_ORDER)
    List<Row> pending();

    @Select(WATCHABLE + "AND (d.created_at>#{createdAt} OR (d.created_at=#{createdAt} AND d.id>#{id}))" + WATCH_ORDER)
    List<Row> pendingAfter(Row cursor);

    @Select("""
        SELECT CASE WHEN prior_job.status='UNKNOWN' THEN '同组任务结果待核实'
                    WHEN prior_job.active_key IS NOT NULL THEN '等待同组任务结束'
                    ELSE '同组任务已结束，等待发布间隔' END
        FROM pm_intake_test_release_item i
        JOIN pm_intake_test_release_item prior_item ON prior_item.resource_key=i.resource_key AND prior_item.seq<i.seq
        JOIN pm_intake_test_deployment prior_job ON prior_job.id=prior_item.deployment_id
        WHERE i.deployment_id=#{id}
          AND (prior_job.active_key IS NOT NULL OR
               TIMESTAMPADD(SECOND,prior_item.gap_seconds,prior_job.updated_at)>CURRENT_TIMESTAMP)
        ORDER BY prior_item.seq LIMIT 1
        """)
    String waitingReason(String id);

    @Insert("""
        INSERT INTO pm_intake_test_release_cycle(intake_id,cycle_id) VALUES(#{id},#{cycle})
        ON DUPLICATE KEY UPDATE intake_id=#{id}
        """)
    void lockCycle(@Param("id") Long id, @Param("cycle") String cycle);

    @Select("SELECT cycle_id FROM pm_intake_test_release_cycle WHERE intake_id=#{id} FOR UPDATE")
    String lockedCycle(Long id);

    @Select("SELECT cycle_id FROM pm_intake_test_release_cycle WHERE intake_id=#{id}")
    String cycle(Long id);

    @Update("UPDATE pm_intake_test_release_cycle SET cycle_id=#{cycle} WHERE intake_id=#{id}")
    void changeCycle(@Param("id") Long id, @Param("cycle") String cycle);

    @Insert("""
        INSERT INTO pm_intake_test_release_resource(resource_key) VALUES(#{key})
        ON DUPLICATE KEY UPDATE resource_key=#{key}
        """)
    void lockResource(String key);

    @Insert("""
        INSERT INTO pm_intake_test_release_item
        (deployment_id,intake_id,cycle_id,batch_id,system_name,resource_key,gap_seconds)
        VALUES(#{deploymentId},#{intakeId},#{cycleId},#{batchId},#{systemName},#{resourceKey},#{gapSeconds})
        """)
    void addItem(ReleaseItem item);

    String ITEM_COLUMNS = """
        i.deployment_id,i.intake_id,i.cycle_id,i.batch_id,i.system_name,i.resource_key,i.gap_seconds,
        i.health_status,i.health_by,i.health_note,i.health_at
        """;

    @Select("<script>SELECT " + ITEM_COLUMNS + """
        FROM pm_intake_test_release_item i WHERE i.deployment_id IN
        <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        </script>
        """)
    List<ReleaseItem> historyItems(@Param("ids") List<String> ids);

    @Select("SELECT " + ITEM_COLUMNS + """
        FROM pm_intake_test_release_item i
        WHERE i.intake_id=#{id} AND i.cycle_id=#{cycle}
          AND NOT EXISTS (SELECT 1 FROM pm_intake_test_release_item newer
                          WHERE newer.intake_id=i.intake_id AND newer.cycle_id=i.cycle_id
                            AND newer.system_name=i.system_name AND newer.seq>i.seq)
        ORDER BY i.seq
        """)
    List<ReleaseItem> currentItems(@Param("id") Long id, @Param("cycle") String cycle);

    @Select("""
        SELECT i.deployment_id FROM pm_intake_test_release_item i
        JOIN pm_intake_test_deployment d ON d.id=i.deployment_id
        WHERE i.intake_id=#{id} AND i.system_name=#{system} AND d.active_key IS NOT NULL LIMIT 1 FOR UPDATE
        """)
    String activeSystem(@Param("id") Long id, @Param("system") String system);

    @Update("""
        UPDATE pm_intake_test_release_item
        SET health_status=#{status},health_by=#{actor},health_note=#{note},health_at=CURRENT_TIMESTAMP
        WHERE deployment_id=#{id} AND health_status='PENDING'
          AND EXISTS (SELECT 1 FROM pm_intake_test_deployment WHERE id=#{id} AND status='SUCCESS')
        """)
    int recordHealth(@Param("id") String id, @Param("status") String status,
                     @Param("actor") String actor, @Param("note") String note);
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
    /** 补发后主表不再指向旧构建。单目标保留旧接口的摘要，多系统由清单呈现。 */
    @Update("""
        UPDATE pm_intake_submit_test_review SET jenkins_build_number=NULL,jenkins_build_url=NULL,
            jenkins_build_status=CASE WHEN (SELECT COUNT(DISTINCT system_name) FROM pm_intake_test_release_item
                WHERE intake_id=#{intakeId} AND cycle_id=#{cycle})>1 THEN 'MULTI' ELSE 'PENDING' END,
            updated_at=CURRENT_TIMESTAMP WHERE intake_id=#{intakeId}
        """)
    void resetSupplementReview(@Param("intakeId") Long intakeId, @Param("cycle") String cycle);

    @Update("""
        UPDATE pm_intake_submit_test_review SET jenkins_environment_code=COALESCE(jenkins_environment_code,#{environment}),
        jenkins_build_number=#{row.buildNumber},jenkins_build_url=#{row.buildUrl},jenkins_build_status=#{row.status},
        updated_at=CURRENT_TIMESTAMP WHERE intake_id=#{row.intakeId}
          AND EXISTS (SELECT 1 FROM pm_intake_test_deployment WHERE id=#{row.id} AND status=#{row.status})
          AND (NOT EXISTS (SELECT 1 FROM pm_intake_test_release_cycle WHERE intake_id=#{row.intakeId})
               OR EXISTS (SELECT 1 FROM pm_intake_test_release_item i
                   JOIN pm_intake_test_release_cycle c ON c.intake_id=i.intake_id AND c.cycle_id=i.cycle_id
                   WHERE i.intake_id=#{row.intakeId} AND i.deployment_id=#{row.id}
                     AND NOT EXISTS (SELECT 1 FROM pm_intake_test_release_item other
                            WHERE other.intake_id=i.intake_id AND other.cycle_id=i.cycle_id
                              AND (other.system_name<>i.system_name OR other.seq>i.seq))))
        """)
    int updateReview(@Param("row") Row row, @Param("environment") String environment);
    @Update("""
        UPDATE pm_intake_test_deployment SET status='UNKNOWN',
        message='发布准备或提交被中断，请人工核对；未自动重发',updated_at=CURRENT_TIMESTAMP
        WHERE status IN ('PREPARING','SUBMITTING') AND updated_at < TIMESTAMPADD(MINUTE,-10,CURRENT_TIMESTAMP)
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
