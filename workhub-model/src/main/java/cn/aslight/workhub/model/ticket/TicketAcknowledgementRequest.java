package cn.aslight.workhub.model.ticket;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/** 旧工单只需 expectedVersion。受管工单另传处置版本、请求号、下一步和承诺更新时间。 */
public record TicketAcknowledgementRequest(@NotNull @PositiveOrZero Long expectedVersion, Long assessmentVersion,
                                           @Size(max = 100) String requestId, @Size(max = 500) String nextAction,
                                           Instant nextUpdateAt) {}
