package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 巡检通报路由（REQ-8537152e）：策略与值班表用桩，通报状态表走真实 Mapper。
 * 业务线 BL000012 生产环境：P1 策略为站内信 + 企微、静默 24 小时，主值班是 alice。
 */
class PatrolAlertRoutingTest extends PatrolClosedLoopTestBase {
    private static final String LINE = "BL000012";
    private static final String ENV = "PROD";
    private final NotifyPolicyService policies = mock(NotifyPolicyService.class);
    private final OncallRosterService roster = mock(OncallRosterService.class);
    private final PatrolNoticeSender sender = mock(PatrolNoticeSender.class);
    private final UserMapper users = mock(UserMapper.class);
    private final JsonNode finding = new ObjectMapper().readTree("""
            {"key":"F1","signature":"sig-elk","severity":"P1","title":"ELK 错误日志激增",
             "disposition":"OPEN","verificationStatus":"VERIFIED","analysis":"连接池耗尽","recommendation":"扩容连接池"}
            """);
    private PatrolAlertRouting routing;

    @BeforeEach
    void setUpRouting() {
        when(policies.resolve(eq(LINE), anyString(), eq("P1"))).thenReturn(policy(List.of("INBOX", "WECOM"), 24));
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("alice"));
        when(users.findActiveUsers()).thenReturn(List.of(
                new UserOptionResponse("alice", "Alice", LINE), new UserOptionResponse("bob", "Bob", LINE),
                new UserOptionResponse("carol", "Carol", LINE)));
        when(sender.send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(new PatrolNoticeSender.Outcome(1, "SENT"));
        routing = new PatrolAlertRouting(switches(true, true), policies, roster, stateMapper, sender, users, clock);
    }

    @Test
    void coversFollowsTheSwitchAndThePolicy() {
        assertTrue(routing.covers(LINE, ENV, "P1"));
        assertTrue(routing.covers(LINE, "prod", "p1"), "环境与级别大小写不敏感");
        assertFalse(routing.covers(LINE, ENV, "P2"), "没有策略的级别不走路由");
        assertFalse(routing.covers(null, ENV, "P1"));

        var disabled = new PatrolAlertRouting(switches(false, true), policies, roster, stateMapper, sender, users, clock);
        assertFalse(disabled.enabled());
        assertFalse(disabled.covers(LINE, ENV, "P1"), "开关关闭时全部走员工原有预警配置");
    }

    @Test
    void firstAlertGoesToThePrimaryOncallThroughThePolicyChannelsAndRecordsState() {
        var result = routing.alert("run-1", "巡检助手", LINE, ENV, finding);

        assertTrue(result.sent());
        assertEquals(1, result.inboxRecipients());
        assertEquals("SENT", result.wecom());
        verify(sender).send(eq("[巡检通报]【P1】ELK 错误日志激增"), eq("""
                数字员工「巡检助手」巡检发现：
                【P1】ELK 错误日志激增
                分析：连接池耗尽
                建议：扩容连接池
                业务线：BL000012  环境：PROD"""),
                eq(List.of("alice")), eq(List.of("INBOX", "WECOM")), eq(LINE), eq(ENV), eq("PATROL_ALERT:BL000012:PROD:sig-elk:run-1"));

        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals("P1", state.getSeverity());
        assertEquals(1, state.getAlertCount());
        assertEquals(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime(), state.getFirstAlertedAt());
        assertEquals(state.getFirstAlertedAt(), state.getLastAlertedAt());
        assertNull(state.getResolvedAt());
    }

