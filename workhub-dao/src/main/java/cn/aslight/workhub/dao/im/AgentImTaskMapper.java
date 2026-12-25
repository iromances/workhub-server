package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImUnmappedSender;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 每一笔平台任务（REQ-f28567e3）。先插入再处理：platform_task_id 的唯一索引挡住重复的任务，插入冲突就跳过。
 * 状态流转都带前置状态条件，同一个任务只接单一次、只发起一轮、只收口一次。
 *
 * <p>列名是中性的 platform_*（V20261224_235900 改名）。实体属性还沿用 getImXxx/setImXxx 的名字，内部重命名单独一批做；
 * 与属性名对不上的列在查询里显式起别名，交给 MyBatis 的自动映射。
 */
@Mapper
public interface AgentImTaskMapper {

    String COLUMNS = "id, binding_id, platform_task_id AS imTaskId, platform_group_id AS imGroupId, "
            + "platform_group_name AS imGroupName, trigger_message_id, trigger_seq, trigger_text, "
            + "sender_type, sender_id, sender_display_name, sender_email, requester_username, conversation_id, run_id, model_used, "
            + "status, platform_accept_before AS imAcceptBefore, platform_deadline_at AS imDeadlineAt, accepted_at, completed_at, "
            + "failure_code, failure_message, report_attempts, created_at, updated_at";

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE id=#{id}")
    AgentImTaskEntity findById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE id=#{id} FOR UPDATE")
    AgentImTaskEntity lockById(@Param("id") Long id);

    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE platform_task_id=#{imTaskId}")
    AgentImTaskEntity findByImTaskId(@Param("imTaskId") String imTaskId);

