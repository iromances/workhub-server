package cn.aslight.workhub.dao.agent;

import cn.aslight.workhub.model.agent.*;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

/** 所有状态变更使用版本或持有者条件；锁仅覆盖数据库事务，不跨外部调用。 */
@Mapper
public interface AgentMapper {
    String AGENT_COLUMNS = "id, name, configuration_json, enabled, owner_name, version, created_at, updated_at";
    String TASK_COLUMNS = "id, agent_id, request_key, request_hash, specification_json, requested_by, schedule_mode, cron_expression, "
            + "zone_id, misfire_policy, schedule_enabled, next_run_at, version, created_at, updated_at";
    String RUN_COLUMNS = "id, task_id, agent_id, trigger_key, requested_by, configuration_json, specification_json, provider_binding_json, "
            + "status, step_count, elapsed_millis, cancel_requested, owner_token, lease_until, external_handle, "
            + "result_text, error_message, version, created_at, updated_at, interaction, conversation_id, message_id";
    String CONVERSATION_COLUMNS = "id, agent_id, title, native_session_id, cli_type, context_version, created_by, version, created_at, updated_at";
    String MESSAGE_COLUMNS = "id, conversation_id, agent_id, ordinal, role, content, run_id, request_key, created_by, created_at";

    @Select("SELECT " + AGENT_COLUMNS + " FROM pm_agent_definition WHERE id=#{id}")
    AgentDefinitionEntity findAgent(String id);

    @Select("SELECT " + AGENT_COLUMNS + " FROM pm_agent_definition WHERE id=#{id} FOR UPDATE")
    AgentDefinitionEntity lockAgent(String id);

