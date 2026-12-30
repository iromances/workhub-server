package cn.aslight.workhub.dao.agent;

import cn.aslight.workhub.model.agent.*;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 数字员工的员工、定时、对话轮次、事件、会话与消息、交付物、审计（REQ-c051a911 起不再有任务）。
 * 所有状态变更使用版本或持有者条件；锁仅覆盖数据库事务，不跨外部调用。
 */
@Mapper
public interface AgentMapper extends AgentMemoryMapper {
    String AGENT_COLUMNS = "id, name, configuration_json, enabled, owner_name, agent_type, version, created_at, updated_at, "
            + "schedule_mode, cron_expression, zone_id, misfire_policy, schedule_enabled, next_run_at, "
            + "schedule_instruction, last_scheduled_at, schedule_version";
    String RUN_COLUMNS = "id, agent_id, trigger_key, requested_by, configuration_json, specification_json, provider_binding_json, "
            + "status, step_count, elapsed_millis, cancel_requested, owner_token, lease_until, external_handle, "
            + "result_text, error_message, version, created_at, updated_at, conversation_id, message_id, tool_token, ai_credential_json";
    String CONVERSATION_COLUMNS = "id, agent_id, title, native_session_id, cli_type, context_version, created_by, version, "
            + "created_at, updated_at, source, source_ref, model, reasoning_level";
    String MESSAGE_COLUMNS = "id, conversation_id, agent_id, ordinal, role, content, run_id, request_key, created_by, created_at";

    // ---- 员工 ----

    @Select("SELECT " + AGENT_COLUMNS + " FROM pm_agent_definition WHERE id=#{id}")
    AgentDefinitionEntity findAgent(String id);

    @Select("SELECT " + AGENT_COLUMNS + " FROM pm_agent_definition WHERE id=#{id} FOR UPDATE")
    AgentDefinitionEntity lockAgent(String id);

    /**
     * 员工清单的范围（REQ-d3447596）：owner 为空即管理员取全部；否则是自己名下的全部员工，加上启用的平台数字员工。
     * 列表与计数用同一个条件。
     */
    String VISIBLE_AGENTS = "((#{owner} IS NULL OR owner_name=#{owner}) OR (agent_type='" + AgentDefinitionEntity.PLATFORM + "' AND enabled=1))";

