package cn.aslight.workhub.dao.ticket;

import cn.aslight.workhub.model.ticket.IterationTicketLogEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 迭代工单流转日志 Mapper（REQ-2c66af44）。 */
@Mapper
public interface IterationTicketLogMapper {

    @Insert("""
            INSERT INTO pm_iteration_ticket_log(ticket_id, action_type, from_status, to_status, operator_user_name, note, created_at)
            VALUES (#{ticketId}, #{actionType}, #{fromStatus}, #{toStatus}, #{operatorUserName}, #{note}, #{createdAt})
            """)
    int insert(IterationTicketLogEntity entity);

    @Select("""
            SELECT id, ticket_id, action_type, from_status, to_status, operator_user_name, note, created_at
            FROM pm_iteration_ticket_log
            WHERE ticket_id = #{ticketId}
            ORDER BY created_at DESC, id DESC
            LIMIT 200
            """)
    List<IterationTicketLogEntity> listByTicketId(@Param("ticketId") Long ticketId);
}