    @Select("SELECT " + AGENT_COLUMNS + " FROM pm_agent_definition WHERE (#{owner} IS NULL OR owner_name=#{owner}) ORDER BY created_at DESC,id LIMIT #{limit} OFFSET #{offset}")
    List<AgentDefinitionEntity> listAgents(@Param("owner") String owner, @Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM pm_agent_definition WHERE (#{owner} IS NULL OR owner_name=#{owner})")
    long countAgents(String owner);

    @Insert("""
            INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,version,created_at,updated_at)
            VALUES (#{id},#{name},#{configurationJson},#{enabled},#{ownerName},#{version},#{createdAt},#{updatedAt})
            """)
    int insertAgent(AgentDefinitionEntity entity);

    @Update("""
            UPDATE pm_agent_definition SET name=#{name},configuration_json=#{configurationJson},version=version+1,updated_at=#{updatedAt}
            WHERE id=#{id} AND version=#{version}
            """)
    int updateAgent(AgentDefinitionEntity entity);

    @Update("UPDATE pm_agent_definition SET enabled=#{enabled},version=version+1,updated_at=#{now} WHERE id=#{id} AND version=#{version}")
    int setEnabled(@Param("id") String id, @Param("version") long version, @Param("enabled") boolean enabled, @Param("now") LocalDateTime now);

    @Select("SELECT " + TASK_COLUMNS + " FROM pm_agent_task WHERE id=#{id}")
    AgentTaskEntity findTask(String id);

    @Select("SELECT " + TASK_COLUMNS + " FROM pm_agent_task WHERE id=#{id} FOR UPDATE")
    AgentTaskEntity lockTask(String id);

    @Select("SELECT " + TASK_COLUMNS + " FROM pm_agent_task WHERE agent_id=#{agentId} AND request_key=#{key}")
    AgentTaskEntity findTaskByKey(@Param("agentId") String agentId, @Param("key") String key);

    /** 职责执行任务认领（REQ-7fecce00）：员工名下运行次数最多的手工分派任务，同数取创建最早、再按 ID；需求开发与问题修复任务不参与。 */
    @Select("SELECT " + TASK_COLUMNS + " FROM pm_agent_task WHERE agent_id=#{agentId} AND request_key NOT LIKE 'intake-dev-%' "
            + "AND request_key NOT LIKE 'fix-%' ORDER BY (SELECT COUNT(*) FROM pm_agent_run r WHERE r.task_id=pm_agent_task.id) DESC, "
            + "pm_agent_task.created_at, pm_agent_task.id LIMIT 1")
    AgentTaskEntity findDutyCandidate(@Param("agentId") String agentId);

    @Update("UPDATE pm_agent_task SET request_key=#{requestKey} WHERE id=#{id}")
    int updateTaskRequestKey(@Param("id") String id, @Param("requestKey") String requestKey);

    @Select("SELECT " + TASK_COLUMNS + " FROM pm_agent_task WHERE agent_id=#{agentId} ORDER BY created_at DESC,id LIMIT #{limit} OFFSET #{offset}")
    List<AgentTaskEntity> listTasks(@Param("agentId") String agentId, @Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM pm_agent_task WHERE agent_id=#{agentId}")
    long countTasks(String agentId);

    @Insert("""
            INSERT INTO pm_agent_task(id,agent_id,request_key,request_hash,specification_json,requested_by,schedule_mode,cron_expression,
              zone_id,misfire_policy,schedule_enabled,next_run_at,version,created_at,updated_at)
            VALUES (#{id},#{agentId},#{requestKey},#{requestHash},#{specificationJson},#{requestedBy},#{scheduleMode},#{cronExpression},
              #{zoneId},#{misfirePolicy},#{scheduleEnabled},#{nextRunAt},#{version},#{createdAt},#{updatedAt})
            """)
    int insertTask(AgentTaskEntity entity);

    @Update("""
            UPDATE pm_agent_task SET schedule_mode=#{scheduleMode},cron_expression=#{cronExpression},zone_id=#{zoneId},
              misfire_policy=#{misfirePolicy},schedule_enabled=#{scheduleEnabled},next_run_at=#{nextRunAt},
              version=version+1,updated_at=#{updatedAt} WHERE id=#{id} AND version=#{version}
            """)
    int updateSchedule(AgentTaskEntity entity);

    @Update("""
            <script>
            UPDATE pm_agent_task SET specification_json=#{specificationJson},
              <if test="schedule != null">schedule_mode=#{schedule.mode},cron_expression=#{schedule.cronExpression},zone_id=#{schedule.zoneId},
                misfire_policy=#{schedule.misfirePolicy},schedule_enabled=#{schedule.enabled},next_run_at=#{nextRunAt},</if>
              version=version+1,updated_at=#{updatedAt} WHERE id=#{id} AND version=#{version}
            </script>
            """)
    int updateTaskSpecification(@Param("id") String id, @Param("version") long version,
                                @Param("specificationJson") String specificationJson, @Param("schedule") AgentScheduleRequest schedule,
                                @Param("nextRunAt") LocalDateTime nextRunAt, @Param("updatedAt") LocalDateTime updatedAt);

    /** 删除前核对：未结束运行（含排队/执行中/待核对）阻止物理删除。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE task_id=#{taskId} AND status NOT IN ('COMPLETED','FAILED','CANCELLED','WAITING_INPUT')")
    int countUnfinishedRuns(@Param("taskId") String taskId);

    /** 删除前核对：运行挂接的过程数据与将一并清除的轨迹行数，任一过程数据非零即拒绝删除。 */
    @Select("""
            SELECT (SELECT COUNT(*) FROM pm_agent_event e WHERE e.run_id IN (SELECT id FROM pm_agent_run WHERE task_id=#{taskId})) AS events,
                   (SELECT COUNT(*) FROM pm_agent_artifact a WHERE a.run_id IN (SELECT id FROM pm_agent_run WHERE task_id=#{taskId})) AS artifacts,
                   (SELECT COUNT(*) FROM pm_agent_observation o JOIN pm_agent_run r ON o.run_id=r.id WHERE r.task_id=#{taskId}) AS observations,
                   (SELECT COUNT(*) FROM pm_agent_change_set c JOIN pm_agent_run r2 ON c.run_id=r2.id WHERE r2.task_id=#{taskId}) AS changeSets,
                   (SELECT COUNT(*) FROM pm_agent_code_workspace w JOIN pm_agent_run r3 ON w.run_id=r3.id WHERE r3.task_id=#{taskId}) AS codeWorkspaces,
                   (SELECT COUNT(*) FROM pm_agent_build_test b JOIN pm_agent_run r4 ON b.run_id=r4.id WHERE r4.task_id=#{taskId}) AS buildTests,
                   (SELECT COUNT(*) FROM pm_agent_release_plan p JOIN pm_agent_run r5 ON p.run_id=r5.id WHERE r5.task_id=#{taskId}) AS releasePlans,
                   (SELECT COUNT(*) FROM pm_agent_deployment dp JOIN pm_agent_run r6 ON dp.run_id=r6.id WHERE r6.task_id=#{taskId}) AS deployments,
                   (SELECT COUNT(*) FROM pm_agent_verification v JOIN pm_agent_run r7 ON v.run_id=r7.id WHERE r7.task_id=#{taskId}) AS verifications,
                   (SELECT COUNT(*) FROM pm_agent_inspection_item i JOIN pm_agent_run r8 ON i.assigned_run_id=r8.id WHERE r8.task_id=#{taskId}) AS inspectionItems,
                   (SELECT COUNT(*) FROM pm_autonomy_case_run cr JOIN pm_agent_run r9 ON cr.run_id=r9.id WHERE r9.task_id=#{taskId}) AS autonomyCases
            """)
    TaskRemovalCounts taskRemovalCounts(@Param("taskId") String taskId);

    @Delete("DELETE FROM pm_agent_artifact WHERE run_id IN (SELECT id FROM pm_agent_run WHERE task_id=#{taskId})")
    int deleteArtifactsByTask(@Param("taskId") String taskId);

    @Delete("DELETE FROM pm_agent_event WHERE run_id IN (SELECT id FROM pm_agent_run WHERE task_id=#{taskId})")
    int deleteEventsByTask(@Param("taskId") String taskId);

    @Delete("DELETE FROM pm_agent_run WHERE task_id=#{taskId}")
    int deleteRunsByTask(@Param("taskId") String taskId);

    @Delete("DELETE FROM pm_agent_task WHERE id=#{id} AND version=#{version}")
    int deleteTaskById(@Param("id") String id, @Param("version") long version);

    @Delete("DELETE FROM pm_agent_artifact WHERE run_id=#{runId}")
    int deleteArtifactsByRun(@Param("runId") String runId);

    @Delete("DELETE FROM pm_agent_event WHERE run_id=#{runId}")
    int deleteEventsByRun(@Param("runId") String runId);

    @Delete("DELETE FROM pm_agent_run WHERE id=#{id} AND version=#{version}")
    int deleteRunById(@Param("id") String id, @Param("version") long version);

    /** Agent 删除前核对：未结束运行与启用中周期任务阻止物理删除。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId} AND status NOT IN ('COMPLETED','FAILED','CANCELLED','WAITING_INPUT')")
    int countUnfinishedRunsByAgent(@Param("agentId") String agentId);

    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId}")
    long countRunsByAgent(@Param("agentId") String agentId);

    @Select("SELECT COUNT(*) FROM pm_agent_task WHERE agent_id=#{agentId} AND schedule_enabled=1")
    int countEnabledSchedulesByAgent(@Param("agentId") String agentId);

    /** Agent 删除前核对：全部运行挂接的过程数据，与任务删除同类别同口径。 */
    @Select("""
            SELECT (SELECT COUNT(*) FROM pm_agent_event e WHERE e.run_id IN (SELECT id FROM pm_agent_run WHERE agent_id=#{agentId})) AS events,
                   (SELECT COUNT(*) FROM pm_agent_artifact a WHERE a.run_id IN (SELECT id FROM pm_agent_run WHERE agent_id=#{agentId})) AS artifacts,
                   (SELECT COUNT(*) FROM pm_agent_observation o WHERE o.agent_id=#{agentId}) AS observations,
                   (SELECT COUNT(*) FROM pm_agent_change_set c JOIN pm_agent_run r2 ON c.run_id=r2.id WHERE r2.agent_id=#{agentId}) AS changeSets,
                   (SELECT COUNT(*) FROM pm_agent_code_workspace w JOIN pm_agent_run r3 ON w.run_id=r3.id WHERE r3.agent_id=#{agentId}) AS codeWorkspaces,
                   (SELECT COUNT(*) FROM pm_agent_build_test b JOIN pm_agent_run r4 ON b.run_id=r4.id WHERE r4.agent_id=#{agentId}) AS buildTests,
                   (SELECT COUNT(*) FROM pm_agent_release_plan p JOIN pm_agent_run r5 ON p.run_id=r5.id WHERE r5.agent_id=#{agentId}) AS releasePlans,
                   (SELECT COUNT(*) FROM pm_agent_deployment dp JOIN pm_agent_run r6 ON dp.run_id=r6.id WHERE r6.agent_id=#{agentId}) AS deployments,
                   (SELECT COUNT(*) FROM pm_agent_verification v JOIN pm_agent_run r7 ON v.run_id=r7.id WHERE r7.agent_id=#{agentId}) AS verifications,
                   (SELECT COUNT(*) FROM pm_agent_inspection_item i JOIN pm_agent_run r8 ON i.assigned_run_id=r8.id WHERE r8.agent_id=#{agentId}) AS inspectionItems,
                   (SELECT COUNT(*) FROM pm_autonomy_case_run cr JOIN pm_agent_run r9 ON cr.run_id=r9.id WHERE r9.agent_id=#{agentId}) AS autonomyCases
            """)
    TaskRemovalCounts agentRemovalCounts(@Param("agentId") String agentId);

    @Delete("DELETE FROM pm_agent_artifact WHERE run_id IN (SELECT id FROM pm_agent_run WHERE agent_id=#{agentId})")
    int deleteArtifactsByAgent(@Param("agentId") String agentId);

    @Delete("DELETE FROM pm_agent_event WHERE run_id IN (SELECT id FROM pm_agent_run WHERE agent_id=#{agentId})")
    int deleteEventsByAgent(@Param("agentId") String agentId);

    @Delete("DELETE FROM pm_agent_run WHERE agent_id=#{agentId}")
    int deleteRunsByAgent(@Param("agentId") String agentId);

    @Delete("DELETE FROM pm_agent_task WHERE agent_id=#{agentId}")
    int deleteTasksByAgent(@Param("agentId") String agentId);

    @Delete("DELETE FROM pm_agent_definition WHERE id=#{id} AND version=#{version}")
    int deleteAgentById(@Param("id") String id, @Param("version") long version);

    record TaskRemovalCounts(long events, long artifacts, long observations, long changeSets, long codeWorkspaces,
                             long buildTests, long releasePlans, long deployments, long verifications,
                             long inspectionItems, long autonomyCases) {
        public boolean hasProcessData() {
            return observations + changeSets + codeWorkspaces + buildTests + releasePlans + deployments
                    + verifications + inspectionItems + autonomyCases > 0;
        }
        public String processCategories() {
            var names = new java.util.ArrayList<String>();
            if (observations > 0) names.add("巡检观测");
            if (changeSets > 0) names.add("候选变更");
            if (codeWorkspaces > 0) names.add("代码工作区");
            if (buildTests > 0) names.add("构建测试");
            if (releasePlans > 0) names.add("发布计划");
            if (deployments > 0) names.add("部署回执");
            if (verifications > 0) names.add("业务复查");
            if (inspectionItems > 0) names.add("巡检分配");
            if (autonomyCases > 0) names.add("问题协作");
            return String.join("、", names);
        }
    }

    @Select("""
            SELECT t.id FROM pm_agent_task t JOIN pm_agent_definition a ON a.id=t.agent_id
            WHERE t.schedule_enabled=1 AND t.next_run_at <= #{now} AND a.enabled=1
            ORDER BY t.next_run_at,t.id LIMIT 100
            """)
    List<String> findDueTaskIds(LocalDateTime now);

    @Update("UPDATE pm_agent_task SET next_run_at=#{next},version=version+1,updated_at=#{now} WHERE id=#{id} AND version=#{version}")
    int advanceSchedule(@Param("id") String id, @Param("version") long version, @Param("next") LocalDateTime next, @Param("now") LocalDateTime now);

    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE id=#{id}")
    AgentRunEntity findRun(String id);

    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE id=#{id} FOR UPDATE")
    AgentRunEntity lockRun(String id);

    /** 巡检调用结果与其业务变更同事务；恢复只按原运行及调用键读取，不能跨调用猜测。 */
    @Select("SELECT result_json FROM pm_agent_inspection_call WHERE run_id=#{runId} AND tool_key=#{key}")
    String findInspectionCallResult(@Param("runId") String runId, @Param("key") String key);

    @Select("SELECT result_json FROM pm_agent_verification_call WHERE run_id=#{runId} AND tool_key=#{key} AND tool_code=#{tool}")
    String findVerificationCallResult(@Param("runId") String runId, @Param("key") String key, @Param("tool") String tool);

    @Select("SELECT result_json FROM pm_agent_build_test_call WHERE run_id=#{runId} AND tool_key=#{key} AND tool_code=#{tool}")
    String findBuildTestCallResult(@Param("runId") String runId,@Param("key") String key,@Param("tool") String tool);

    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE task_id=#{taskId} AND trigger_key=#{key}")
    AgentRunEntity findRunByKey(@Param("taskId") String taskId, @Param("key") String key);

    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE task_id=#{taskId} ORDER BY created_at DESC,id LIMIT #{limit} OFFSET #{offset}")
    List<AgentRunEntity> listRuns(@Param("taskId") String taskId, @Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE task_id=#{taskId}")
    long countRuns(String taskId);

    /** 员工全部历史运行（含需求开发、问题修复等系统任务的运行），按开始时间倒序。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE agent_id=#{agentId} ORDER BY created_at DESC,id LIMIT #{limit} OFFSET #{offset}")
    List<AgentRunEntity> listRunsByAgent(@Param("agentId") String agentId, @Param("offset") int offset, @Param("limit") int limit);

    /** 增量数据窗口基线：本任务最近一次已完成运行（排除当前运行）的开始时间。 */
    @Select("SELECT created_at FROM pm_agent_run WHERE task_id=#{taskId} AND id<>#{runId} AND status='COMPLETED' ORDER BY created_at DESC LIMIT 1")
    LocalDateTime lastCompletedRunStart(@Param("taskId") String taskId, @Param("runId") String runId);

    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId} AND status IN ('QUEUED','RUNNING','WAITING_RESOURCE','CANCELLING')")
    int countPendingRuns(String agentId);

    @Insert("""
            INSERT INTO pm_agent_run(id,task_id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,
              status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,interaction,conversation_id,message_id)
            VALUES (#{id},#{taskId},#{agentId},#{triggerKey},#{requestedBy},#{configurationJson},#{specificationJson},#{providerBindingJson},
              #{status},#{stepCount},#{elapsedMillis},#{cancelRequested},#{version},#{createdAt},#{updatedAt},#{interaction},#{conversationId},#{messageId})
            """)
    int insertRun(AgentRunEntity entity);

    @Update("""
            UPDATE pm_agent_run SET cancel_requested=1,
              status=CASE WHEN owner_token IS NOT NULL OR external_handle IS NOT NULL THEN 'CANCELLING' ELSE 'CANCELLED' END,
              version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
            """)
    int requestCancel(@Param("id") String id, @Param("version") long version, @Param("now") LocalDateTime now);

    @Select("SELECT id FROM pm_agent_run WHERE agent_id=#{agentId} AND status NOT IN ('COMPLETED','FAILED','CANCELLED') ORDER BY id")
    List<String> findActiveRunIds(String agentId);

    @Update("""
            UPDATE pm_agent_run SET status=CASE WHEN status='WAITING_INPUT' THEN 'QUEUED' ELSE status END,
              version=version+1,updated_at=#{now} WHERE id=#{id} AND version=#{version}
              AND status IN ('QUEUED','RUNNING','WAITING_INPUT','WAITING_RESOURCE') AND cancel_requested=0
            """)
    int acceptMessage(@Param("id") String id, @Param("version") long version, @Param("now") LocalDateTime now);

    @Select("SELECT id FROM pm_agent_dispatch_lock WHERE id='DISPATCH' FOR UPDATE")
    String lockDispatcher();

    @Select("SELECT id FROM pm_agent_run WHERE status='QUEUED' AND owner_token IS NULL AND external_handle IS NULL AND cancel_requested=0 AND EXISTS (SELECT 1 FROM pm_agent_definition a WHERE a.id=pm_agent_run.agent_id AND a.enabled=1) ORDER BY created_at,id LIMIT 100")
    List<String> findQueuedRunIds();

    /** 只统计租约仍存活的运行；执行器失联后被恢复为 WAITING_RESOURCE 的残留 owner（租约已过期）不再占用并发额度。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE owner_token IS NOT NULL AND lease_until>#{now} AND (#{agentId} IS NULL OR agent_id=#{agentId})")
    int countOwnedRuns(@Param("agentId") String agentId, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pm_agent_run SET status='RUNNING',owner_token=#{owner},lease_until=#{lease},version=version+1,updated_at=#{now}
            WHERE id=#{id} AND status='QUEUED' AND owner_token IS NULL AND external_handle IS NULL AND cancel_requested=0
            """)
    int claimRun(@Param("id") String id, @Param("owner") String owner, @Param("lease") LocalDateTime lease, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pm_agent_run SET lease_until=#{lease},elapsed_millis=#{elapsed},updated_at=#{now}
            WHERE id=#{id} AND owner_token=#{owner} AND lease_until>#{now} AND status IN ('RUNNING','CANCELLING')
              AND elapsed_millis<=#{elapsed}
            """)
    int heartbeat(@Param("id") String id, @Param("owner") String owner, @Param("lease") LocalDateTime lease,
                  @Param("elapsed") long elapsed, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pm_agent_run SET step_count=step_count+1,version=version+1,updated_at=#{now}
            WHERE id=#{id} AND owner_token=#{owner} AND cancel_requested=0 AND status='RUNNING' AND lease_until>#{now}
            """)
    int incrementStep(@Param("id") String id, @Param("owner") String owner, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pm_agent_run SET external_handle=#{handle},version=version+1,updated_at=#{now}
            WHERE id=#{id} AND owner_token=#{owner} AND status IN ('RUNNING','CANCELLING') AND lease_until>#{now}
            """)
    int setExternalHandle(@Param("id") String id, @Param("owner") String owner, @Param("handle") String handle, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pm_agent_run SET status=#{status},result_text=#{result},error_message=#{error},owner_token=NULL,
              lease_until=NULL,version=version+1,updated_at=#{now}
            WHERE id=#{id} AND owner_token=#{owner} AND external_handle IS NULL AND lease_until>#{now}
            """)
    int finishRun(@Param("id") String id, @Param("owner") String owner, @Param("status") String status,
                  @Param("result") String result, @Param("error") String error, @Param("now") LocalDateTime now);

    @Select("SELECT id FROM pm_agent_run WHERE owner_token IS NOT NULL AND lease_until<=#{now} AND status IN ('RUNNING','CANCELLING','WAITING_RESOURCE') ORDER BY updated_at,id LIMIT 100")
    List<String> findExpiredRunIds(LocalDateTime now);

    @Update("""
            UPDATE pm_agent_run SET status=#{status},owner_token=#{owner},lease_until=#{lease},external_handle=#{handle},error_message=#{error},
              version=version+1,updated_at=#{now} WHERE id=#{id} AND version=#{version}
            """)
    int recoverRun(@Param("id") String id, @Param("version") long version, @Param("status") String status,
                   @Param("owner") String owner, @Param("lease") LocalDateTime lease,
                   @Param("handle") String handle, @Param("error") String error, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pm_agent_run SET status=#{status},cancel_requested=#{cancelled},owner_token=NULL,lease_until=NULL,
              external_handle=NULL,error_message=#{message},version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND owner_token IS NOT NULL AND external_handle IS NOT NULL
              AND lease_until<=#{now} AND status IN ('RUNNING','CANCELLING','WAITING_RESOURCE')
            """)
    int reconcileRun(@Param("id") String id, @Param("version") long version, @Param("status") String status,
                     @Param("cancelled") boolean cancelled, @Param("message") String message, @Param("now") LocalDateTime now);

    @Select("SELECT id,run_id,event_key,ordinal,kind,payload_json,actor,created_at FROM pm_agent_event WHERE run_id=#{runId} ORDER BY ordinal LIMIT 5000")
    List<AgentEventEntity> listEvents(String runId);

    @Select("SELECT id,run_id,event_key,ordinal,kind,payload_json,actor,created_at FROM pm_agent_event WHERE run_id=#{runId} AND event_key=#{key}")
    AgentEventEntity findEventByKey(@Param("runId") String runId, @Param("key") String key);

    @Select("SELECT COALESCE(MAX(ordinal),0)+1 FROM pm_agent_event WHERE run_id=#{runId}")
    long nextEventOrdinal(String runId);

    @Insert("""
            INSERT INTO pm_agent_event(id,run_id,event_key,ordinal,kind,payload_json,actor,created_at)
            VALUES (#{id},#{runId},#{eventKey},#{ordinal},#{kind},#{payloadJson},#{actor},#{createdAt})
            """)
    int insertEvent(AgentEventEntity event);

    @Select("SELECT id,run_id,artifact_key,kind,provenance,payload_json,content_hash,created_at FROM pm_agent_artifact WHERE run_id=#{runId} ORDER BY created_at,id LIMIT 500")
    List<AgentArtifactEntity> listArtifacts(String runId);

    @Select("SELECT id,run_id,artifact_key,kind,provenance,payload_json,content_hash,created_at FROM pm_agent_artifact WHERE run_id=#{runId} AND artifact_key=#{key}")
    AgentArtifactEntity findArtifact(@Param("runId") String runId, @Param("key") String key);

    @Insert("""
            INSERT INTO pm_agent_artifact(id,run_id,artifact_key,kind,provenance,payload_json,content_hash,created_at)
            VALUES (#{id},#{runId},#{artifactKey},#{kind},#{provenance},#{payloadJson},#{contentHash},#{createdAt})
            """)
    int insertArtifact(AgentArtifactEntity artifact);

    @Insert("""
            INSERT INTO pm_agent_audit(id,object_type,object_id,action,actor,payload_json,created_at)
            VALUES (#{id},#{type},#{objectId},#{action},#{actor},#{payload},#{now})
            """)
    int insertAudit(@Param("id") String id, @Param("type") String type, @Param("objectId") String objectId,
                    @Param("action") String action, @Param("actor") String actor, @Param("payload") String payload,
                    @Param("now") LocalDateTime now);

    // ---- REQ-5e0a9e11：会话、消息、交付物与对话轮次 ----

    @Insert("""
            INSERT INTO pm_agent_conversation(id,agent_id,title,native_session_id,cli_type,context_version,created_by,version,created_at,updated_at)
            VALUES (#{id},#{agentId},#{title},#{nativeSessionId},#{cliType},#{contextVersion},#{createdBy},#{version},#{createdAt},#{updatedAt})
            """)
    int insertConversation(AgentConversationEntity entity);

    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM pm_agent_conversation WHERE id=#{id}")
    AgentConversationEntity findConversation(String id);

    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM pm_agent_conversation WHERE id=#{id} FOR UPDATE")
    AgentConversationEntity lockConversation(String id);

    /** 会话列表行：含进行中的对话轮次（数量与运行 ID）与最近一条消息，供列表摘要合成。 */
    @Select("""
            SELECT c.id, c.agent_id, c.title, c.created_by, c.created_at, c.updated_at,
              (SELECT COUNT(*) FROM pm_agent_run r WHERE r.conversation_id=c.id AND r.interaction='CHAT'
                 AND r.status IN ('QUEUED','RUNNING','CANCELLING')) AS active_turns,
              (SELECT r2.id FROM pm_agent_run r2 WHERE r2.conversation_id=c.id AND r2.interaction='CHAT'
                 AND r2.status IN ('QUEUED','RUNNING','CANCELLING') ORDER BY r2.created_at, r2.id LIMIT 1) AS active_run_id,
              m.role AS last_message_role, m.content AS last_message_content,
              um.content AS last_user_content, c.version
            FROM pm_agent_conversation c
            LEFT JOIN pm_agent_message m ON m.id=(SELECT id FROM pm_agent_message WHERE conversation_id=c.id ORDER BY ordinal DESC LIMIT 1)
            LEFT JOIN pm_agent_message um ON um.id=(SELECT id FROM pm_agent_message WHERE conversation_id=c.id AND role='USER' ORDER BY ordinal DESC LIMIT 1)
            WHERE c.agent_id=#{agentId} AND (#{owner} IS NULL OR c.created_by=#{owner})
              AND (#{keyword} IS NULL OR c.title LIKE CONCAT('%',#{keyword},'%'))
            ORDER BY c.updated_at DESC, c.id DESC LIMIT #{limit} OFFSET #{offset}
            """)
    List<ConversationSummaryRow> listConversationSummaries(@Param("agentId") String agentId, @Param("owner") String owner,
                                                            @Param("keyword") String keyword, @Param("offset") int offset, @Param("limit") int limit);

    @Select("""
            SELECT COUNT(*) FROM pm_agent_conversation c
            WHERE c.agent_id=#{agentId} AND (#{owner} IS NULL OR c.created_by=#{owner})
              AND (#{keyword} IS NULL OR c.title LIKE CONCAT('%',#{keyword},'%'))
            """)
    long countConversations(@Param("agentId") String agentId, @Param("owner") String owner, @Param("keyword") String keyword);

    @Select("SELECT COUNT(*) FROM pm_agent_conversation WHERE agent_id=#{agentId}")
    long countConversationsByAgent(@Param("agentId") String agentId);

    /** 会话最近活动时间更新（发送/重发轮次后调用），列表按 updated_at 倒序。 */
    @Update("UPDATE pm_agent_conversation SET updated_at=#{now} WHERE id=#{id}")
    int touchConversation(@Param("id") String id, @Param("now") LocalDateTime now);

    /** 员工配置版本高于会话记录时，下一轮开始前更新基线（REQ-5e0a9e11 §3 工位目录）。 */
    @Update("UPDATE pm_agent_conversation SET context_version=#{contextVersion},version=version+1,updated_at=#{now} WHERE id=#{id}")
    int updateConversationContextVersion(@Param("id") String id, @Param("contextVersion") long contextVersion, @Param("now") LocalDateTime now);

    @Delete("DELETE FROM pm_agent_conversation WHERE id=#{id} AND version=#{version}")
    int deleteConversationById(@Param("id") String id, @Param("version") long version);

    @Delete("DELETE FROM pm_agent_conversation WHERE agent_id=#{agentId}")
    int deleteConversationsByAgent(@Param("agentId") String agentId);

    @Insert("""
            INSERT INTO pm_agent_message(id,conversation_id,agent_id,ordinal,role,content,run_id,request_key,created_by,created_at)
            VALUES (#{id},#{conversationId},#{agentId},#{ordinal},#{role},#{content},#{runId},#{requestKey},#{createdBy},#{createdAt})
            """)
    int insertMessage(AgentMessageEntity entity);

    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE conversation_id=#{conversationId} AND id=#{id}")
    AgentMessageEntity findMessage(@Param("conversationId") String conversationId, @Param("id") String id);

    /** 发送幂等：同一会话内按 requestKey 查找已落的用户消息。 */
    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE conversation_id=#{conversationId} AND request_key=#{requestKey} AND role='USER'")
    AgentMessageEntity findUserMessageByRequestKey(@Param("conversationId") String conversationId, @Param("requestKey") String requestKey);

    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE conversation_id=#{conversationId} AND ordinal=#{ordinal}")
    AgentMessageEntity findMessageByOrdinal(@Param("conversationId") String conversationId, @Param("ordinal") int ordinal);

    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE conversation_id=#{conversationId} ORDER BY ordinal DESC LIMIT 1")
    AgentMessageEntity lastMessage(@Param("conversationId") String conversationId);

    @Select("SELECT COALESCE(MAX(ordinal),0)+1 FROM pm_agent_message WHERE conversation_id=#{conversationId}")
    int nextMessageOrdinal(@Param("conversationId") String conversationId);

    /** 消息倒序分页（beforeOrdinal 向前翻页），LEFT JOIN 运行供员工消息状态合成与回执卡片渲染。 */
    @Select("""
            SELECT m.id, m.conversation_id, m.agent_id, m.ordinal, m.role, m.content, m.run_id, m.request_key, m.created_by, m.created_at,
              r.status AS run_status, r.interaction AS run_interaction, r.task_id AS run_task_id, r.error_message AS run_error_message
            FROM pm_agent_message m LEFT JOIN pm_agent_run r ON r.id=m.run_id
            WHERE m.conversation_id=#{conversationId} AND (#{beforeOrdinal} IS NULL OR m.ordinal < #{beforeOrdinal})
            ORDER BY m.ordinal DESC LIMIT #{limit}
            """)
    List<MessageRow> listMessageRows(@Param("conversationId") String conversationId, @Param("beforeOrdinal") Integer beforeOrdinal, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM pm_agent_message WHERE conversation_id=#{conversationId}")
    long countMessages(@Param("conversationId") String conversationId);

    @Select("SELECT COUNT(*) FROM pm_agent_message WHERE agent_id=#{agentId}")
    long countMessagesByAgent(@Param("agentId") String agentId);

    /** 重发换新运行：原员工消息指向新的运行，消息本身不变。 */
    @Update("UPDATE pm_agent_message SET run_id=#{runId} WHERE id=#{id}")
    int updateMessageRun(@Param("id") String id, @Param("runId") String runId);

    @Delete("DELETE FROM pm_agent_message WHERE conversation_id=#{conversationId}")
    int deleteMessagesByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_message WHERE agent_id=#{agentId}")
    int deleteMessagesByAgent(@Param("agentId") String agentId);

    /** 员工维度进行中的对话轮次：同一员工同时只跑一个对话轮次（Design §3 幂等与并发）。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId} AND interaction='CHAT' AND status IN ('QUEUED','RUNNING','CANCELLING')")
    int countActiveChatRuns(@Param("agentId") String agentId);

    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE conversation_id=#{conversationId} AND interaction='CHAT' AND status IN ('QUEUED','RUNNING','CANCELLING')")
    int countActiveChatRunsByConversation(@Param("conversationId") String conversationId);

    /** 会话累计的对话轮次数（含终态），删除审计用。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE conversation_id=#{conversationId} AND interaction='CHAT'")
    long countChatRunsByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_event WHERE run_id IN (SELECT id FROM pm_agent_run WHERE conversation_id=#{conversationId})")
    int deleteEventsByConversation(@Param("conversationId") String conversationId);

    /** 删除会话时级联删除其对话轮次；任务轮次不受影响。 */
    @Delete("DELETE FROM pm_agent_run WHERE conversation_id=#{conversationId}")
    int deleteRunsByConversation(@Param("conversationId") String conversationId);

    @Insert("""
            INSERT INTO pm_agent_deliverable(id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by,created_at)
            VALUES (#{id},#{agentId},#{runId},#{messageId},#{filename},#{contentType},#{sizeBytes},#{sha256},#{description},#{content},#{createdBy},#{createdAt})
            """)
    int insertDeliverable(AgentDeliverableEntity entity);

    @Select("SELECT id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by,created_at FROM pm_agent_deliverable WHERE id=#{id}")
    AgentDeliverableEntity findDeliverable(String id);

    @Select("SELECT COUNT(*) FROM pm_agent_deliverable WHERE agent_id=#{agentId}")
    long countDeliverablesByAgent(@Param("agentId") String agentId);

    @Delete("DELETE FROM pm_agent_deliverable WHERE agent_id=#{agentId}")
    int deleteDeliverablesByAgent(@Param("agentId") String agentId);

    @Delete("DELETE FROM pm_agent_deliverable WHERE run_id IN (SELECT id FROM pm_agent_run WHERE conversation_id=#{conversationId}) OR message_id IN (SELECT id FROM pm_agent_message WHERE conversation_id=#{conversationId})")
    int deleteDeliverablesByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_deliverable WHERE run_id=#{runId}")
    int deleteDeliverablesByRun(@Param("runId") String runId);

    /** 会话列表行（active_turns/active_run_id 为进行中的对话轮次；last_user_content 用于回复中轮次的摘要兜底；version 供删除时回传）。 */
    record ConversationSummaryRow(String id, String agentId, String title, String createdBy,
                                   LocalDateTime createdAt, LocalDateTime updatedAt, long activeTurns,
                                   String activeRunId, String lastMessageRole, String lastMessageContent,
                                   String lastUserContent, long version) {
    }

    /** 消息行（run_* 为关联运行字段，员工消息状态按运行合成，interaction=TASK 时前端渲染回执卡片）。 */
    record MessageRow(String id, String conversationId, String agentId, int ordinal, String role,
                      String content, String runId, String requestKey, String createdBy,
                      LocalDateTime createdAt, String runStatus, String runInteraction,
                      String runTaskId, String runErrorMessage) {
    }

    // ---- REQ-5e0a9e11 T-04/T-05：对话执行接入 ----

    /** 会话最近的进行中对话轮次（SSE 未带 runId 时定位；同一会话同时至多一个进行中轮次）。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE conversation_id=#{conversationId} AND interaction='CHAT' "
            + "AND status IN ('QUEUED','RUNNING','CANCELLING') ORDER BY created_at,id LIMIT 1")
    AgentRunEntity findActiveChatRunByConversation(@Param("conversationId") String conversationId);

    /** 会话全部消息按时间正序（回放兜底组装提示词用）。 */
    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE conversation_id=#{conversationId} ORDER BY ordinal")
    List<AgentMessageEntity> listConversationMessages(@Param("conversationId") String conversationId);

    /** 员工消息内容回填（finishChat 事务内；对话轮次结束后由运行结果写入）。 */
    @Update("UPDATE pm_agent_message SET content=#{content} WHERE id=#{id}")
    int updateMessageContent(@Param("id") String id, @Param("content") String content);

    /**
     * 会话回填原生会话标识与通道（finishChat 事务内）：native_session_id 传 null 表示 API 通道清空绑定；
     * (agent_id, native_session_id) 唯一键冲突时由调用侧按“同值忽略”处理（另一会话已绑定同一原生会话）。
     */
    @Update("""
            UPDATE pm_agent_conversation SET native_session_id=#{nativeSessionId},cli_type=#{cliType},
              context_version=#{contextVersion},version=version+1,updated_at=#{now} WHERE id=#{id}
            """)
    int bindConversationSession(@Param("id") String id, @Param("nativeSessionId") String nativeSessionId,
                                @Param("cliType") String cliType, @Param("contextVersion") long contextVersion,
                                @Param("now") LocalDateTime now);

    /** 平台当前正在执行对话轮次的员工（MCP 记忆工具从运行上下文定位工位用）。 */
    @Select("SELECT DISTINCT agent_id FROM pm_agent_run WHERE interaction='CHAT' AND status='RUNNING'")
    List<String> listActiveChatRunAgentIds();

    /** 员工当前 RUNNING 的对话轮次（对话内 MCP 工具取运行上下文：run 计数、发起人与审计归属）。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE agent_id=#{agentId} AND interaction='CHAT' AND status='RUNNING' ORDER BY created_at,id")
    List<AgentRunEntity> listActiveChatRunsByAgent(@Param("agentId") String agentId);

    // ---- REQ-5e0a9e11 T-14：任务轮次回贴 ----

    /** 归属人（会话创建人）最近一条会话：职责执行回执消息的回贴目标。 */
    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM pm_agent_conversation WHERE agent_id=#{agentId} AND created_by=#{createdBy} "
            + "ORDER BY updated_at DESC,id DESC LIMIT 1")
    AgentConversationEntity findLatestConversationByCreator(@Param("agentId") String agentId, @Param("createdBy") String createdBy);

    /** 回贴幂等查重：该运行是否已有关联消息（run_id 已存在则跳过回贴）。 */
    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE run_id=#{runId} LIMIT 1")
    AgentMessageEntity findMessageByRun(@Param("runId") String runId);

    // ---- REQ-5e0a9e11 T-15：交付物通道 ----

    /** 单轮交付物计数（按 run_id，上限 10 个）。 */
    @Select("SELECT COUNT(*) FROM pm_agent_deliverable WHERE run_id=#{runId}")
    long countDeliverablesByRun(@Param("runId") String runId);

    /** finishChat 收尾时回填本轮交付物的消息关联（附件卡片经消息 DTO 展示）。 */
    @Update("UPDATE pm_agent_deliverable SET message_id=#{messageId} WHERE run_id=#{runId} AND message_id IS NULL")
    int updateDeliverablesMessageId(@Param("runId") String runId, @Param("messageId") String messageId);

    /** 消息附件视图（不取 content 大字段，置 NULL 保持记录构造映射完整）：按 run 列表一次取回。 */
    @Select("""
            <script>
            SELECT id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,NULL AS content,created_by,created_at
            FROM pm_agent_deliverable WHERE run_id IN
            <foreach collection="runIds" item="runId" open="(" separator="," close=")">#{runId}</foreach>
            ORDER BY created_at,id
            </script>
            """)
    List<AgentDeliverableEntity> listDeliverableViewsByRuns(@Param("runIds") List<String> runIds);
}
