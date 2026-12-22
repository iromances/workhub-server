package cn.aslight.workhub.job;

import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.system.WorkhubJob;
import cn.aslight.workhub.service.ticket.TicketSlaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 工单时限看门狗（REQ-8537152e）：每分钟检查一次到期的未完结工单，
 * 响应超时升级到备值班与业务负责人，解决超时升级到平台负责人。
 * 业务开关 workhub.patrol.ticket-sla.enabled 保留在 run 内部；调度启停以 sys_job_config 为准。
 */
@Component
public class TicketSlaWatchdogJob implements WorkhubJob {
    private static final Logger log = LoggerFactory.getLogger(TicketSlaWatchdogJob.class);

    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolWatchdog patrol;
    private final TicketSlaService slaService;
    private final ClosedLoopSwitches switches;

    public TicketSlaWatchdogJob(TicketSlaService slaService, ClosedLoopSwitches switches) {
        this.slaService = slaService;
        this.switches = switches;
    }

    @Override
    public String code() {
        return "OPS_TICKET_SLA_WATCHDOG";
    }

    @Override
    public String name() {
        return "工单时限看门狗";
    }

    @Override
    public ScheduleType scheduleType() {
        return ScheduleType.CRON;
    }

    @Override
    public String defaultScheduleValue() {
        return "0 * * * * *";
    }

    @Override
    public String paramDescription() {
        return "无参数；实际升级受 workhub.patrol.ticket-sla.enabled 业务开关控制";
    }

    @Override
    public void run(String params) {
        if (patrol != null) patrol.scan();
        if (!switches.ticketSla()) {
            return;
        }
        int escalated = slaService.escalateOverdue();
        if (escalated > 0) {
            log.info("Ticket SLA watchdog escalated {} overdue ticket(s)", escalated);
        }
    }
}