    @Select("SELECT " + AGENT_COLUMNS + " FROM pm_agent_definition WHERE " + VISIBLE_AGENTS + " ORDER BY created_at DESC,id LIMIT #{limit} OFFSET #{offset}")
    List<AgentDefinitionEntity> listAgents(@Param("owner") String owner, @Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM pm_agent_definition WHERE " + VISIBLE_AGENTS)
    long countAgents(@Param("owner") String owner);

    /** 新建员工即“手动、无定时”：定时字段与员工类型按实体显式写入，不依赖列默认值（列默认值只用于迁移存量）。 */
    @Insert("""
            INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,agent_type,version,created_at,updated_at,
              schedule_mode,cron_expression,zone_id,misfire_policy,schedule_enabled,schedule_version)
            VALUES (#{id},#{name},#{configurationJson},#{enabled},#{ownerName},#{agentType},#{version},#{createdAt},#{updatedAt},
              #{scheduleMode},#{cronExpression},#{zoneId},#{misfirePolicy},#{scheduleEnabled},#{scheduleVersion})
            """)
    int insertAgent(AgentDefinitionEntity entity);

    /** 配置保存：名称、类型、配置、启停与配置版本一起写入，定时字段不动。 */
    @Update("""
            UPDATE pm_agent_definition SET name=#{name},agent_type=#{agentType},configuration_json=#{configurationJson},enabled=#{enabled},
              version=version+1,updated_at=#{updatedAt}
            WHERE id=#{id} AND version=#{version}
            """)
    int updateAgent(AgentDefinitionEntity entity);

    @Update("UPDATE pm_agent_definition SET enabled=#{enabled},version=version+1,updated_at=#{now} WHERE id=#{id} AND version=#{version}")
    int setEnabled(@Param("id") String id, @Param("version") long version, @Param("enabled") boolean enabled, @Param("now") LocalDateTime now);

    @Delete("DELETE FROM pm_agent_definition WHERE id=#{id} AND version=#{version}")
    int deleteAgentById(@Param("id") String id, @Param("version") long version);

    // ---- 开放给接入平台（REQ-f28567e3） ----

    /** 是否开放给接入平台：开放的是公共数字员工，出现在所有人的可用员工清单里。员工不存在时返回 null。 */
    @Select("SELECT integration_shared FROM pm_agent_definition WHERE id=#{agentId}")
    Boolean findImShared(@Param("agentId") String agentId);

    /** 开放或关闭到接入平台。integration_shared 不在员工配置实体里，不参与配置保存的乐观锁，所以不递增 version。 */
    @Update("UPDATE pm_agent_definition SET integration_shared=#{shared},updated_at=#{now} WHERE id=#{id}")
    int updateImShared(@Param("id") String id, @Param("shared") boolean shared, @Param("now") LocalDateTime now);

    /** 已开放给接入平台且启用的公共数字员工编号，建立时间新的在前。 */
    @Select("SELECT id FROM pm_agent_definition WHERE integration_shared=1 AND enabled=1 ORDER BY created_at DESC,id")
    List<String> listSharedEnabledAgentIds();

    // ---- 员工定时 ----

    @Select("SELECT id FROM pm_agent_definition WHERE schedule_enabled=1 AND next_run_at<=#{now} AND enabled=1 ORDER BY next_run_at,id LIMIT 100")
    List<String> findDueScheduleAgentIds(LocalDateTime now);

    /** 写入定时：调度字段、指令与下次执行时间一起更新，以定时版本做乐观锁。 */
    @Update("""
            UPDATE pm_agent_definition SET schedule_mode=#{schedule.mode},cron_expression=#{schedule.cronExpression},
              zone_id=#{schedule.zoneId},misfire_policy=#{schedule.misfirePolicy},schedule_enabled=#{schedule.enabled},
              next_run_at=#{nextRunAt},schedule_instruction=#{instruction},
              schedule_version=schedule_version+1,updated_at=#{now}
            WHERE id=#{id} AND schedule_version=#{scheduleVersion}
            """)
    int updateSchedule(@Param("id") String id, @Param("scheduleVersion") long scheduleVersion,
                       @Param("schedule") AgentScheduleRequest schedule, @Param("instruction") String instruction,
                       @Param("nextRunAt") LocalDateTime nextRunAt, @Param("now") LocalDateTime now);

    /** 一次到期处理完：推进下次执行时间并记录本次基线。 */
    @Update("UPDATE pm_agent_definition SET next_run_at=#{next},last_scheduled_at=#{last},schedule_version=schedule_version+1,updated_at=#{now} "
            + "WHERE id=#{id} AND schedule_version=#{scheduleVersion}")
    int advanceSchedule(@Param("id") String id, @Param("scheduleVersion") long scheduleVersion,
                        @Param("next") LocalDateTime next, @Param("last") LocalDateTime last, @Param("now") LocalDateTime now);

    /** 定时轮次发起失败时退回“上次执行时间”：没有真正执行的到期点不算执行过，下次成功发起仍以上次实际执行为基线。
     * 以推进后的定时版本为条件，期间又处理过到期点时不回写。 */
    @Update("UPDATE pm_agent_definition SET last_scheduled_at=#{previous},updated_at=#{now} WHERE id=#{id} AND schedule_version=#{scheduleVersion}")
    int restoreScheduleBaseline(@Param("id") String id, @Param("scheduleVersion") long scheduleVersion,
                                @Param("previous") LocalDateTime previous, @Param("now") LocalDateTime now);

    @Select("SELECT COUNT(*) FROM pm_agent_definition WHERE id=#{agentId} AND schedule_enabled=1")
    int countEnabledSchedulesByAgent(@Param("agentId") String agentId);

    // ---- 普通会话补充，在会话、轮次锁内分配序号 ----
    String INPUT_COLUMNS = "id,run_id,ordinal,sender,content,status,created_at";

    @Select("SELECT " + INPUT_COLUMNS + " FROM pm_agent_chat_input WHERE conversation_id=#{chat} AND request_key=#{key}")
    cn.aslight.workhub.model.agent.AgentChatFeedback.Input chatInput(@Param("chat") String chat, @Param("key") String key);

    @Select("SELECT " + INPUT_COLUMNS + " FROM pm_agent_chat_input WHERE run_id=#{id} ORDER BY ordinal")
    List<cn.aslight.workhub.model.agent.AgentChatFeedback.Input> chatInputs(String id);

    @Select("""
            <script>
            SELECT id, run_id, ordinal, sender, content, status, created_at FROM pm_agent_chat_input
            WHERE run_id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY run_id, ordinal
            </script>
            """)
    List<AgentChatFeedback.Input> inputsForRuns(@Param("ids") List<String> ids);

    @Select("""
            <script>
            SELECT id,run_id,event_key,ordinal,kind,payload_json,actor,created_at FROM pm_agent_event
            WHERE event_key IN ('chat:blocked','chat:partial') AND run_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<AgentEventEntity> chatOutcomes(@Param("ids") List<String> ids);

    // 输入只追加、状态只前进。跨实例轮询只读计数，不在每个心跳反复拉取整轮正文。
    @Select("""
            SELECT COALESCE(SUM(CASE status WHEN 'RECEIVED' THEN 1 WHEN 'SENDING' THEN 2 WHEN 'ACCEPTED' THEN 3 ELSE 4 END),0)
                + (SELECT COUNT(*) FROM pm_agent_event WHERE run_id=#{id} AND event_key IN ('chat:blocked','chat:partial'))
            FROM pm_agent_chat_input WHERE run_id=#{id}
            """)
    long feedbackRevision(String id);

    @Select("SELECT COUNT(*) FROM pm_agent_chat_input WHERE run_id=#{id} AND status IN ('SENDING','ACCEPTED')")
    int sendingChatInputs(String id);

    @Select("SELECT COUNT(*) FROM pm_agent_chat_input WHERE run_id=#{id} AND status='RECEIVED'")
    int pendingChatInputs(String id);

    @Insert("""
            INSERT INTO pm_agent_chat_input(id,conversation_id,run_id,request_key,ordinal,sender,content,status,created_at)
            VALUES (#{input.id},#{chat},#{input.runId},#{key},#{input.ordinal},#{input.sender},#{input.content},#{input.status},#{input.createdAt})
            """)
    int insertChatInput(@Param("chat") String chat, @Param("key") String key,
                        @Param("input") cn.aslight.workhub.model.agent.AgentChatFeedback.Input input);

    @Update("UPDATE pm_agent_chat_input SET status=#{next} WHERE run_id=#{run} AND id=#{id} AND status=#{prior}")
    int transitionInput(@Param("run") String run, @Param("id") String id, @Param("prior") String prior, @Param("next") String next);

    @Delete("DELETE FROM pm_agent_chat_input WHERE conversation_id=#{id}")
    int deleteChatInputs(String id);

    @Update("UPDATE pm_agent_run SET status='FAILED',error_message=#{notice},version=version+1 WHERE id=#{id} AND status='QUEUED'")
    int rejectQueued(@Param("id") String id, @Param("notice") String notice);

    // ---- 对话轮次 ----

    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE id=#{id}")
    AgentRunEntity findRun(String id);

    /** REQ-d3447596：写入本轮实际使用的密钥来源快照（来源、掩码与版本，不含密钥）。执行开始时写一次。 */
    @Update("UPDATE pm_agent_run SET ai_credential_json=#{credential} WHERE id=#{id}")
    int updateAiCredential(@Param("id") String id, @Param("credential") String credential);

    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE id=#{id} FOR UPDATE")
    AgentRunEntity lockRun(String id);

    /** 入队幂等：同一员工的同一触发键只产生一轮。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE agent_id=#{agentId} AND trigger_key=#{key}")
    AgentRunEntity findRunByKey(@Param("agentId") String agentId, @Param("key") String key);

    /** 员工全部轮次，按开始时间倒序。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE agent_id=#{agentId} ORDER BY created_at DESC,id LIMIT #{limit} OFFSET #{offset}")
    List<AgentRunEntity> listRunsByAgent(@Param("agentId") String agentId, @Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId}")
    long countRunsByAgent(@Param("agentId") String agentId);

    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId} AND status IN ('QUEUED','RUNNING','WAITING_RESOURCE','CANCELLING')")
    int countPendingRuns(String agentId);

    @Insert("""
            INSERT INTO pm_agent_run(id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,
              status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,conversation_id,message_id,tool_token)
            VALUES (#{id},#{agentId},#{triggerKey},#{requestedBy},#{configurationJson},#{specificationJson},#{providerBindingJson},
              #{status},#{stepCount},#{elapsedMillis},#{cancelRequested},#{version},#{createdAt},#{updatedAt},#{conversationId},#{messageId},#{toolToken})
            """)
    int insertRun(AgentRunEntity entity);

    @Update("""
            UPDATE pm_agent_run SET cancel_requested=1,
              status=CASE WHEN owner_token IS NOT NULL OR external_handle IS NOT NULL THEN 'CANCELLING' ELSE 'CANCELLED' END,
              version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND status NOT IN ('COMPLETED','FAILED','CANCELLED')
            """)
    int requestCancel(@Param("id") String id, @Param("version") long version, @Param("now") LocalDateTime now);

    /** 员工名下未到终态的轮次（停用员工时级联请求取消）。 */
    @Select("SELECT id FROM pm_agent_run WHERE agent_id=#{agentId} AND status NOT IN ('COMPLETED','FAILED','CANCELLED') ORDER BY id")
    List<String> findActiveRunIds(String agentId);

    /** 删除员工的前置校验：仍有未结束的轮次（排队、执行中或待确认）时不能删除。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId} AND status NOT IN ('COMPLETED','FAILED','CANCELLED','WAITING_INPUT')")
    int countUnfinishedRunsByAgent(@Param("agentId") String agentId);

    @Select("SELECT id FROM pm_agent_dispatch_lock WHERE id='DISPATCH' FOR UPDATE")
    String lockDispatcher();

    /**
     * 待领取的轮次。同一员工最多同时执行 concurrency 个轮次，超出的排队（REQ-d3447596）。有三处仍然串行，
     * 因为并行会出错或改变语义：同一会话（续聊目录与消息顺序）、涉及系统任务的记忆轮次（普通会话使用独立快照）、定时任务（每次的时间窗从上一次执行时间算起，重叠会重复检查同一段数据）。
     * 按 created_at、消息序号（同会话固定时钟/同微秒下保序）、id 排序。
     */
    @Select("""
            SELECT r.id FROM pm_agent_run r
            LEFT JOIN pm_agent_message m ON m.id=r.message_id
            LEFT JOIN pm_agent_conversation c ON c.id=r.conversation_id
            WHERE r.status='QUEUED' AND r.owner_token IS NULL AND r.external_handle IS NULL AND r.cancel_requested=0
              AND EXISTS (SELECT 1 FROM pm_agent_definition a WHERE a.id=r.agent_id AND a.enabled=1)
              AND (SELECT COUNT(*) FROM pm_agent_run active
                   WHERE active.agent_id=r.agent_id AND active.status IN ('RUNNING','CANCELLING')) < #{concurrency}
              AND NOT EXISTS (
                SELECT 1 FROM pm_agent_run active
                LEFT JOIN pm_agent_conversation ca ON ca.id=active.conversation_id
                WHERE active.agent_id=r.agent_id AND active.status IN ('RUNNING','CANCELLING')
                  AND (active.conversation_id=r.conversation_id
                       OR (c.source='SCHEDULE' AND ca.source='SCHEDULE')
                       OR ((COALESCE(c.source,'')!='USER' OR COALESCE(ca.source,'')!='USER')
                           AND EXISTS (SELECT 1 FROM pm_agent_memory_context am
                                   WHERE am.run_id=active.id AND am.memory_mode IN ('PRIVATE','SCOPED'))
                           AND EXISTS (SELECT 1 FROM pm_agent_memory_context rm
                                       WHERE rm.run_id=r.id AND rm.memory_mode IN ('PRIVATE','SCOPED')))))
            ORDER BY r.created_at, COALESCE(m.ordinal, 0), r.id LIMIT 100
            """)
    List<String> findQueuedRunIds(@Param("concurrency") int concurrency);

    /** 领取：写入租约持有者与本轮工具令牌。 */
    @Update("""
            UPDATE pm_agent_run SET status='RUNNING',owner_token=#{owner},tool_token=#{toolToken},lease_until=#{lease},version=version+1,updated_at=#{now}
            WHERE id=#{id} AND status='QUEUED' AND owner_token IS NULL AND external_handle IS NULL AND cancel_requested=0
            """)
    int claimRun(@Param("id") String id, @Param("owner") String owner, @Param("toolToken") String toolToken,
                 @Param("lease") LocalDateTime lease, @Param("now") LocalDateTime now);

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

    /** 收尾：释放租约，外部句柄须已清空，工具令牌随轮次结束失效；累计耗时只增不减。 */
    @Update("""
            UPDATE pm_agent_run SET status=#{status},result_text=#{result},error_message=#{error},owner_token=NULL,
              lease_until=NULL,tool_token=NULL,elapsed_millis=GREATEST(elapsed_millis,#{elapsed}),version=version+1,updated_at=#{now}
            WHERE id=#{id} AND owner_token=#{owner} AND external_handle IS NULL AND lease_until>#{now}
            """)
    int finishRun(@Param("id") String id, @Param("owner") String owner, @Param("status") String status,
                  @Param("result") String result, @Param("error") String error, @Param("elapsed") long elapsed,
                  @Param("now") LocalDateTime now);

    @Select("SELECT id FROM pm_agent_run WHERE owner_token IS NOT NULL AND lease_until<=#{now} AND status IN ('RUNNING','CANCELLING','WAITING_RESOURCE') ORDER BY updated_at,id LIMIT 100")
    List<String> findExpiredRunIds(LocalDateTime now);

    /**
     * 租约过期后的处理：回到排队或收尾时清空持有者、租约、令牌与句柄；保持待确认时保留它们（由参数原样传回）。
     * 不校验租约有效期（租约已过期），以版本做乐观锁。
     */
    @Update("""
            UPDATE pm_agent_run SET status=#{status},owner_token=#{owner},lease_until=#{lease},tool_token=#{toolToken},external_handle=#{handle},error_message=#{error},
              elapsed_millis=GREATEST(elapsed_millis,#{elapsed}),version=version+1,updated_at=#{now} WHERE id=#{id} AND version=#{version}
            """)
    int recoverRun(@Param("id") String id, @Param("version") long version, @Param("status") String status,
                   @Param("owner") String owner, @Param("lease") LocalDateTime lease, @Param("toolToken") String toolToken,
                   @Param("handle") String handle, @Param("error") String error, @Param("elapsed") long elapsed,
                   @Param("now") LocalDateTime now);

    @Delete("DELETE FROM pm_agent_run WHERE agent_id=#{agentId}")
    int deleteRunsByAgent(@Param("agentId") String agentId);

    // ---- 事件与审计 ----

    @Select("SELECT id,run_id,event_key,ordinal,kind,payload_json,actor,created_at FROM pm_agent_event WHERE run_id=#{runId} AND kind!='CHAT_STEP' ORDER BY ordinal LIMIT 5000")
    List<AgentEventEntity> listEvents(String runId);

    // 过程游标使用本轮 ordinal，跳过内部事件。历史核验的 5000 条配额与此处隔离。
    @Select("""
            SELECT id,run_id,event_key,ordinal,kind,payload_json,actor,created_at FROM pm_agent_event
            WHERE run_id=#{runId} AND kind='CHAT_STEP' AND ordinal>#{after} AND ordinal<=#{through}
            ORDER BY ordinal LIMIT #{limit}
            """)
    List<AgentEventEntity> listProcessSteps(@Param("runId") String runId, @Param("after") long after,
                                           @Param("through") long through, @Param("limit") int limit);

    @Select("SELECT COALESCE(MAX(ordinal),0) FROM pm_agent_event WHERE run_id=#{runId} AND kind='CHAT_STEP'")
    long processThrough(String runId);

    @Select("SELECT COUNT(DISTINCT SUBSTRING(event_key,6,33)) FROM pm_agent_event WHERE run_id=#{runId} AND kind='CHAT_STEP'")
    int processCount(String runId);

    /** proc: 后是 33 位步骤标识。终态可以单独到达，故按标识计数，不解析消息列表的全部 JSON。 */
    @Select("""
            <script>
            SELECT r.id AS run_id,
             COUNT(DISTINCT CASE WHEN e.event_key LIKE 'proc:t%' THEN SUBSTRING(e.event_key,6,33) END)
               - SUM(CASE WHEN e.event_key LIKE 'proc:t%:denied' THEN 1 ELSE 0 END) AS tool_count,
             SUM(CASE WHEN e.event_key LIKE 'proc:s%' THEN 1 ELSE 0 END) AS summary_count,
             CASE WHEN MAX(CASE WHEN e.event_key LIKE 'proc:%:issue' OR e.event_key LIKE 'proc:%:denied' THEN 1 ELSE 0 END)=1
                  OR (r.status NOT IN ('QUEUED','RUNNING','CANCELLING')
                    AND COUNT(DISTINCT CASE WHEN e.event_key LIKE 'proc:t%' THEN SUBSTRING(e.event_key,6,33) END)
                      > SUM(CASE WHEN e.event_key LIKE 'proc:t%:ok' THEN 1 ELSE 0 END))
                  THEN 1 ELSE 0 END AS has_issues,
             MAX(CASE WHEN e.event_key='proc:incomplete' THEN 1 ELSE 0 END) AS incomplete,
             COALESCE(r.elapsed_millis,0) AS elapsed_millis,
             MAX(CASE WHEN e.kind='BUSINESS_MONITOR_RESULT' THEN 1 ELSE 0 END) AS has_monitor
            FROM pm_agent_event e JOIN pm_agent_run r ON r.id=e.run_id
            WHERE e.kind IN ('CHAT_STEP','BUSINESS_MONITOR_RESULT') AND e.run_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY r.id,r.status,r.elapsed_millis
            HAVING MAX(CASE WHEN e.kind='CHAT_STEP' THEN 1 ELSE 0 END)=1
            </script>
            """)
    List<cn.aslight.workhub.model.agent.AgentChatProcess.Summary> processSummaries(@Param("ids") List<String> ids);

    /** 批量取多轮的思维链持久化事件（REQ-a94537c5，免迁移）：会话详情分页一次回填。 */
    @Select("""
            <script>
            SELECT id,run_id,event_key,ordinal,kind,payload_json,actor,created_at
            FROM pm_agent_event WHERE kind='CHAT_THINKING' AND run_id IN
            <foreach collection="runIds" item="runId" open="(" separator="," close=")">#{runId}</foreach>
            ORDER BY ordinal
            </script>
            """)
    List<AgentEventEntity> listThinkingEventsByRuns(@Param("runIds") List<String> runIds);

    @Select("SELECT id,run_id,event_key,ordinal,kind,payload_json,actor,created_at FROM pm_agent_event WHERE run_id=#{runId} AND event_key=#{key}")
    AgentEventEntity findEventByKey(@Param("runId") String runId, @Param("key") String key);

    @Select("SELECT COALESCE(MAX(ordinal),0)+1 FROM pm_agent_event WHERE run_id=#{runId}")
    long nextEventOrdinal(String runId);

    /** 加锁读：取最新已提交的最大序号，不受所在事务快照的影响；用于撞上 uk_agent_event_order 之后重取。 */
    @Select("""
            SELECT COALESCE((SELECT ordinal FROM pm_agent_event WHERE run_id=#{runId}
                             ORDER BY ordinal DESC LIMIT 1 FOR UPDATE), 0) + 1
            """)
    long nextEventOrdinalForUpdate(String runId);

    @Insert("""
            INSERT INTO pm_agent_event(id,run_id,event_key,ordinal,kind,payload_json,actor,created_at)
            VALUES (#{id},#{runId},#{eventKey},#{ordinal},#{kind},#{payloadJson},#{actor},#{createdAt})
            """)
    int insertEvent(AgentEventEntity event);

    @Insert("""
            INSERT INTO pm_agent_audit(id,object_type,object_id,action,actor,payload_json,created_at)
            VALUES (#{id},#{type},#{objectId},#{action},#{actor},#{payload},#{now})
            """)
    int insertAudit(@Param("id") String id, @Param("type") String type, @Param("objectId") String objectId,
                    @Param("action") String action, @Param("actor") String actor, @Param("payload") String payload,
                    @Param("now") LocalDateTime now);

    // ---- 会话、消息、交付物 ----

    @Insert("""
            INSERT INTO pm_agent_conversation(id,agent_id,title,native_session_id,cli_type,context_version,created_by,version,created_at,updated_at,source,source_ref,model,reasoning_level)
            VALUES (#{id},#{agentId},#{title},#{nativeSessionId},#{cliType},#{contextVersion},#{createdBy},#{version},#{createdAt},#{updatedAt},#{source},#{sourceRef},#{model},#{reasoningLevel})
            """)
    int insertConversation(AgentConversationEntity entity);

    /** 会话级模型与推理档位覆盖（REQ-a94537c5）：仅写覆盖值与活动时间，不递增删除用 version。 */
    @Update("UPDATE pm_agent_conversation SET model=#{model},reasoning_level=#{reasoningLevel},updated_at=#{now} WHERE id=#{id}")
    int updateConversationModel(@Param("id") String id, @Param("model") String model,
                                @Param("reasoningLevel") String reasoningLevel, @Param("now") LocalDateTime now);

    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM pm_agent_conversation WHERE id=#{id}")
    AgentConversationEntity findConversation(String id);

    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM pm_agent_conversation WHERE id=#{id} FOR UPDATE")
    AgentConversationEntity lockConversation(String id);

    /** 系统来源的会话按来源与关联对象查找（需求开发重试时复用同一会话）。 */
    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM pm_agent_conversation WHERE agent_id=#{agentId} AND source=#{source} AND source_ref=#{sourceRef} ORDER BY created_at DESC LIMIT 1")
    AgentConversationEntity findConversationBySource(@Param("agentId") String agentId, @Param("source") String source, @Param("sourceRef") String sourceRef);

    /** 某来源下关联对象以 prefix 开头的最近一个会话（REQ-8537152e 的值班会话按班次换新，关联对象前缀相同）。 */
    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM pm_agent_conversation WHERE agent_id=#{agentId} AND source=#{source} AND source_ref LIKE CONCAT(#{prefix}, '%') ORDER BY created_at DESC LIMIT 1")
    AgentConversationEntity findLatestConversationBySourcePrefix(@Param("agentId") String agentId, @Param("source") String source, @Param("prefix") String prefix);

    /** 会话列表行：含进行中的轮次（数量与运行 ID）与最近一条消息，供列表摘要合成。 */
    @Select("""
            SELECT c.id, c.agent_id, c.title, c.created_by, c.created_at, c.updated_at, c.source,
              (SELECT COUNT(*) FROM pm_agent_run r WHERE r.conversation_id=c.id
                 AND r.status IN ('QUEUED','RUNNING','CANCELLING')) AS active_turns,
              (SELECT r2.id FROM pm_agent_run r2 LEFT JOIN pm_agent_message m2 ON m2.id=r2.message_id
                 WHERE r2.conversation_id=c.id AND r2.status IN ('QUEUED','RUNNING','CANCELLING')
                 ORDER BY CASE WHEN r2.status IN ('RUNNING','CANCELLING') THEN 0 ELSE 1 END, r2.created_at, COALESCE(m2.ordinal, 0), r2.id LIMIT 1) AS active_run_id,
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

    /** 会话回填原生会话标识与通道（finishChat 事务内）：native_session_id 传 null 表示 API 通道清空绑定。 */
    @Update("""
            UPDATE pm_agent_conversation SET native_session_id=#{nativeSessionId},cli_type=#{cliType},
              context_version=#{contextVersion},version=version+1,updated_at=#{now} WHERE id=#{id}
            """)
    int bindConversationSession(@Param("id") String id, @Param("nativeSessionId") String nativeSessionId,
                                @Param("cliType") String cliType, @Param("contextVersion") long contextVersion,
                                @Param("now") LocalDateTime now);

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

    /** 消息倒序分页（beforeOrdinal 向前翻页），LEFT JOIN 轮次供员工消息状态合成与报告卡片渲染。 */
    @Select("""
            SELECT m.id, m.conversation_id, m.agent_id, m.ordinal, m.role, m.content, m.run_id, m.request_key, m.created_by, m.created_at,
              r.status AS run_status, r.error_message AS run_error_message,
              (SELECT COUNT(*) FROM pm_agent_report rp WHERE rp.run_id=m.run_id) AS run_report_available,
              CASE WHEN r.agent_id=m.agent_id AND r.conversation_id=m.conversation_id AND r.message_id=m.id
                AND m.role='ASSISTANT' THEN r.specification_json END AS process_specification
            FROM pm_agent_message m LEFT JOIN pm_agent_run r ON r.id=m.run_id
            WHERE m.conversation_id=#{conversationId} AND (#{beforeOrdinal} IS NULL OR m.ordinal < #{beforeOrdinal})
            ORDER BY m.ordinal DESC LIMIT #{limit}
            """)
    List<MessageRow> listMessageRows(@Param("conversationId") String conversationId, @Param("beforeOrdinal") Integer beforeOrdinal, @Param("limit") int limit);

    /** 会话全部消息按时间正序（回放兜底组装提示词用）。 */
    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE conversation_id=#{conversationId} ORDER BY ordinal")
    List<AgentMessageEntity> listConversationMessages(@Param("conversationId") String conversationId);

    @Select("SELECT COUNT(*) FROM pm_agent_message WHERE conversation_id=#{conversationId}")
    long countMessages(@Param("conversationId") String conversationId);

    @Select("SELECT COUNT(*) FROM pm_agent_message WHERE agent_id=#{agentId}")
    long countMessagesByAgent(@Param("agentId") String agentId);

    /** 重发换新轮次：原员工消息指向新的轮次，消息本身不变。 */
    @Update("UPDATE pm_agent_message SET run_id=#{runId} WHERE id=#{id}")
    int updateMessageRun(@Param("id") String id, @Param("runId") String runId);

    /** 员工消息内容回填（finishChat 事务内；轮次结束后由回复写入）。 */
    @Update("UPDATE pm_agent_message SET content=#{content} WHERE id=#{id}")
    int updateMessageContent(@Param("id") String id, @Param("content") String content);

    @Delete("DELETE FROM pm_agent_message WHERE conversation_id=#{conversationId}")
    int deleteMessagesByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_message WHERE agent_id=#{agentId}")
    int deleteMessagesByAgent(@Param("agentId") String agentId);

    /** 员工维度进行中的轮次（排队、执行中、停止中）。用作「员工是否空闲」的判断：记忆迁移、初始化等要求没有进行中的轮次。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE agent_id=#{agentId} AND status IN ('QUEUED','RUNNING','CANCELLING')")
    int countActiveRuns(@Param("agentId") String agentId);

    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE conversation_id=#{conversationId} AND status IN ('QUEUED','RUNNING','CANCELLING')")
    int countActiveRunsByConversation(@Param("conversationId") String conversationId);

    /** 会话累计的轮次数（含终态），删除审计用。 */
    @Select("SELECT COUNT(*) FROM pm_agent_run WHERE conversation_id=#{conversationId}")
    long countRunsByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_event WHERE run_id IN (SELECT id FROM pm_agent_run WHERE conversation_id=#{conversationId})")
    int deleteEventsByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_run WHERE conversation_id=#{conversationId}")
    int deleteRunsByConversation(@Param("conversationId") String conversationId);

    @Delete("DELETE FROM pm_agent_event WHERE run_id IN (SELECT id FROM pm_agent_run WHERE agent_id=#{agentId})")
    int deleteEventsByAgent(@Param("agentId") String agentId);

    /** 会话或会话最近一轮的消息（定位系统来源会话的首条使用者消息）。 */
    @Select("SELECT " + MESSAGE_COLUMNS + " FROM pm_agent_message WHERE conversation_id=#{conversationId} ORDER BY ordinal ASC LIMIT 1")
    AgentMessageEntity firstMessage(@Param("conversationId") String conversationId);

    /** 会话最近一轮（提测 AI 开发按会话最新轮次回写进度）。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE conversation_id=#{conversationId} ORDER BY created_at DESC,id DESC LIMIT 1")
    AgentRunEntity latestRunOfConversation(@Param("conversationId") String conversationId);

    // ---- 对话内工具定位 ----

    /** 按本轮工具令牌找进行中的轮次（REQ-c051a911：CLI 进程带着令牌调用平台 MCP）。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE tool_token=#{token} AND status IN ('RUNNING','CANCELLING')")
    AgentRunEntity findActiveRunByToolToken(@Param("token") String token);

    /** 平台当前正在执行轮次的员工（令牌缺失时的回落定位）。 */
    @Select("SELECT DISTINCT agent_id FROM pm_agent_run WHERE status='RUNNING'")
    List<String> listActiveRunAgentIds();

    /** 员工当前 RUNNING 的轮次（回落定位：对话内工具取运行上下文）。 */
    @Select("SELECT " + RUN_COLUMNS + " FROM pm_agent_run WHERE agent_id=#{agentId} AND status='RUNNING' ORDER BY created_at,id")
    List<AgentRunEntity> listActiveRunsByAgent(@Param("agentId") String agentId);

    /** 会话最近的进行中轮次（SSE 未带 runId 时定位）：优先执行中，其次最早排队。 */
    @Select("""
            SELECT r.id, r.agent_id, r.trigger_key, r.requested_by, r.configuration_json, r.specification_json, r.provider_binding_json,
              r.status, r.step_count, r.elapsed_millis, r.cancel_requested, r.owner_token, r.lease_until, r.external_handle,
              r.result_text, r.error_message, r.version, r.created_at, r.updated_at, r.conversation_id, r.message_id, r.tool_token
            FROM pm_agent_run r LEFT JOIN pm_agent_message m ON m.id=r.message_id
            WHERE r.conversation_id=#{conversationId} AND r.status IN ('QUEUED','RUNNING','CANCELLING')
            ORDER BY CASE WHEN r.status IN ('RUNNING','CANCELLING') THEN 0 ELSE 1 END, r.created_at, COALESCE(m.ordinal, 0), r.id LIMIT 1
            """)
    AgentRunEntity findActiveRunByConversation(@Param("conversationId") String conversationId);

    // ---- 交付物 ----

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

    /** 单轮交付物计数（按 run_id，上限 10 个）。 */
    @Select("SELECT COUNT(*) FROM pm_agent_deliverable WHERE run_id=#{runId}")
    long countDeliverablesByRun(@Param("runId") String runId);

    /** finishChat 收尾时回填本轮交付物的消息关联（附件卡片经消息 DTO 展示）。 */
    @Update("UPDATE pm_agent_deliverable SET message_id=#{messageId} WHERE run_id=#{runId} AND message_id IS NULL")
    int updateDeliverablesMessageId(@Param("runId") String runId, @Param("messageId") String messageId);

    /** 消息附件视图（不取 content 大字段，置 NULL 保持记录构造映射完整）：按轮次列表一次取回。 */
    @Select("""
            <script>
            SELECT id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,NULL AS content,created_by,created_at
            FROM pm_agent_deliverable WHERE run_id IN
            <foreach collection="runIds" item="runId" open="(" separator="," close=")">#{runId}</foreach>
            ORDER BY created_at,id
            </script>
            """)
    List<AgentDeliverableEntity> listDeliverableViewsByRuns(@Param("runIds") List<String> runIds);

    /** 会话列表行（active_turns/active_run_id 为进行中的轮次；last_user_content 用于回复中轮次的摘要兜底；version 供删除时回传）。 */
    record ConversationSummaryRow(String id, String agentId, String title, String createdBy,
                                   LocalDateTime createdAt, LocalDateTime updatedAt, String source, long activeTurns,
                                   String activeRunId, String lastMessageRole, String lastMessageContent,
                                   String lastUserContent, long version) {
    }

    /** 消息行（run_* 为关联轮次字段，员工消息状态按轮次合成；run_report_available>0 表示本轮有正式报告）。 */
    record MessageRow(String id, String conversationId, String agentId, int ordinal, String role,
                      String content, String runId, String requestKey, String createdBy,
                      LocalDateTime createdAt, String runStatus, String runErrorMessage, long runReportAvailable,
                      String processSpecification) {
    }
}