    @Test
    void p2AndMissingOncallFallBackToLineMembersThenAdmin() {
        when(policies.resolve(LINE, ENV, "P2")).thenReturn(policy(List.of("INBOX"), 24));
        when(users.findBusinessLineMembers(LINE)).thenReturn(List.of(new UserOptionResponse("bob", "Bob", "x"), new UserOptionResponse("carol", "Carol", "x")));
        routing.alert("run-1", "巡检助手", LINE, ENV, severe("P2"));
        verify(sender).send(anyString(), anyString(), eq(List.of("bob", "carol")), eq(List.of("INBOX")), anyString(), anyString(), anyString());
        verify(roster, never()).resolve(anyString(), anyString(), eq(OncallRole.PRIMARY));

        // P1 但主值班没人配：退回业务线成员；业务线也没人：退回系统管理员
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of());
        when(users.findBusinessLineMembers(LINE)).thenReturn(List.of());
        routing.alert("run-2", "巡检助手", LINE, ENV, finding);
        verify(sender).send(anyString(), anyString(), eq(List.of("admin")), anyList(), anyString(), anyString(), anyString());
    }

    @Test
    void staysSilentInsideTheSuppressWindowAndReportsAgainAfterIt() {
        when(policies.resolve(LINE, ENV, "P1")).thenReturn(policy(List.of("INBOX", "WECOM"), 24));
        assertTrue(routing.alert("run-1", "巡检助手", LINE, ENV, finding).sent());

        clock.advance(23 * 3600L);
        var silent = routing.alert("run-2", "巡检助手", LINE, ENV, finding);

        assertFalse(silent.sent());
        assertEquals("SKIPPED", silent.wecom());
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());

        clock.advance(2 * 3600L);
        assertTrue(routing.alert("run-3", "巡检助手", LINE, ENV, finding).sent(), "过了静默期再次通报");
        verify(sender).send(eq("[巡检通报]【P1】ELK 错误日志激增"), eq("""
                数字员工「巡检助手」巡检发现：
                【P1】ELK 错误日志激增
                分析：连接池耗尽
                建议：扩容连接池
                业务线：BL000012  环境：PROD
                该问题此前已通报 1 次，最近一次通报：2026-12-19T02:00（UTC）"""),
                anyList(), anyList(), anyString(), anyString(), eq("PATROL_ALERT:BL000012:PROD:sig-elk:run-3"));

        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals(2, state.getAlertCount());
        assertEquals(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime(), state.getLastAlertedAt());
    }

    @Test
    void severityRiseAlertsImmediatelyAndIsRemembered() {
        when(policies.resolve(LINE, ENV, "P2")).thenReturn(policy(List.of("INBOX"), 24));
        routing.alert("run-1", "巡检助手", LINE, ENV, severe("P2"));
        clock.advance(3600L);
        assertFalse(routing.alert("run-2", "巡检助手", LINE, ENV, severe("P2")).sent(), "同级在静默期内");

        assertTrue(routing.alert("run-3", "巡检助手", LINE, ENV, finding).sent(), "级别上升不受静默期限制");

        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals("P1", state.getSeverity());
        assertEquals(2, state.getAlertCount());
    }

    @Test
    void inactiveOncallUsersAreSkippedAndTheFallbackIsReportedForAudit() {
        // 值班表里有 alice 和已停用的 ghost：只发给 alice，原因带回给调用方写审计
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("alice", "ghost", "gone"));
        var partial = routing.alert("run-1", "巡检助手", LINE, ENV, finding);
        assertTrue(partial.sent());
        verify(sender).send(anyString(), anyString(), eq(List.of("alice")), anyList(), anyString(), anyString(), anyString());
        assertEquals("部分值班人不是平台启用的用户，已跳过：ghost、gone", partial.note());

        // 值班人全都不在了：退回业务线成员（先过静默期，否则同一问题不会再次通报）
        clock.advance(25 * 3600L);
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("ghost"));
        when(users.findBusinessLineMembers(LINE)).thenReturn(List.of(new UserOptionResponse("bob", "Bob", LINE)));
        var fallback = routing.alert("run-2", "巡检助手", LINE, ENV, finding);
        verify(sender).send(anyString(), anyString(), eq(List.of("bob")), anyList(), anyString(), anyString(), anyString());
        assertEquals("值班人不是平台启用的用户，已退回业务线成员：ghost", fallback.note());

        // 按值班表正常解析时没有说明；P2 本来就发给业务线成员，也没有说明
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("alice"));
        assertNull(routing.resolveRecipients(LINE, ENV, "P1").note());
        assertNull(routing.resolveRecipients(LINE, ENV, "P2").note());
    }

    @Test
    void blankSuppressHoursUsesTheConfiguredDefault() {
        when(policies.resolve(LINE, ENV, "P1")).thenReturn(policy(List.of("INBOX"), null));
        assertFalse(routing.covers(LINE, ENV, "P2"), "sanity");
        routing.alert("run-1", "巡检助手", LINE, ENV, finding);
        clock.advance(23 * 3600L);
        assertFalse(routing.alert("run-2", "巡检助手", LINE, ENV, finding).sent(), "未填静默小时数时按默认 24 小时");
        clock.advance(3600L);
        assertTrue(routing.alert("run-3", "巡检助手", LINE, ENV, finding).sent());
    }

    @Test
    void levelWithoutPolicyIsNeitherSentNorRecorded() {
        var result = routing.alert("run-1", "巡检助手", LINE, ENV, severe("P2"));

        assertFalse(result.sent());
        assertEquals(0, result.inboxRecipients());
        assertEquals("SKIPPED", result.wecom());
        verify(sender, never()).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        assertNull(stateMapper.find(LINE, ENV, "sig-elk"));
    }

    @Test
    void recoverNotifiesOnceThenAReappearanceAlertsAgain() {
        routing.alert("run-1", "巡检助手", LINE, ENV, finding);

        assertTrue(routing.recover("run-2", "巡检助手", LINE, ENV, resolved(), now()), "通报过且未恢复：发一次恢复通知");
        verify(sender, times(2)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        verify(sender).send(eq("[巡检恢复]【P1】ELK 错误日志激增"), eq("""
                数字员工「巡检助手」最新一轮巡检判定以下问题已解决：
                【P1】ELK 错误日志激增
                首次通报：2026-12-19T02:00（UTC）；累计通报 1 次"""),
                eq(List.of("alice")), eq(List.of("INBOX", "WECOM")), eq(LINE), eq(ENV), eq("PATROL_RECOVERED:BL000012:PROD:sig-elk:run-2"));
        assertEquals(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime(), stateMapper.find(LINE, ENV, "sig-elk").getResolvedAt());

        assertFalse(routing.recover("run-3", "巡检助手", LINE, ENV, resolved(), now()), "同一问题只恢复通知一次");
        verify(sender, times(2)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());

        // 恢复后同一问题再次出现：即使还在静默期内也立即重新通报
        assertTrue(routing.alert("run-4", "巡检助手", LINE, ENV, finding).sent());
        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals(2, state.getAlertCount());
        assertNull(state.getResolvedAt(), "重新进入通报中");
        assertTrue(routing.recover("run-5", "巡检助手", LINE, ENV, resolved(), now()));
    }

    @Test
    void recoverIgnoresUnknownOrDisabledProblemsQuietly() {
        assertFalse(routing.recover("run-1", "巡检助手", LINE, ENV, resolved(), now()));
        assertFalse(routing.recover("run-1", "巡检助手", "BL000013", ENV, resolved(), now()));
        verifyNoSend();

        routing.alert("run-1", "巡检助手", LINE, ENV, finding);
        when(policies.resolve(LINE, ENV, "P1")).thenReturn(null);
        clock.advance(60);
        assertFalse(routing.recover("run-2", "巡检助手", LINE, ENV, resolved(), now()), "策略被删后不再发恢复通知，但仍记为已恢复");
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        assertEquals(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime(), stateMapper.find(LINE, ENV, "sig-elk").getResolvedAt());
    }

    @Test
    void missingSignatureEnvironmentOrLevelNeverFallsBack() {
        when(policies.resolve(LINE, ENV, "P2")).thenReturn(policy(List.of("INBOX"), 24));
        var noSignature = ((tools.jackson.databind.node.ObjectNode) finding.deepCopy()).put("signature", " ");
        assertFalse(routing.alert("run-1", "巡检助手", LINE, ENV, noSignature).sent());
        assertFalse(routing.alert("run-2", "巡检助手", LINE, " ", finding).sent());
        assertFalse(routing.alert("run-3", "巡检助手", LINE, ENV, severe("UNASSESSED")).sent());
        assertFalse(routing.covers(LINE, ENV, "UNASSESSED"));
        verifyNoSend();
    }

    @Test
    void earlierRecoveryAndLaterLowerLevelDoNotOverwriteAnActiveAlert() {
        when(policies.resolve(LINE, ENV, "P2")).thenReturn(policy(List.of("INBOX"), 24));
        assertTrue(routing.alert("run-1", "巡检助手", LINE, ENV, finding).sent());
        assertFalse(routing.recover("run-2", "巡检助手", LINE, ENV, resolved(), now().minusSeconds(1)));
        clock.advance(25 * 3600L);
        assertFalse(routing.alert("run-3", "巡检助手", LINE, ENV, severe("P2")).sent());
        assertEquals("P1", stateMapper.find(LINE, ENV, "sig-elk").getSeverity());
        assertNull(stateMapper.find(LINE, ENV, "sig-elk").getResolvedAt());
    }

    @Test
    void totalChannelFailureDoesNotStartTheSilenceWindow() {
        when(sender.send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(new PatrolNoticeSender.Outcome(0, "FAILED"), new PatrolNoticeSender.Outcome(1, "SENT"));
        assertFalse(routing.alert("run-1", "巡检助手", LINE, ENV, finding).sent());
        assertNull(stateMapper.find(LINE, ENV, "sig-elk"));
        assertTrue(routing.alert("run-2", "巡检助手", LINE, ENV, finding).sent());
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private void verifyNoSend() {
        verify(sender, never()).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
    }

    private JsonNode severe(String severity) {
        return ((tools.jackson.databind.node.ObjectNode) finding.deepCopy()).put("severity", severity);
    }

    private JsonNode resolved() {
        return ((tools.jackson.databind.node.ObjectNode) finding.deepCopy()).put("disposition", "RESOLVED");
    }

    private static NotifyPolicyEntity policy(List<String> channels, Integer suppressHours) {
        var policy = new NotifyPolicyEntity();
        policy.setChannels(String.join(",", channels));
        policy.setSuppressHours(suppressHours);
        return policy;
    }

    @Test
    void theAlertWritesTheBusinessLineAsNameAndCodeWhileTheDedupeKeyKeepsTheCode() {
        routing.setBusinessLineNames(BusinessLineNames.fixed(Map.of(LINE, "测试业务线")));

        routing.alert("run-1", "巡检助手", LINE, ENV, finding);

        verify(sender).send(anyString(), contains("业务线：测试业务线（BL000012）  环境：PROD"), eq(List.of("alice")), anyList(), eq(LINE),
                eq(ENV), eq("PATROL_ALERT:BL000012:PROD:sig-elk:run-1"));
    }
}