    /** 轮次收口时按轮次找任务。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE run_id=#{runId}")
    AgentImTaskEntity findByRunId(@Param("runId") String runId);

    /** 插入同一个 platform_task_id 会因唯一索引失败，调用方据此跳过重复的任务。 */
    @Insert("""
            INSERT INTO pm_agent_integration_task(binding_id,platform_task_id,platform_group_id,platform_group_name,
              trigger_message_id,trigger_seq,trigger_text,sender_type,sender_id,sender_display_name,sender_email,
              requester_username,conversation_id,run_id,model_used,status,platform_accept_before,platform_deadline_at,
              accepted_at,completed_at,failure_code,failure_message,report_attempts,created_at,updated_at)
            VALUES (#{bindingId},#{imTaskId},#{imGroupId},#{imGroupName},#{triggerMessageId},#{triggerSeq},#{triggerText},
              #{senderType},#{senderId},#{senderDisplayName},#{senderEmail},#{requesterUsername},#{conversationId},#{runId},#{modelUsed},#{status},
              #{imAcceptBefore},#{imDeadlineAt},#{acceptedAt},#{completedAt},#{failureCode},#{failureMessage},#{reportAttempts},#{createdAt},#{updatedAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AgentImTaskEntity entity);

    /** 认出发起人后记下 WorkHub 账号；没对应上时传 null，任务留在「待对应」的汇总里。 */
    @Update("UPDATE pm_agent_integration_task SET requester_username=#{requesterUsername} WHERE id=#{id}")
    int bindRequester(@Param("id") Long id, @Param("requesterUsername") String requesterUsername);

    /** 接单成功：记下平台给的截止时间。只对刚收到的任务生效。 */
    @Update("UPDATE pm_agent_integration_task SET status='ACCEPTED',platform_deadline_at=#{deadlineAt},accepted_at=#{now},"
            + "updated_at=#{now} WHERE id=#{id} AND status='RECEIVED'")
    int markAccepted(@Param("id") Long id, @Param("deadlineAt") LocalDateTime deadlineAt, @Param("now") LocalDateTime now);

    /** 发起人没对应上或没权限：不运行，已向接入平台报失败。只对还没发起轮次的任务生效（先拒绝或先接单再拒绝都支持）；它没有运行过，不写 completed_at。 */
    @Update("UPDATE pm_agent_integration_task SET status='REJECTED',failure_code=#{failureCode},failure_message=#{failureMessage},updated_at=#{now} "
            + "WHERE id=#{id} AND status IN ('RECEIVED','ACCEPTED')")
    int markRejected(@Param("id") Long id, @Param("failureCode") String failureCode,
                     @Param("failureMessage") String failureMessage, @Param("now") LocalDateTime now);

    /**
     * 发起轮次时把新建的会话登记到任务上（T-06）：入队与执行中的准入据此核对任务号、会话与发起人。
     * 只对仍在途（已接单或已发起）且还没登记过会话的任务生效；改不到说明这个任务已经发起过或已不在途，不该再发起。
     */
    @Update("UPDATE pm_agent_integration_task SET conversation_id=#{conversationId},updated_at=#{now} "
            + "WHERE id=#{id} AND status IN ('ACCEPTED','QUEUED') AND conversation_id IS NULL")
    int bindConversation(@Param("id") Long id, @Param("conversationId") String conversationId, @Param("now") LocalDateTime now);

    /** 别的实例已经处理了这个任务。只对还没接单的本方记录生效。 */
    @Update("UPDATE pm_agent_integration_task SET status='DUPLICATE',updated_at=#{now} WHERE id=#{id} AND status='RECEIVED'")
    int markDuplicate(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 发起轮次：把任务从「已接单」改成「已发起」并写下会话与轮次。改不到（已发起过或状态变了）就不该再发起。 */
    @Update("UPDATE pm_agent_integration_task SET status='QUEUED',conversation_id=#{conversationId},run_id=#{runId},model_used=#{modelUsed},updated_at=#{now} "
            + "WHERE id=#{id} AND status='ACCEPTED'")
    int markQueued(@Param("id") Long id, @Param("conversationId") String conversationId, @Param("runId") String runId,
                   @Param("modelUsed") String modelUsed, @Param("now") LocalDateTime now);

    /** 轮次结束：status 取 COMPLETED、FAILED、EXPIRED。只对已发起的任务生效一次。 */
    @Update("UPDATE pm_agent_integration_task SET status=#{status},completed_at=#{completedAt},failure_code=#{failureCode},"
            + "failure_message=#{failureMessage},updated_at=#{now} WHERE id=#{id} AND status='QUEUED'")
    int finish(@Param("id") Long id, @Param("status") String status, @Param("completedAt") LocalDateTime completedAt,
               @Param("failureCode") String failureCode, @Param("failureMessage") String failureMessage,
               @Param("now") LocalDateTime now);

    /** 交回成功（任务已是终态，或在交回失败后重试成功）。 */
    @Update("UPDATE pm_agent_integration_task SET status='REPORTED',updated_at=#{now} "
            + "WHERE id=#{id} AND status IN ('COMPLETED','FAILED','EXPIRED','REPORT_FAILED')")
    int markReported(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 交回失败：留在「交回失败」等对账重试，重试次数加一。 */
    @Update("UPDATE pm_agent_integration_task SET status='REPORT_FAILED',report_attempts=report_attempts+1,updated_at=#{now} "
            + "WHERE id=#{id} AND status IN ('COMPLETED','FAILED','EXPIRED','REPORT_FAILED')")
    int markReportFailed(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 交回失败超过 24 小时，放弃重试（T-09）。只对「交回失败」生效一次，之后对账不再碰它。 */
    @Update("UPDATE pm_agent_integration_task SET status='REPORT_ABANDONED',updated_at=#{now} WHERE id=#{id} AND status='REPORT_FAILED'")
    int abandonReport(@Param("id") Long id, @Param("now") LocalDateTime now);

    /**
     * 没有发起轮次就直接收口（T-09）：/模型 指令、发起前就失败的任务。只对仍在「已接单」的任务生效一次；
     * 它没有运行过，run_id 留空。status 取 COMPLETED、FAILED、EXPIRED，之后照常交回。
     */
    @Update("""
            UPDATE pm_agent_integration_task SET status=#{status},model_used=#{modelUsed},completed_at=#{now},failure_code=#{failureCode},
              failure_message=#{failureMessage},updated_at=#{now} WHERE id=#{id} AND status='ACCEPTED'
            """)
    int closeWithoutRun(@Param("id") Long id, @Param("status") String status, @Param("modelUsed") String modelUsed,
                        @Param("failureCode") String failureCode, @Param("failureMessage") String failureMessage,
                        @Param("now") LocalDateTime now);

    // ---- 过期与放弃（T-08 连接器） ----

    /**
     * 过期：平台的接单窗口（生成后 5 分钟）已经过了，任务不再处理。只对还没发起轮次的记录生效一次；
     * 它没有运行过，completed_at 记的是判定过期的时间，收口时按 EXPIRED 交回。
     */
    @Update("UPDATE pm_agent_integration_task SET status='EXPIRED',completed_at=#{now},failure_code=#{failureCode},"
            + "failure_message=#{failureMessage},updated_at=#{now} WHERE id=#{id} AND status IN ('RECEIVED','ACCEPTED')")
    int expire(@Param("id") Long id, @Param("failureCode") String failureCode, @Param("failureMessage") String failureMessage,
               @Param("now") LocalDateTime now);

    /** 删除同步用：还在处理中的任务（已接单、已发起），要先向接入平台报失败再放弃。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE binding_id=#{bindingId} AND status IN ('ACCEPTED','QUEUED') ORDER BY id")
    List<AgentImTaskEntity> listInFlightByBinding(@Param("bindingId") Long bindingId);

    /**
     * 删除同步：这个绑定下所有还没有交回到接入平台的任务一律收口为失败，不再运行、不再交回。
     * 原本就是失败的（轮次跑失败了、还没交回）也换成这里给的失败码，这样「已经收口过」有迹可循：再调用一次是空操作，
     * 对账也不会再把它们当成待交回的。轮次自己的失败原因留在轮次记录里。
     */
    @Update("""
            UPDATE pm_agent_integration_task SET status='FAILED',completed_at=#{now},failure_code=#{failureCode},failure_message=#{failureMessage},updated_at=#{now}
            WHERE binding_id=#{bindingId} AND (status IN ('ACCEPTED','QUEUED','COMPLETED','EXPIRED','REPORT_FAILED')
              OR (status='FAILED' AND (failure_code IS NULL OR failure_code<>#{failureCode})))
            """)
    int abandonByBinding(@Param("bindingId") Long bindingId, @Param("failureCode") String failureCode,
                         @Param("failureMessage") String failureMessage, @Param("now") LocalDateTime now);

    // ---- 查询 ----

    /** 某个数字员工的平台任务，新的在前（数字员工设置页的最近任务）。 */
    @Select("""
            SELECT t.id, t.binding_id, t.platform_task_id AS imTaskId, t.platform_group_id AS imGroupId,
              t.platform_group_name AS imGroupName, t.trigger_message_id, t.trigger_seq, t.trigger_text,
              t.sender_type, t.sender_id, t.sender_display_name, t.sender_email, t.requester_username, t.conversation_id, t.run_id, t.model_used,
              t.status, t.platform_accept_before AS imAcceptBefore, t.platform_deadline_at AS imDeadlineAt, t.accepted_at, t.completed_at,
              t.failure_code, t.failure_message, t.report_attempts, t.created_at, t.updated_at
            FROM pm_agent_integration_task t JOIN pm_agent_integration_binding b ON b.id=t.binding_id
            WHERE b.agent_id=#{agentId} ORDER BY t.created_at DESC, t.id DESC LIMIT #{limit} OFFSET #{offset}
            """)
    List<AgentImTaskEntity> listByAgentId(@Param("agentId") String agentId, @Param("offset") int offset, @Param("limit") int limit);

    @Select("SELECT COUNT(*) FROM pm_agent_integration_task t JOIN pm_agent_integration_binding b ON b.id=t.binding_id WHERE b.agent_id=#{agentId}")
    long countByAgentId(@Param("agentId") String agentId);

    @Select("SELECT COUNT(*) FROM pm_agent_integration_task WHERE status=#{status}")
    long countByStatus(@Param("status") String status);

    /** 对账用：某个状态下最多取 limit 条。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE status=#{status} ORDER BY id LIMIT #{limit}")
    List<AgentImTaskEntity> listByStatus(@Param("status") String status, @Param("limit") int limit);

    /** 对账用：已收到、平台的接单窗口已经过了还没接单的任务（平台不再把它列在待接里，不会再被拉到）。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE status='RECEIVED' AND platform_accept_before<=#{before} ORDER BY id")
    List<AgentImTaskEntity> listReceivedPastAcceptWindow(@Param("before") LocalDateTime before);

    /** 对账用：接单后过了这个时间还没发起轮次的任务。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE status='ACCEPTED' AND accepted_at<=#{before} ORDER BY id")
    List<AgentImTaskEntity> listAcceptedBefore(@Param("before") LocalDateTime before);

    /** 对账用：已发起、轮次已经结束却还没收口的任务（轮次终态为 COMPLETED、FAILED、CANCELLED）。 */
    @Select("""
            SELECT t.id, t.binding_id, t.platform_task_id AS imTaskId, t.platform_group_id AS imGroupId,
              t.platform_group_name AS imGroupName, t.trigger_message_id, t.trigger_seq, t.trigger_text,
              t.sender_type, t.sender_id, t.sender_display_name, t.sender_email, t.requester_username, t.conversation_id, t.run_id, t.model_used,
              t.status, t.platform_accept_before AS imAcceptBefore, t.platform_deadline_at AS imDeadlineAt, t.accepted_at, t.completed_at,
              t.failure_code, t.failure_message, t.report_attempts, t.created_at, t.updated_at
            FROM pm_agent_integration_task t JOIN pm_agent_run r ON r.id=t.run_id
            WHERE t.status='QUEUED' AND r.status IN ('COMPLETED','FAILED','CANCELLED') ORDER BY t.id
            """)
    List<AgentImTaskEntity> listQueuedWithFinishedRuns();

    /** 对账用：已发起、轮次还没结束，而平台的完成截止不晚于 before（已经过了，或就在眼前）的任务（T-09 的截止处理）。 */
    @Select("""
            SELECT t.id, t.binding_id, t.platform_task_id AS imTaskId, t.platform_group_id AS imGroupId,
              t.platform_group_name AS imGroupName, t.trigger_message_id, t.trigger_seq, t.trigger_text,
              t.sender_type, t.sender_id, t.sender_display_name, t.sender_email, t.requester_username, t.conversation_id, t.run_id, t.model_used,
              t.status, t.platform_accept_before AS imAcceptBefore, t.platform_deadline_at AS imDeadlineAt, t.accepted_at, t.completed_at,
              t.failure_code, t.failure_message, t.report_attempts, t.created_at, t.updated_at
            FROM pm_agent_integration_task t JOIN pm_agent_run r ON r.id=t.run_id
            WHERE t.status='QUEUED' AND r.status NOT IN ('COMPLETED','FAILED','CANCELLED') AND t.platform_deadline_at<=#{before} ORDER BY t.id
            """)
    List<AgentImTaskEntity> listQueuedStillRunningBeforeDeadline(@Param("before") LocalDateTime before);

    /** 对账用：已发起，但轮次记录已经不在了（会话被删除）的任务；取不到答复，按失败收口。 */
    @Select("""
            SELECT t.id, t.binding_id, t.platform_task_id AS imTaskId, t.platform_group_id AS imGroupId,
              t.platform_group_name AS imGroupName, t.trigger_message_id, t.trigger_seq, t.trigger_text,
              t.sender_type, t.sender_id, t.sender_display_name, t.sender_email, t.requester_username, t.conversation_id, t.run_id, t.model_used,
              t.status, t.platform_accept_before AS imAcceptBefore, t.platform_deadline_at AS imDeadlineAt, t.accepted_at, t.completed_at,
              t.failure_code, t.failure_message, t.report_attempts, t.created_at, t.updated_at
            FROM pm_agent_integration_task t LEFT JOIN pm_agent_run r ON r.id=t.run_id
            WHERE t.status='QUEUED' AND r.id IS NULL ORDER BY t.id
            """)
    List<AgentImTaskEntity> listQueuedWithoutRun();

    /**
     * 对账用（T-09）：已收口但还没交回到接入平台的任务——没有发起轮次就收口的（/模型 指令、发起前就失败、对账判的过期），
     * 和收口后交回前中断的。平台接单窗口里没被接单而过期的、随平台 Agent 删除一并收口的，当时就不向平台交回，这里也不列。
     */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE status IN ('COMPLETED','FAILED','EXPIRED') "
            + "AND (failure_code IS NULL OR failure_code NOT IN ('ACCEPT_EXPIRED','AGENT_REMOVED')) ORDER BY id LIMIT #{limit}")
    List<AgentImTaskEntity> listFinishedUnreported(@Param("limit") int limit);

    /** 对账用（T-09）：停在「已接单」、平台的完成截止却已经过了的任务，不再发起。 */
    @Select("SELECT " + COLUMNS + " FROM pm_agent_integration_task WHERE status='ACCEPTED' AND platform_deadline_at<=#{before} ORDER BY id")
    List<AgentImTaskEntity> listAcceptedPastDeadline(@Param("before") LocalDateTime before);

    /**
     * Agent 接入管理页的「待对应」（REQ-f28567e3 T-04）：出现过、至今没解析出账号的发起人，按平台标识汇总，最近出现的在前。
     * 显示名和邮箱取这个标识在任务里用过的（按字典序最大的一个），调用方用它们当场再解析一次，能解析出的不算待对应。
     * 现在能不能解析出账号以调用方为准，所以这里不做排除。
     */
    @Select("""
            SELECT sender_id AS platformUserId,
                   MAX(sender_display_name) AS platformDisplayName,
                   MAX(sender_email) AS platformEmail,
                   MAX(created_at) AS lastSeenAt,
                   COUNT(*) AS taskCount
            FROM pm_agent_integration_task
            WHERE requester_username IS NULL AND sender_id IS NOT NULL
            GROUP BY sender_id
            ORDER BY lastSeenAt DESC, platformUserId ASC
            """)
    List<ImUnmappedSender> listUnmappedSenders();
}
