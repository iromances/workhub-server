package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.config.PaymentProperties;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.integration.wecom.WecomRobotSendResult;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.payment.PaymentCryptoService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * REQ-172f8541 站内信巡检通知；REQ-2020a468 按数字员工预警级别（默认 P0）与方式（INBOX/WECOM）分发；
 * REQ-c051a911 起依据本轮提交的正式报告：未解决、已核实、级别达标的发现才触发预警。
 */
class AgentRunNotifierTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AgentMapper mapper = mock(AgentMapper.class);
    private final AgentReportService reports = mock(AgentReportService.class);
    private final UserMapper users = mock(UserMapper.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final WecomRobotMessageSender wecom = mock(WecomRobotMessageSender.class);
    private final PaymentProperties cryptoProperties = new PaymentProperties();
    private final PaymentCryptoService crypto;

    {
        cryptoProperties.setMasterKey("test-master-key");
        crypto = new PaymentCryptoService(cryptoProperties);
    }
    private final AgentRunNotifier notifier = new AgentRunNotifier(mapper, reports, users, notifications, wecom, crypto, json);
    private final AgentScope scope = new AgentScope("BL000001", "PROD");

    @Test
    void completedRunWithVerifiedP0FindingNotifiesScopeLineMembersAtDefaultLevel() {
        stubRun("COMPLETED");
        stubAgent(defaultConfig(), null);
        stubReport(finding("P0", "VERIFIED", "OPEN"));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("alice", "Alice", "保费分期")));

        notifier.notifyCompletion("run-1");

        verify(notifications).createSystemNotification(eq("alice"), eq("AGENT_PATROL"), contains("[数字员工报告] 巡检助手"),
                contains("【P0】"), eq("BL000001"), eq("PROD"), eq("AGENT_RUN:run-1"));
        verifyNoMoreInteractions(notifications);
        verifyNoInteractions(wecom);
        // 同一轮次只处理一次：首轮已登记 report:notified 标记
        when(mapper.findEventByKey("run-1", "report:notified")).thenReturn(new AgentEventEntity("event", "run-1",
                "report:notified", 2, "REPORT_NOTIFIED", "{}", "agent-runtime", LocalDateTime.of(2026, 11, 12, 8, 0)));
        notifier.notifyCompletion("run-1");
        verify(notifications, times(1)).createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void defaultP0LevelIgnoresVerifiedP1WhileP1LevelNotifies() {
        stubRun("COMPLETED");
        stubAgent(defaultConfig(), null);
        stubReport(finding("P1", "VERIFIED", "OPEN"));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("alice", "Alice", "保费分期")));
        notifier.notifyCompletion("run-1");
        verifyNoInteractions(notifications); // 默认 P0：仅 P1 不触发

        when(mapper.findEventByKey("run-2", "report:notified")).thenReturn(null);
        stubRun("COMPLETED");
        stubAgent(withAlerts("P1", List.of("INBOX")), null);
        notifier.notifyCompletion("run-2");
        verify(notifications).createSystemNotification(eq("alice"), eq("AGENT_PATROL"), anyString(), contains("【P1】"),
                eq("BL000001"), eq("PROD"), eq("AGENT_RUN:run-2"));
    }

    @Test
    void p2LevelNotifiesOnP2Finding() {
        stubRun("COMPLETED");
        stubAgent(withAlerts("P2", List.of("INBOX")), null);
        stubReport(finding("P2", "VERIFIED", "OPEN"));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("alice", "Alice", "保费分期")));

        notifier.notifyCompletion("run-1");

        verify(notifications).createSystemNotification(anyString(), eq("AGENT_PATROL"), anyString(), contains("【P2】"),
                eq("BL000001"), eq("PROD"), eq("AGENT_RUN:run-1"));
    }

    @Test
    void unverifiedOrResolvedFindingsDoNotNotify() {
        stubRun("COMPLETED");
        stubAgent(withAlerts("P2", List.of("INBOX")), null);
        stubReport(finding("P0", "UNVERIFIED", "OPEN"), finding("P0", "VERIFIED", "RESOLVED"));

        notifier.notifyCompletion("run-1");

        verifyNoInteractions(notifications, wecom);
    }

    @Test
    void nonCompletedRunOrMissingReportDoNotNotify() {
        stubRun("FAILED");
        stubAgent(defaultConfig(), null);
        stubReport(finding("P0", "VERIFIED", "OPEN"));
        notifier.notifyCompletion("run-1");

        stubRun("COMPLETED");
        when(reports.findings("run-1")).thenReturn(null);
        notifier.notifyCompletion("run-1");

        verifyNoInteractions(notifications, wecom, users);
    }

    @Test
    void wecomChannelDecryptsEmployeeWebhookAndSendsMarkdown() {
        String webhookUrl = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=task-token";
        stubRun("COMPLETED");
        stubAgent(withAlerts("P0", List.of("WECOM")), encryptedWebhook(webhookUrl));
        stubReport(finding("P0", "VERIFIED", "OPEN"));
        when(wecom.sendTo(eq(webhookUrl), anyString())).thenReturn(new WecomRobotSendResult(true, 0, "ok"));

        notifier.notifyCompletion("run-1");

        var content = ArgumentCaptor.forClass(String.class);
        verify(wecom).sendTo(eq(webhookUrl), content.capture());
        assertTrue(content.getValue().startsWith("## [数字员工报告]"));
        assertTrue(content.getValue().contains("【P0】"));
        verifyNoInteractions(notifications, users); // 方式仅企微，不发站内信
        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("WEBHOOK_SENT"), eq("agent-runtime"), anyString(), any());
    }

    @Test
    void wecomWithoutAddressSkipsWithAudit() {
        stubRun("COMPLETED");
        stubAgent(withAlerts("P0", List.of("WECOM")), null);
        stubReport(finding("P0", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        verifyNoInteractions(wecom, notifications);
        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("WEBHOOK_SKIPPED"), eq("agent-runtime"), anyString(), any());
    }

    @Test
    void wecomFailureDoesNotAffectInboxChannel() {
        String webhookUrl = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=task-token";
        stubRun("COMPLETED");
        stubAgent(withAlerts("P0", List.of("INBOX", "WECOM")), encryptedWebhook(webhookUrl));
        stubReport(finding("P0", "VERIFIED", "OPEN"));
        when(wecom.sendTo(eq(webhookUrl), anyString())).thenThrow(new IllegalArgumentException("消息内容超出企微 markdown 上限 4096 字节"));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("alice", "Alice", "保费分期")));

        assertDoesNotThrow(() -> notifier.notifyCompletion("run-1"));

        verify(notifications).createSystemNotification(eq("alice"), eq("AGENT_PATROL"), anyString(), contains("【P0】"),
                eq("BL000001"), eq("PROD"), eq("AGENT_RUN:run-1"));
        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("WEBHOOK_FAILED"), eq("agent-runtime"), anyString(), any());
    }

    @Test
    void inboxFailureDoesNotPropagate() {
        stubRun("COMPLETED");
        stubAgent(defaultConfig(), null);
        stubReport(finding("P0", "VERIFIED", "OPEN"));
        when(users.findBusinessLineMembers("BL000001")).thenThrow(new IllegalStateException("用户服务不可用"));

        assertDoesNotThrow(() -> notifier.notifyCompletion("run-1"));
        verifyNoInteractions(notifications);
    }

    // ---------- REQ-8537152e 通报路由 ----------

    @Test
    void findingsCoveredByANotifyPolicyAreRoutedInsteadOfTheEmployeeAlertLevel() {
        var routing = routingEnabled();
        when(routing.covers("BL000001", "PROD", "P1")).thenReturn(true);
        when(routing.alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"), any(), isNull()))
                .thenReturn(new cn.aslight.workhub.service.ops.PatrolAlertRouting.Result(true, 2, "SENT",
                        "值班人不是平台启用的用户，已退回业务线成员：ghost"));
        stubRun("COMPLETED");
        stubAgent(defaultConfig(), null); // 员工只报 P0：P1 原本会被忽略
        stubReport(finding("P1", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        verify(routing).alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"), any(), isNull());
        verifyNoInteractions(notifications, users, wecom);
        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("NOTIFIED"), eq("agent-runtime"),
                contains("\"routed\":true"), any());
        // 收件人没有按值班表解析：原因写进“已通知”审计
        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("NOTIFIED"), eq("agent-runtime"),
                contains("已退回业务线成员：ghost"), any());
        var marker = ArgumentCaptor.forClass(AgentEventEntity.class);
        verify(mapper).insertEvent(marker.capture());
        assertEquals("report:notified", marker.getValue().eventKey());
    }

    @Test
    void routedAlertUsesTheEmployeeWebhookAndSuppressedAlertsAreNotAuditedAsNotified() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        String webhookUrl = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=task-token";
        when(routing.alert(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(new cn.aslight.workhub.service.ops.PatrolAlertRouting.Result(false, 0, "SKIPPED", null))
                .thenReturn(new cn.aslight.workhub.service.ops.PatrolAlertRouting.Result(true, 1, "SKIPPED", null));
        stubRun("COMPLETED");
        stubAgent(defaultConfig(), encryptedWebhook(webhookUrl));
        stubReport(finding("P0", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        verify(routing).alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"), any(), eq(webhookUrl));
        // 静默期内没发出去：不记“已通知”审计，但本轮仍打上已处理标记
        verify(mapper, never()).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("NOTIFIED"), eq("agent-runtime"), anyString(), any());
        verify(mapper).insertEvent(any(AgentEventEntity.class));
    }

    @Test
    void findingsWithoutAPolicyKeepTheEmployeeAlertBehaviour() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(false);
        stubRun("COMPLETED");
        stubAgent(defaultConfig(), null);
        stubReport(finding("P0", "VERIFIED", "OPEN"));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("alice", "Alice", "保费分期")));

        notifier.notifyCompletion("run-1");

        verify(notifications).createSystemNotification(eq("alice"), eq("AGENT_PATROL"), anyString(), contains("【P0】"),
                eq("BL000001"), eq("PROD"), eq("AGENT_RUN:run-1"));
        verify(routing, never()).alert(anyString(), anyString(), anyString(), anyString(), any(), any());
        verify(routing, never()).recover(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void resolvedVerifiedFindingsAskForARecoveryNotice() {
        var routing = routingEnabled();
        when(routing.covers(anyString(), anyString(), anyString())).thenReturn(true);
        when(routing.alert(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(new cn.aslight.workhub.service.ops.PatrolAlertRouting.Result(false, 0, "SKIPPED", null));
        stubRun("COMPLETED");
        stubAgent(defaultConfig(), null);
        stubReport(finding("P1", "VERIFIED", "RESOLVED"), finding("P0", "UNVERIFIED", "RESOLVED"), finding("P1", "VERIFIED", "OPEN"));

        notifier.notifyCompletion("run-1");

        // 只有“已核实且判定已解决”的发恢复通知；未核实的已解决不发；未解决的照常走路由
        verify(routing, times(1)).recover(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P1-VERIFIED-RESOLVED".equals(node.path("key").asText())));
        verify(routing, times(1)).alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P1-VERIFIED-OPEN".equals(node.path("key").asText())), isNull());
    }

    @Test
    void routingFailureIsAuditedAndDoesNotBreakTheEmployeeNotice() {
        var routing = routingEnabled();
        when(routing.covers("BL000001", "PROD", "P1")).thenReturn(true);
        when(routing.covers("BL000001", "PROD", "P0")).thenReturn(false);
        when(routing.alert(eq("run-1"), eq("巡检助手"), eq("BL000001"), eq("PROD"),
                argThat(node -> "f-P1-VERIFIED-OPEN".equals(node.path("key").asText())), isNull()))
                .thenThrow(new IllegalStateException("策略表不可用"));
        stubRun("COMPLETED");
        stubAgent(withAlerts("P1", List.of("INBOX")), null);
        stubReport(finding("P1", "VERIFIED", "OPEN"), finding("P0", "VERIFIED", "OPEN"));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("alice", "Alice", "保费分期")));

        assertDoesNotThrow(() -> notifier.notifyCompletion("run-1"));

        verify(mapper).insertAudit(anyString(), eq("RUN"), eq("run-1"), eq("PATROL_ROUTE_FAILED"), eq("agent-runtime"),
                contains("策略表不可用"), any());
        verify(notifications).createSystemNotification(eq("alice"), eq("AGENT_PATROL"), anyString(), contains("【P0】"),
                eq("BL000001"), eq("PROD"), eq("AGENT_RUN:run-1"));
        verify(mapper).insertEvent(any(AgentEventEntity.class));
    }

    @Test
    void disabledRoutingNeverTouchesTheRouter() {
        var routing = mock(cn.aslight.workhub.service.ops.PatrolAlertRouting.class);
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "patrolRouting", routing);
        stubRun("COMPLETED");
        stubAgent(withAlerts("P2", List.of("INBOX")), null);
        stubReport(finding("P1", "VERIFIED", "RESOLVED"), finding("P2", "VERIFIED", "OPEN"));
        when(users.findBusinessLineMembers("BL000001")).thenReturn(List.of(new UserOptionResponse("alice", "Alice", "保费分期")));

        notifier.notifyCompletion("run-1");

        verify(routing, never()).covers(anyString(), anyString(), anyString());
        verify(routing, never()).alert(anyString(), anyString(), anyString(), anyString(), any(), any());
        verify(routing, never()).recover(anyString(), anyString(), anyString(), anyString(), any());
        verify(notifications).createSystemNotification(eq("alice"), eq("AGENT_PATROL"), anyString(), contains("【P2】"),
                eq("BL000001"), eq("PROD"), eq("AGENT_RUN:run-1"));
    }

    private cn.aslight.workhub.service.ops.PatrolAlertRouting routingEnabled() {
        var routing = mock(cn.aslight.workhub.service.ops.PatrolAlertRouting.class);
        when(routing.enabled()).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "patrolRouting", routing);
        return routing;
    }

    /** 兼容构造器（无预警字段）等价 P0+站内信，代表存量数字员工。 */
    private AgentConfiguration defaultConfig() {
        return new AgentConfiguration("巡检助手", "职责", 1L, null, List.of(scope), 30, 1800, 1);
    }

    private AgentConfiguration withAlerts(String level, List<String> channels) {
        return new AgentConfiguration("巡检助手", "职责", 1L, null, List.of(scope), 30, 1800, 1, level, channels);
    }

    private String encryptedWebhook(String webhookUrl) {
        return AgentWorkbenchService.WEBHOOK_CIPHER_PREFIX + crypto.encrypt(webhookUrl);
    }

    private static tools.jackson.databind.node.ObjectNode finding(String severity, String verification, String disposition) {
        var finding = new ObjectMapper().createObjectNode();
        finding.put("key", "f-" + severity + "-" + verification + "-" + disposition).put("title", "修复采集")
                .put("severity", severity).put("verificationStatus", verification).put("disposition", disposition)
                .put("analysis", "根因").put("recommendation", "建议");
        return finding;
    }

    private void stubRun(String status) {
        var created = LocalDateTime.of(2026, 11, 12, 8, 0);
        when(mapper.findRun(anyString())).thenReturn(new AgentRunEntity("run-1", "agent-1", "trigger", "admin",
                "{}", json.writeValueAsString(new AgentRunSpec("巡检保费分期的监测", List.of(scope))), "{}", status, 1, 0, false,
                null, null, null, "结论", null, 0, created, created, "conversation", "message", null));
    }

    private void stubAgent(AgentConfiguration config, String storedWebhook) {
        var created = LocalDateTime.of(2026, 11, 12, 8, 0);
        when(mapper.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "巡检助手",
                json.writeValueAsString(config), true, "admin", 0, created, created, "MANUAL", null, "Asia/Shanghai", "RUN_ONCE",
                false, null, null, null, 0, storedWebhook));
    }

    private void stubReport(tools.jackson.databind.node.ObjectNode... findings) {
        var report = json.createObjectNode();
        report.put("title", "巡检").put("reportType", "INSPECTION");
        var items = report.putArray("findings");
        for (var finding : findings) items.add(finding);
        when(reports.findings(anyString())).thenReturn(report);
    }
}
