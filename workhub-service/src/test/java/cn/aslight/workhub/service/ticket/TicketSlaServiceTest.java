package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.service.ops.PatrolNoticeSender;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.ops.NotifyPolicyService;
import cn.aslight.workhub.service.ops.OncallRosterService;
import cn.aslight.workhub.service.ops.PatrolClosedLoopTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工单时限（REQ-8537152e）：策略响应 30 分钟、解决 240 分钟；备值班 bob、业务负责人 carol、平台负责人 platform-owner。
 * 工单表走真实迁移与 Mapper，当前时间 2026-12-19T02:00Z。
 */
class TicketSlaServiceTest extends PatrolClosedLoopTestBase {
    private static final String LINE = "BL000012";
    private static final String ENV = "PROD";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 2, 0);
    private final NotifyPolicyService policies = mock(NotifyPolicyService.class);
    private final OncallRosterService roster = mock(OncallRosterService.class);
    private final PatrolNoticeSender sender = mock(PatrolNoticeSender.class);
    private TicketSlaService service;

    @BeforeEach
    void setUpSla() {
        when(policies.resolve(anyString(), anyString(), anyString())).thenReturn(policy("INBOX,WECOM", 30, 240));
        when(roster.resolve(LINE, ENV, OncallRole.BACKUP)).thenReturn(List.of("bob"));
        when(roster.resolve(LINE, ENV, OncallRole.BIZ_OWNER)).thenReturn(List.of("carol"));
        when(sender.send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(new PatrolNoticeSender.Outcome(2, "SENT"));
        service = newService(true);
    }

    @Test
    void patrolEditsCannotExtendOrEraseAnOverdueDeadline() {
        var ticket = new IterationTicketEntity();
        ticket.setSourceType("AGENT_PATROL");
        ticket.setSignature("disk");
        ticket.setCreatedAt(NOW.minusMinutes(45));
        ticket.setBusinessLineCode(LINE);
        ticket.setEnvironmentCode(ENV);
        ticket.setSeverity("P1");
        ticket.setRespondDueAt(NOW.minusMinutes(20));
        service.applyDueTimes(ticket, NOW);
        assertEquals(NOW.minusMinutes(20), ticket.getRespondDueAt());
        assertEquals(NOW.minusMinutes(45).plusMinutes(240), ticket.getResolveDueAt());
        when(policies.resolve(LINE, ENV, "P1")).thenReturn(null);
        service.applyDueTimes(ticket, NOW.plusHours(1));
        assertEquals(NOW.minusMinutes(20), ticket.getRespondDueAt());
    }

    @Test
    void dueTimesComeFromThePolicyOnlyWhenTheSwitchIsOn() {
        var ticket = new IterationTicketEntity();
        ticket.setBusinessLineCode(LINE);
        ticket.setEnvironmentCode(ENV);
        ticket.setSeverity("P1");

        service.applyDueTimes(ticket, NOW);
        assertEquals(NOW.plusMinutes(30), ticket.getRespondDueAt());
        assertEquals(NOW.plusMinutes(240), ticket.getResolveDueAt());

        when(policies.resolve(LINE, ENV, "P1")).thenReturn(null);
        service.applyDueTimes(ticket, NOW);
        assertNull(ticket.getRespondDueAt(), "没有策略时先清空再保持为空");
        assertNull(ticket.getResolveDueAt());

        when(policies.resolve(LINE, ENV, "P1")).thenReturn(policy("INBOX", null, 60));
        service.applyDueTimes(ticket, NOW);
        assertNull(ticket.getRespondDueAt(), "响应时限为空表示不检查");
        assertEquals(NOW.plusMinutes(60), ticket.getResolveDueAt());

        when(policies.resolve(LINE, ENV, "P1")).thenReturn(policy("INBOX", 30, 240));
        service = newService(false);
        service.applyDueTimes(ticket, NOW);
        assertNull(ticket.getRespondDueAt(), "开关关闭时不写到期时间");
        assertNull(ticket.getResolveDueAt());
        assertEquals(0, service.escalateOverdue());
    }

    @Test
    void unacknowledgedTicketPastResponseTimeEscalatesToBackupAndBusinessOwnerOnce() {
        var id = insert(LINE, "P1", "PENDING_DEV", null, NOW.minusMinutes(1), NOW.plusHours(3), "dev1", "creator");

        assertEquals(1, service.escalateOverdue());

        var ticket = ticketMapper.findById(id);
        assertEquals(1, ticket.getEscalationLevel());
        assertEquals(NOW, ticket.getLastEscalatedAt());
        assertEquals(0L, ticket.getVersion(), "升级不改版本号，页面上已打开的工单不会被升级顶掉");
        assertEquals(NOW, ticket.getUpdatedAt());
        var log = ticketLogMapper.listByTicketId(id).getFirst();
        assertEquals("ESCALATE", log.actionType());
        assertEquals("system", log.operatorUserName());
        assertEquals("PENDING_DEV", log.fromStatus());
        assertEquals("PENDING_DEV", log.toStatus());
        assertTrue(log.note().contains("响应超时"), log.note());
        assertTrue(log.note().contains("站内信 2 人，企微 SENT"), log.note());
        verify(sender).send(eq("[工单超时] " + ticket.getTicketNo() + "【P1】ELK 错误日志激增"), eq(
                        "工单「ELK 错误日志激增」已超过响应时限（2026-12-19T01:59 UTC）仍未确认，已升级到备值班与业务负责人。请尽快确认并处理。"),
                eq(List.of("bob", "carol")), eq(List.of("INBOX", "WECOM")), eq(LINE), eq(ENV), eq("TICKET_SLA:" + id + ":1"));
        verify(sender, never()).sendWecom(any(), any(), any());

        assertEquals(0, service.escalateOverdue(), "同一级别只升级一次，不重复通知");
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
    }

    @Test
    void acknowledgedTicketSkipsTheResponseEscalation() {
        var id = insert(LINE, "P1", "DEVELOPING", NOW.minusHours(1), NOW.minusMinutes(1), NOW.plusHours(3), "dev1", "creator");

        assertEquals(0, service.escalateOverdue());

        assertEquals(0, ticketMapper.findById(id).getEscalationLevel());
        verifyNoNotice();
    }

    @Test
    void resolveOverdueEscalatesToThePlatformOwnerAndBusinessOwner() {
        var id = insert(LINE, "P0", "TESTING", NOW.minusHours(2), NOW.minusMinutes(30), NOW.minusMinutes(5), "dev1", "creator");

        assertEquals(1, service.escalateOverdue());

        var ticket = ticketMapper.findById(id);
        assertEquals(2, ticket.getEscalationLevel(), "已确认的工单跳过响应升级，直接升到平台负责人");
        assertEquals(NOW, ticket.getLastEscalatedAt());
        verify(sender).send(eq("[工单超时] " + ticket.getTicketNo() + "【P0】ELK 错误日志激增"), eq(
                        "工单「ELK 错误日志激增」已超过解决时限（2026-12-19T01:55 UTC）仍未解决，已升级到平台负责人。当前阶段：测试中。"),
                eq(List.of("platform-owner", "carol")), eq(List.of("INBOX", "WECOM")), eq(LINE), eq(ENV), eq("TICKET_SLA:" + id + ":2"));
        assertEquals(0, service.escalateOverdue(), "已是最高升级级别");
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
    }

    @Test
    void unacknowledgedTicketPastBothDeadlinesEscalatesOneLevelPerRun() {
        var id = insert(LINE, "P1", "PENDING_DEV", null, NOW.minusMinutes(10), NOW.minusMinutes(5), "dev1", "creator");

        assertEquals(1, service.escalateOverdue());
        assertEquals(1, ticketMapper.findById(id).getEscalationLevel());

        assertEquals(1, service.escalateOverdue());
        assertEquals(2, ticketMapper.findById(id).getEscalationLevel(), "响应超时后仍未确认、解决也已超时：下一轮升到平台负责人");
        verify(sender).send(anyString(), anyString(), eq(List.of("platform-owner", "carol")), anyList(), anyString(), anyString(), anyString());
        verify(sender).send(anyString(), anyString(), eq(List.of("bob", "carol")), anyList(), anyString(), anyString(), anyString());
        assertEquals(2, ticketLogMapper.listByTicketId(id).size());
    }

    @Test
    void releasedClosedMissingAndNotYetDueTicketsAreLeftAlone() {
        var released = insert(LINE, "P1", "RELEASED", null, NOW.minusMinutes(10), NOW.minusMinutes(5), null, "creator");
        var closed = insert(LINE, "P1", "CLOSED", null, NOW.minusMinutes(10), NOW.minusMinutes(5), null, "creator");
        var future = insert(LINE, "P1", "PENDING_DEV", null, NOW.plusMinutes(1), NOW.plusHours(1), null, "creator");
        var noPolicy = insert("BL000099", "P1", "PENDING_DEV", null, null, null, null, "creator");

        assertEquals(0, service.escalateOverdue());

        for (Long id : List.of(released, closed, future, noPolicy)) {
            assertEquals(0, ticketMapper.findById(id).getEscalationLevel());
            assertTrue(ticketLogMapper.listByTicketId(id).isEmpty());
        }
        verifyNoNotice();
    }

    @Test
    void missingRosterFallsBackToOwnerAndEscalatesThroughInboxOnly() {
        when(roster.resolve(anyString(), anyString(), any())).thenReturn(List.of());
        var withDev = insert(LINE, "P1", "PENDING_DEV", null, NOW.minusMinutes(1), NOW.plusHours(3), "dev1", "creator");
        var noDev = insert(LINE, "P1", "PENDING_DEV", null, NOW.minusMinutes(1), NOW.plusHours(3), "  ", "creator");

        assertEquals(2, service.escalateOverdue());

        // 没有配置值班的业务线：即使策略里有企微，也只发站内信
        verify(sender).send(anyString(), anyString(), eq(List.of("dev1")), eq(List.of("INBOX")), anyString(), anyString(), anyString());
        // 研发负责人只有空白字符时按没有处理，退回创建人
        verify(sender).send(anyString(), anyString(), eq(List.of("creator")), eq(List.of("INBOX")), anyString(), anyString(), anyString());
    }

    @Test
    void missingPolicyStillEscalatesThroughInboxOnly() {
        when(policies.resolve(LINE, ENV, "P1")).thenReturn(null);
        var id = insert(LINE, "P1", "PENDING_DEV", null, NOW.minusMinutes(1), NOW.plusHours(3), "dev1", "creator");

        // 到期时间是策略删除前写入的：仍按站内信升级，不让已经超时的工单悄悄掉出去
        assertEquals(1, service.escalateOverdue());
        verify(sender).send(anyString(), anyString(), anyList(), eq(List.of("INBOX")), anyString(), anyString(), anyString());
        assertEquals(1, ticketMapper.findById(id).getEscalationLevel());
    }

    @Test
    void ticketWecomIsOnlySentWhenThePolicyHasWecomAndTheSwitchIsOn() {
        var ticket = ticketMapper.findById(insert(LINE, "P1", "PENDING_DEV", null, null, null, "dev1", "creator"));

        service.sendTicketWecom(ticket, "[迭代工单] TK-1 状态更新为「开发中」", "dev1 执行了 START_DEV");
        verify(sender).sendWecom(isNull(), eq("[迭代工单] TK-1 状态更新为「开发中」"), eq("ELK 错误日志激增：dev1 执行了 START_DEV"));

        when(policies.resolve(LINE, ENV, "P1")).thenReturn(policy("INBOX", 30, 240));
        service.sendTicketWecom(ticket, "标题", "内容");
        verify(sender, times(1)).sendWecom(any(), any(), any());

        when(policies.resolve(LINE, ENV, "P1")).thenReturn(policy("INBOX,WECOM", 30, 240));
        service = newService(false);
        service.sendTicketWecom(ticket, "标题", "内容");
        verify(sender, times(1)).sendWecom(any(), any(), any());
    }

    @Test
    void failureOnOneTicketDoesNotStopTheOthers() {
        var first = insert(LINE, "P1", "PENDING_DEV", null, NOW.minusMinutes(5), NOW.plusHours(3), "dev1", "creator");
        var second = insert(LINE, "P2", "PENDING_DEV", null, NOW.minusMinutes(1), NOW.plusHours(3), "dev1", "creator");
        when(sender.send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("通知服务不可用"))
                .thenReturn(new PatrolNoticeSender.Outcome(1, "SKIPPED"));

        assertEquals(1, service.escalateOverdue());

        // 第一张通知失败：事务回滚，升级与轨迹都不写，下一轮重试；第二张不受影响
        assertEquals(0, ticketMapper.findById(first).getEscalationLevel());
        assertTrue(ticketLogMapper.listByTicketId(first).isEmpty());
        assertEquals(1, ticketMapper.findById(second).getEscalationLevel());
    }

    @Test
    void patrolEscalatesBothStepsWithoutDispatchingIndependentMessages() {
        for (String severity : List.of("P0", "P1", "P2")) {
            long id = insert(LINE, severity, "PENDING_DEV", null, NOW.minusHours(2), NOW.minusHours(1), "dev", "op");
            jdbc.update("UPDATE pm_iteration_ticket SET source_type = 'AGENT_PATROL' WHERE id = ?", id);
            assertEquals(1, service.escalateOverdue());
            assertEquals(1, service.escalateOverdue());
            assertEquals(2, ticketMapper.findById(id).getEscalationLevel());
            assertEquals(2, ticketLogMapper.listByTicketId(id).size());
            service.sendTicketWecom(ticketMapper.findById(id), "已升级", "工单流转");
        }
        verifyNoNotice();
        verify(sender, never()).sendWecom(any(), any(), any());
    }

    private TicketSlaService newService(boolean enabled) {
        return new TicketSlaService(ticketMapper, ticketLogMapper, policies, roster, sender,
                PatrolClosedLoopTestBase.switches(true, enabled), manager, clock);
    }

    private void verifyNoNotice() {
        verify(sender, never()).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
    }

    private Long insert(String line, String severity, String status, LocalDateTime acknowledgedAt,
                        LocalDateTime respondDueAt, LocalDateTime resolveDueAt, String devOwner, String createdBy) {
        var entity = new IterationTicketEntity();
        entity.setTicketNo("TK-" + severity + "-" + status + "-" + System.nanoTime() % 100000);
        entity.setTitle("ELK 错误日志激增");
        entity.setSeverity(severity);
        entity.setStatus(status);
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode(ENV);
        entity.setSourceType("MANUAL");
        entity.setAcknowledgedAt(acknowledgedAt);
        entity.setRespondDueAt(respondDueAt);
        entity.setResolveDueAt(resolveDueAt);
        entity.setDevOwner(devOwner);
        entity.setCreatedBy(createdBy == null ? "creator" : createdBy);
        entity.setCreatedAt(NOW.minusHours(1));
        entity.setUpdatedAt(NOW.minusHours(1));
        ticketMapper.insert(entity);
        return entity.getId();
    }

    private static NotifyPolicyEntity policy(String channels, Integer respondMinutes, Integer resolveMinutes) {
        var policy = new NotifyPolicyEntity();
        policy.setChannels(channels);
        policy.setRespondMinutes(respondMinutes);
        policy.setResolveMinutes(resolveMinutes);
        return policy;
    }
}
