package cn.aslight.workhub.dao.ticket;

import cn.aslight.workhub.model.ticket.TicketRecheckEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 工单复查记录 Mapper（REQ-8537152e）。工单与触发点联合唯一，所以同一触发点只会有一条。 */
@Mapper
public interface TicketRecheckMapper {
    String COLUMNS = """
            id, ticket_id, trigger_status, run_id, agent_id, conversation_id, status, summary, failure_reason,
            started_at, finished_at, notified_at, created_at
            """;

    @Insert("""
            INSERT INTO ops_ticket_recheck(ticket_id, trigger_status, run_id, agent_id, conversation_id, status, summary,
                                           failure_reason, started_at, finished_at, notified_at, created_at)
            VALUES (#{ticketId}, #{triggerStatus}, #{runId}, #{agentId}, #{conversationId}, #{status}, #{summary},
                    #{failureReason}, #{startedAt}, #{finishedAt}, #{notifiedAt}, #{createdAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(TicketRecheckEntity entity);

    @Select("SELECT " + COLUMNS + " FROM ops_ticket_recheck WHERE id = #{id}")
    TicketRecheckEntity findById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM ops_ticket_recheck WHERE id = #{id} FOR UPDATE")
    TicketRecheckEntity lockById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM ops_ticket_recheck WHERE ticket_id = #{ticketId} AND trigger_status = #{triggerStatus}")
    TicketRecheckEntity find(@Param("ticketId") long ticketId, @Param("triggerStatus") String triggerStatus);

    /** 某张工单的全部复查，按创建先后。 */
    @Select("SELECT " + COLUMNS + " FROM ops_ticket_recheck WHERE ticket_id = #{ticketId} ORDER BY id")
    List<TicketRecheckEntity> listByTicket(@Param("ticketId") long ticketId);

    /** 这轮复查所绑定的轮次标识对应的记录。 */
    @Select("SELECT " + COLUMNS + " FROM ops_ticket_recheck WHERE run_id = #{runId} ORDER BY id DESC LIMIT 1")
    TicketRecheckEntity findByRunId(@Param("runId") String runId);

    /** 还没有结论的复查：排队中、进行中，以及起了但还没绑上轮次的。 */
    @Select("SELECT " + COLUMNS + " FROM ops_ticket_recheck WHERE status IN ('QUEUED', 'RUNNING') ORDER BY id")
    List<TicketRecheckEntity> listUnfinished();

    /** 绑上轮次：记下轮次、员工与会话，状态改为排队中；上一回没起来的失败记录一并清掉，起算时间从这一刻重新算。 */
    @Update("""
            UPDATE ops_ticket_recheck
               SET run_id = #{runId}, agent_id = #{agentId}, conversation_id = #{conversationId}, status = 'QUEUED',
                   failure_reason = NULL, finished_at = NULL, started_at = #{now}
             WHERE id = #{id}
            """)
    int bind(@Param("id") long id, @Param("runId") String runId, @Param("agentId") String agentId,
             @Param("conversationId") String conversationId, @Param("now") LocalDateTime now);

    @Update("UPDATE ops_ticket_recheck SET status = 'RUNNING' WHERE id = #{id} AND status = 'QUEUED'")
    int markRunning(@Param("id") long id);

    /** 写结论；finished_at 即这一轮的结束时间，判为已解决时就是复查通过时间。 */
    @Update("""
            UPDATE ops_ticket_recheck
               SET status = #{status}, summary = #{summary}, failure_reason = #{failureReason}, finished_at = #{finishedAt}
             WHERE id = #{id}
            """)
    int finish(@Param("id") long id, @Param("status") String status, @Param("summary") String summary,
               @Param("failureReason") String failureReason, @Param("finishedAt") LocalDateTime finishedAt);

    @Update("UPDATE ops_ticket_recheck SET notified_at = #{now} WHERE id = #{id}")
    int markNotified(@Param("id") long id, @Param("now") LocalDateTime now);
}
