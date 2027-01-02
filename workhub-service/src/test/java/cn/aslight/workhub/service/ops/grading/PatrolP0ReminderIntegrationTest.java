package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.notification.NotificationMapper;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.integration.wecom.WecomRobotSendResult;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.notification.NotificationSchemaInitializer;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实站内信表与巡检队列，企微只使用本地桩。 */
class PatrolP0ReminderIntegrationTest extends PatrolWorkflowFixture {
    private final WecomRobotMessageSender robot = mock(WecomRobotMessageSender.class);
    private NotificationService inbox;
    private PatrolDeliveryService delivery;
    private PatrolWatchdog watchdog;

    @BeforeEach void setupInbox() {
        var initializer = new NotificationSchemaInitializer(jdbc.getDataSource());
        initializer.ensureInitialized();
        sessions.getConfiguration().addMapper(NotificationMapper.class);
        inbox = new NotificationService(sessions.getMapper(NotificationMapper.class), initializer);
        when(robot.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        restartWorkers();
    }

    private void restartWorkers() {
        delivery = new PatrolDeliveryService(deliveries, store, inbox, robot, settings, gates, evaluation, manager, json);
        watchdog = new PatrolWatchdog(settings, gates, store, new PatrolJournal(store, deliveries, json), evaluation,
                decisions, projection, delivery, rechecks, mock(IterationTicketService.class), manager);
        ReflectionTestUtils.setField(delivery, "clock", clock);
        ReflectionTestUtils.setField(watchdog, "clock", clock);
    }

    private void tick(long seconds) {
        clock.advance(seconds);
        watchdog.clocks();
        delivery.scan();
    }

    private void submit(String id, String signature, String level) {
        var finding = report(id, level);
        ((ObjectNode) finding.at("/findings/0")).put("signature", signature);
        accept(finding, PROD);
    }

    @Test void oneP0AndOneP1OverAnEntireDayGiveThePrimaryExactly24Unread() {
        clock.advance(10 * 60);
        submit("first", "disk", "P0");
        submit("lower", "cache", "P1");
        tick(0);
        for (int minute = 1; minute < 1440; minute++) {
            if (minute == 720) restartWorkers();
            tick(60);
        }
        assertEquals(24, inbox.unreadCount("primary"));
        assertEquals(24, inbox.list("primary", 50).size());
        assertEquals(24, inbox.unreadCount("primary"));
        assertEquals(24, inbox.unreadCount("lead"));
        assertEquals(0, inbox.unreadCount("backup"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ops_patrol_delivery WHERE severity <> 'P0'", Integer.class));
        verify(robot, times(1)).send(contains("[巡检处置] P0"));
        verify(robot, times(23)).send(contains("[处置超时] P0"));
        verifyNoMoreInteractions(robot);
    }

    @Test void separateIssuesKeepIndependentClocksAcrossRestartsAndClockHourBoundaries() {
        clock.advance(50 * 60);
        submit("disk-1", "disk", "P0");
        tick(0);
        tick(15 * 60);
        submit("cache-1", "cache", "P0");
        tick(0);
        restartWorkers();
        tick(44 * 60 + 59);
        assertEquals(2, inbox.unreadCount("primary"));
        tick(1);
        assertEquals(3, inbox.unreadCount("primary"));
        assertEquals(clock.instant(), active().lastP0NoticeAt);
        tick(15 * 60);
        assertEquals(4, inbox.unreadCount("primary"));
        verify(robot, times(4)).send(any());
    }

    @Test void oldSnapshotResumesOneValidP0WithoutReplayingTheOtherQueuedKinds() {
        accept(report("old", "P0"), PROD);
        var a = active();
        var state = (ObjectNode) json.readTree(journal.snapshot(a));
        state.remove("lastP0NoticeAt");
        state.remove("p0NoticeVersion");
        ((ObjectNode) state.get("route")).remove("overdueReminderMinutes");
        jdbc.update("UPDATE ops_patrol_assessment SET state_json=? WHERE id=?", state.toString(), a.id);
        jdbc.update("UPDATE ops_patrol_assessment_event SET state_json=? WHERE assessment_id=?", state.toString(), a.id);
        jdbc.update("UPDATE ops_patrol_delivery SET kind='ASSIGNED' WHERE target='lead'");
        restartWorkers();
        delivery.scan();
        assertEquals(1, inbox.unreadCount("primary"));
        assertEquals(0, inbox.unreadCount("lead"));
        clock.advance(1);
        accept(report("repeat", "P0"), PROD);
        tick(3598);
        assertEquals(1, inbox.unreadCount("primary"));
        tick(1);
        assertEquals(2, inbox.unreadCount("primary"));
        verify(robot, times(2)).send(any());
    }

    @Test void adoptedOrdinaryPatrolTicketKeepsTheLatestReminderEvenWithoutANewFirstAlert() {
        var now = LocalDateTime.now(clock);
        var ticket = new IterationTicketEntity();
        ticket.setTicketNo("OLD-1");
        ticket.setTitle("历史巡检问题");
        ticket.setSeverity("P0");
        ticket.setStatus("PENDING_DEV");
        ticket.setBusinessLineCode(LINE);
        ticket.setEnvironmentCode("PROD");
        ticket.setSourceType("AGENT_PATROL");
        ticket.setSignature("disk");
        ticket.setCreatedAt(now.minusHours(2));
        ticket.setUpdatedAt(now.minusHours(2));
        ticket.setCreatedBy("system");
        ticket.setLastSeenAt(now.minusHours(1));
        ticketMapper.insert(ticket);
        stateMapper.ensure(LINE, "PROD", "disk", now.minusHours(2));
        var previous = stateMapper.find(LINE, "PROD", "disk");
        stateMapper.markAlerted(previous.getId(), ticket.getId(), now.minusHours(2));
        stateMapper.markReminded(previous.getId(), ticket.getId(), now.minusMinutes(10));
        accept(report("adopt", "P0"), PROD);
        assertEquals(ticket.getId(), active().ticketId);
        tick(0);
        assertTrue(stateMapper.overdue(0, now, 20).isEmpty());
        tick(2999);
        assertEquals(0, inbox.unreadCount("primary"));
        tick(1);
        assertEquals(1, inbox.unreadCount("primary"));
        verify(robot).send(contains("[处置超时] P0"));
    }

    @Test void approvalOfADowngradeCancelsAnOverdueReminderBeforeConsumption() {
        accept(report("p0", "P0"), PROD);
        delivery.scan();
        clock.advance(3600);
        watchdog.clocks();
        assertTrue(deliveries.list(active().id).stream().anyMatch(d -> "PENDING".equals(d.status())));
        acknowledge(active(), "primary");
        accept(graded("mitigated", "P2", "MODERATE"), PROD);
        var a = active();
        var request = command(a, "REQUEST_DOWNGRADE").put("reason", "已核实损失范围").put("severity", "P2");
        request.putArray("evidenceRefs").add("e1");
        var pending = act(a, "primary", request);
        var approval = command(pending, "APPROVE_DOWNGRADE").put("reason", "已核对");
        approval.putArray("evidenceRefs").add("e1");
        act(pending, "lead", approval);
        assertEquals("P2", active().currentSeverity);
        tick(7200);
        assertEquals(1, inbox.unreadCount("primary"));
        verify(robot).send(any());
        accept(report("raised-again", "P0"), PROD);
        delivery.scan();
        assertEquals(2, inbox.unreadCount("primary"));
        verify(robot).send(contains("[风险升级] P0"));
    }
}
