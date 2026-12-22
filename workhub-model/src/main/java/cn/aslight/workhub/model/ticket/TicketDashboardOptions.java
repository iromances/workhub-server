package cn.aslight.workhub.model.ticket;

import java.util.List;

/** 巡检中心只需要可选业务线及其环境。 */
public record TicketDashboardOptions(List<IterationTicketOptionsResponse.BusinessLineOption> businessLines,
                                     boolean queueDefault) {
    public TicketDashboardOptions(List<IterationTicketOptionsResponse.BusinessLineOption> businessLines) {
        this(businessLines, false);
    }
}
