package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.collaboration.PatrolEvidence;
import cn.aslight.workhub.service.ops.PatrolAlertRouting;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * REQ-8537152e 巡检通报路由；REQ-33693caf 起数字员工没有预警级别、预警方式与预警机器人：
 * 轮次完成且提交过正式报告时，发现只按巡检的通报策略通报；没有策略覆盖的发现不再有员工级兜底。
 */
class AgentRunNotifierTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 11, 12, 8, 0);
    private final ObjectMapper json = new ObjectMapper();
    private final AgentMapper mapper = mock(AgentMapper.class);
    private final AgentReportService reports = mock(AgentReportService.class);
    private final IterationTicketMapper tickets = mock(IterationTicketMapper.class);
    private final AgentRunNotifier notifier = new AgentRunNotifier(mapper, reports, json, tickets, null);
    private final AgentScope scope = new AgentScope("BL000001", "PROD");

    @Test
    void findingsCoveredByANotifyPolicyAreRoutedAndAudited() {
        var routing = routingEnabled();
        when(routing.covers("BL000001", "PROD", "P1")).thenReturn(true);
        when(routing.alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"), any()))
                .thenReturn(new PatrolAlertRouting.Result(true, 2, "SENT",
                        "值班人不是平台启用的用户，已退回业务线成员：ghost"));
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P1", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        // 员工名取员工定义的名称；收件人与渠道由策略决定，不看员工配置
        verify(routing).alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P1-VERIFIED-OPEN".equals(node.path("key").asText())));
        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("NOTIFIED"), eq("agent-runtime"),
                contains("\"routed\":true"), any());
        // 收件人没有按值班表解析：原因写进“已通知”审计
        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("NOTIFIED"), eq("agent-runtime"),
                contains("已退回业务线成员：ghost"), any());
        assertEquals("report:notified", capturedMarker().eventKey());
    }

    @Test
    void suppressedAlertsAreNotAuditedAsNotifiedButTheRunIsStillMarked() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        when(routing.alert(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(new PatrolAlertRouting.Result(false, 0, "SKIPPED", null));
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P0", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        // 静默期内没发出去：不记“已通知”审计，但本轮仍打上已处理标记
        verify(mapper, never()).insertAudit(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("report:notified", capturedMarker().eventKey());
    }

    /** 没有策略覆盖的发现不再回到员工级预警：不通报、不写审计。 */
    @Test
    void findingsWithoutAPolicyAreNotNotified() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(false);
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P0", "VERIFIED", "OPEN"), finding("P2", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        verify(routing, never()).alert(anyString(), anyString(), anyString(), anyString(), any());
        verify(routing, never()).recover(anyString(), anyString(), anyString(), anyString(), any(), any());
        verify(mapper, never()).insertAudit(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("report:notified", capturedMarker().eventKey());
    }

    @Test
    void unverifiedFindingsAreNotRoutedAndOnlyVerifiedResolvedOnesRecover() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        when(routing.recover(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(true);
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P0", "UNVERIFIED", "OPEN"), finding("P0", "UNVERIFIED", "RESOLVED"),
                finding("P1", "VERIFIED", "RESOLVED"));

        notifier.notifyCompletion("run-1");

        // 只有“已核实且判定已解决”的发恢复通知；未核实的既不通报也不恢复
        verify(routing, times(1)).recover(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P1-VERIFIED-RESOLVED".equals(node.path("key").asText())), eq(AT));
        verify(routing, never()).alert(anyString(), anyString(), anyString(), anyString(), any());
    }

    /** 没有明确业务线的轮次（范围为空）无从按策略路由：不碰路由器，只打标记。 */
    @Test
    void runWithoutABusinessLineIsNotNotified() {
        var routing = routingEnabled();
        stubRun("COMPLETED", List.of());
        stubAgent();
        stubReport(finding("P0", "VERIFIED", "OPEN"), finding("P1", "VERIFIED", "RESOLVED"));

        notifier.notifyCompletion("run-1");

        // 只问到开关是否打开；不判定策略、不通报、不恢复
        verify(routing, never()).covers(anyString(), anyString(), anyString());
        verify(routing, never()).alert(anyString(), anyString(), anyString(), anyString(), any());
        verify(routing, never()).recover(anyString(), anyString(), anyString(), anyString(), any(), any());
        verify(mapper, never()).insertAudit(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("report:notified", capturedMarker().eventKey());
    }

    @Test
    void disabledRoutingNeverTouchesTheRouter() {
        var routing = mock(PatrolAlertRouting.class);
        ReflectionTestUtils.setField(notifier, "patrolRouting", routing);
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P1", "VERIFIED", "RESOLVED"), finding("P2", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        verify(routing, never()).covers(anyString(), anyString(), anyString());
        verify(routing, never()).alert(anyString(), anyString(), anyString(), anyString(), any());
        verify(routing, never()).recover(anyString(), anyString(), anyString(), anyString(), any(), any());
        verify(mapper, never()).insertAudit(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("report:notified", capturedMarker().eventKey());
    }

    /** 没有装配路由器（裁剪组装）时不报错，轮次照常打上已处理标记。 */
    @Test
    void missingRouterStillMarksTheRun() {
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P0", "VERIFIED", "OPEN"));

        assertDoesNotThrow(() -> notifier.notifyCompletion("run-1"));

        assertEquals("report:notified", capturedMarker().eventKey());
    }

    @Test
    void nonCompletedRunOrMissingReportDoNotNotify() {
        stubRun("FAILED", List.of(scope));
        stubAgent();
        stubReport(finding("P0", "VERIFIED", "OPEN"));
        notifier.notifyCompletion("run-1");
        verify(mapper, never()).insertEvent(any(AgentEventEntity.class));

        stubRun("COMPLETED", List.of(scope));
        when(reports.findings("run-1")).thenReturn(null);
        notifier.notifyCompletion("run-1");

        // 没有报告：只打标记，不碰路由器
        verify(mapper, times(1)).insertEvent(any(AgentEventEntity.class));
    }

    @Test
    void routingFailureIsAuditedAndDoesNotBreakTheOtherFindings() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        when(routing.alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P1-VERIFIED-OPEN".equals(node.path("key").asText()))))
                .thenThrow(new IllegalStateException("策略表不可用"));
        when(routing.alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P0-VERIFIED-OPEN".equals(node.path("key").asText()))))
                .thenReturn(new PatrolAlertRouting.Result(true, 1, "SKIPPED", null));
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P1", "VERIFIED", "OPEN"), finding("P0", "VERIFIED", "OPEN"));

        assertDoesNotThrow(() -> notifier.notifyCompletion("run-1"));

        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("PATROL_ROUTE_FAILED"), eq("agent-runtime"),
                contains("策略表不可用"), any());
        verify(mapper, times(1)).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("NOTIFIED"), eq("agent-runtime"),
                contains("\"routed\":true"), any());
        verify(mapper, times(2)).insertEvent(any(AgentEventEntity.class));
    }

    /** 协作平台的效果闸门不放行的发现不进路由；放行的通报结果回写回执。 */
    @Test
    void findingsDeniedByTheCollaborationEffectGateAreNotRouted() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        when(routing.alert(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(new PatrolAlertRouting.Result(true, 1, "SENT", null));
        var evidence = mock(PatrolEvidence.class);
        when(evidence.permits("run-1", "f-P0-VERIFIED-OPEN", "ALERT")).thenReturn(true);
        when(evidence.permits("run-1", "f-P1-VERIFIED-OPEN", "ALERT")).thenReturn(false);
        ReflectionTestUtils.setField(notifier, "patrolEvidence", evidence);
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P1", "VERIFIED", "OPEN"), finding("P0", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        verify(routing, times(1)).alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P0-VERIFIED-OPEN".equals(node.path("key").asText())));
        verify(routing, never()).recover(anyString(), anyString(), anyString(), anyString(), any(), any());
        verify(evidence, never()).receipt(eq("run-1"), eq("f-P1-VERIFIED-OPEN"), anyString(), anyString(), any());
        verify(evidence).receipt(eq("run-1"), eq("f-P0-VERIFIED-OPEN"), eq("INBOX"), eq("SENT"), any());
        verify(evidence).receipt(eq("run-1"), eq("f-P0-VERIFIED-OPEN"), eq("WECOM"), eq("SENT"), any());
    }

    @Test
    void aRunIsProcessedOnlyOnce() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P0", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");
        // 首轮已登记 report:notified 标记：同一轮次再来一次不再处理
        when(mapper.findEventByKey("run-1", "report:notified")).thenReturn(new AgentEventEntity("event", "run-1",
                "report:notified", 2, "REPORT_NOTIFIED", "{}", "agent-runtime", AT));
        notifier.notifyCompletion("run-1");

        verify(routing, times(1)).alert(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void missingCommitOrNewerTicketPreventsStaleAlert() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P1", "VERIFIED", "OPEN"));
        when(mapper.findEventByKey("run-1", PatrolReportAction.EVENT_KEY)).thenReturn(null);
        notifier.notifyCompletion("run-1");
        verify(mapper, never()).insertEvent(any());

        String signature = "sig-P1-VERIFIED-OPEN";
        committed(List.of(new PatrolReportAction("f-P1-VERIFIED-OPEN", scope, signature,
                FindingDecision.Outcome.OPEN, "P1", 41L, null, AT)));
        var ticket = new IterationTicketEntity();
        ticket.setId(41L);
        ticket.setSourceRunId("later");
        ticket.setSeverity("P0");
        when(tickets.findActivePatrol("BL000001", "PROD", signature)).thenReturn(ticket);
        notifier.notifyCompletion("run-1");
        verify(routing, never()).alert(anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("report:notified", capturedMarker().eventKey());
    }

    @Test
    void deniedRecoveryOrAnotherClaimantCannotSend() {
        var routing = routingEnabled();
        stubRun("COMPLETED", List.of(scope));
        stubAgent();
        stubReport(finding("P1", "VERIFIED", "RESOLVED"));
        var evidence = mock(PatrolEvidence.class);
        ReflectionTestUtils.setField(notifier, "patrolEvidence", evidence);
        notifier.notifyCompletion("run-1");
        verify(evidence).permits("run-1", "f-P1-VERIFIED-RESOLVED", "ALERT");
        when(evidence.permits(anyString(), anyString(), eq("ALERT"))).thenReturn(true);
        when(mapper.findEventByKey("run-1", "report:notification-claimed")).thenReturn(new AgentEventEntity("claim",
                "run-1", "report:notification-claimed", 2, "REPORT_NOTIFICATION_CLAIMED", "{}", "agent-runtime", AT));
        notifier.notifyCompletion("run-1");
        verify(routing, never()).recover(anyString(), anyString(), anyString(), anyString(), any(), any());
    }

    private PatrolAlertRouting routingEnabled() {
        var routing = mock(PatrolAlertRouting.class);
        when(routing.enabled()).thenReturn(true);
        ReflectionTestUtils.setField(notifier, "patrolRouting", routing);
        return routing;
    }

    private AgentEventEntity capturedMarker() {
        var marker = ArgumentCaptor.forClass(AgentEventEntity.class);
        verify(mapper, atLeastOnce()).insertEvent(marker.capture());
        return marker.getValue();
    }

    private static ObjectNode finding(String severity, String verification, String disposition) {
        var finding = new ObjectMapper().createObjectNode();
        finding.put("key", "f-" + severity + "-" + verification + "-" + disposition).put("title", "修复采集")
                .put("severity", severity).put("verificationStatus", verification).put("disposition", disposition)
                .put("domain", "SYSTEM_ALERT").put("signature", "sig-" + severity + "-" + verification + "-" + disposition)
                .put("analysis", "根因").put("recommendation", "建议");
        return finding;
    }

    private void stubRun(String status, List<AgentScope> scopes) {
        when(mapper.findRun(anyString())).thenReturn(new AgentRunEntity("run-1", "agent-1", "trigger", "admin",
                "{}", json.writeValueAsString(new AgentRunSpec("巡检保费分期的监测", scopes)), "{}", status, 1, 0, false,
                null, null, null, "结论", null, 0, AT, AT, "conversation", "message", null));
    }

    /** 员工配置里的名称故意与员工定义的名称不同：通报里用的是员工定义的名称。 */
    private void stubAgent() {
        var config = new AgentConfiguration("配置里的名字", "职责", 1L, null, List.of(scope), null);
        when(mapper.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "巡检助手",
                json.writeValueAsString(config), true, "admin", 0, AT, AT, "MANUAL", null, "Asia/Shanghai", "RUN_ONCE",
                false, null, null, null, 0));
    }

    private void stubReport(ObjectNode... findings) {
        var report = json.createObjectNode();
        report.put("title", "巡检").put("reportType", "INSPECTION");
        var items = report.putArray("findings");
        var evidence = report.putArray("evidence");
        var actions = new ArrayList<PatrolReportAction>();
        for (var finding : findings) {
            items.add(finding);
            String key = finding.path("key").asText();
            evidence.addObject().put("targetType", "FINDING").put("targetKey", key).put("source", "ELK")
                    .put("result", "查询结果").put("observedAt", AT.atOffset(ZoneOffset.UTC).toString());
            String signature = finding.path("signature").asText();
            var decision = FindingDecision.classify(report, finding, scope, signature, null, AT);
            if (decision.outcome() != FindingDecision.Outcome.UNVERIFIED) {
                actions.add(new PatrolReportAction(key, scope, signature, decision.outcome(),
                        finding.path("severity").asText(), null, null, AT));
            }
        }
        when(reports.findings(anyString())).thenReturn(report);
        committed(actions);
    }

    private void committed(List<PatrolReportAction> actions) {
        when(mapper.findEventByKey("run-1", PatrolReportAction.EVENT_KEY)).thenReturn(new AgentEventEntity("ingested",
                "run-1", PatrolReportAction.EVENT_KEY, 1, "REPORT_TICKETS_INGESTED",
                json.writeValueAsString(Map.of("actions", actions)), "agent-runtime", AT));
    }
}
