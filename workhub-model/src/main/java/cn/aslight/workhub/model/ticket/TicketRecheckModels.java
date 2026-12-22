package cn.aslight.workhub.model.ticket;

import cn.aslight.workhub.model.ops.grading.PatrolAttempt;
import java.time.LocalDateTime;
import java.util.List;

/** 工单复查的请求、响应（REQ-8537152e 阶段 4）。 */
public final class TicketRecheckModels {
    private TicketRecheckModels() {
    }

    /** 手动发起复查：triggerStatus 不传时取工单当前的状态（须是待上线或已上线）。 */
    public record TriggerRequest(String triggerStatus, Long expectedVersion, String requestId, String fixVersion,
                                 String evidence, String acceptanceCriteria, String testEnvironment) {
        public TriggerRequest(String triggerStatus) { this(triggerStatus, null, null, null, null, null, null); }
    }

    /**
     * 一张工单的复查情况：轮次数、最近一次通过与第一次通过（恢复）的时间，以及每一轮；
     * backflowProposed 表示它的签名已经起草成应检项的提议（停用，等人确认）。
     */
    public record RecheckView(Long ticketId, int count, LocalDateTime passedAt, LocalDateTime recoveredAt,
                              boolean backflowProposed, List<TicketRecheckEntity> items, List<PatrolAttempt> attempts) {
        public RecheckView(Long ticketId, int count, LocalDateTime passedAt, LocalDateTime recoveredAt,
                           boolean backflowProposed, List<TicketRecheckEntity> items) {
            this(ticketId, count, passedAt, recoveredAt, backflowProposed, items, List.of());
        }
    }
}
