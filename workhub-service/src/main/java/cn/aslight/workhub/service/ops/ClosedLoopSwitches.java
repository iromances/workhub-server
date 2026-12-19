package cn.aslight.workhub.service.ops;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * REQ-8537152e 巡检团队问题发现与通报闭环的业务开关，默认全部关闭，关闭时各链路行为与现状一致。
 * notifyRouting：巡检预警按通报策略与值班表路由、静默期内去重、恢复通知、工单通知补企微。
 * ticketSla：工单确认、响应与解决时限、超时升级看门狗。
 * signal、recheck：阶段 2 与阶段 4 使用，本期只定义开关。
 */
@Component
public record ClosedLoopSwitches(
        @Value("${workhub.patrol.notify-routing.enabled:false}") boolean notifyRouting,
        @Value("${workhub.patrol.ticket-sla.enabled:false}") boolean ticketSla,
        @Value("${workhub.patrol.signal.enabled:false}") boolean signal,
        @Value("${workhub.patrol.recheck.enabled:false}") boolean recheck,
        /** 解决时限超时时升级到的平台负责人；系统里目前没有这个角色，初值为系统管理员。 */
        @Value("${workhub.patrol.sla.platform-owner:admin}") String platformOwner,
        /** 通报策略未填静默小时数时的默认值。 */
        @Value("${workhub.patrol.sla.default-suppress-hours:24}") int defaultSuppressHours) {
}
