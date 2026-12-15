package cn.aslight.workhub.model.ticket;

import java.time.LocalDateTime;

/** 迭代工单流转与操作轨迹记录。 */
public record IterationTicketLogEntity(
        Long id,
        Long ticketId,
        String actionType,
        String fromStatus,
        String toStatus,
        String operatorUserName,
        String note,
        LocalDateTime createdAt) {
}
