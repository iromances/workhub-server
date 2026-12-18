package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.model.ticket.IterationTicketAiTriggerRequest;
import cn.aslight.workhub.model.ticket.IterationTicketTransitionRequest;
import cn.aslight.workhub.service.agent.AgentDeliveryVerificationService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * WorkHub #319，R6 审查所见问题的预期行为。每次使用全新的本机合成库。
 * 沿用原测试夹具，运行态合成库须预置兼容表和协作增量。
 * 不读取项目连接配置，不连接业务对端，不调用模型，不执行压测。
 */
@EnabledIfEnvironmentVariable(named = "WH319_MYSQL", matches = "isolated")
@EnabledIfEnvironmentVariable(named = "WH319_RUNTIME", matches = "isolated")
@Timeout(90)
class R6ReviewRegressionTest {
    private static void requireLocal(DriverManagerDataSource source, String schema) {
        String expected = "jdbc:mysql://127.0.0.1:33319/" + schema
                + "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC";
        assertEquals(expected, source.getUrl(), "仅使用 R6 预置的本机测试数据源");
        assertEquals("synthetic319", source.getUsername());
        assertNotNull(System.getenv("WH319_DB_PASSWORD"), "缺少合成账号的临时口令");
    }

    @BeforeAll static void prepareDatabase(@TempDir Path migrations) throws Exception {
        requireLocal(CollaborationMysqlTest.source, "wh319_stage");
        CollaborationMysqlTest.migrate(migrations);
    }

    @Test
    void forbiddenAssistanceStaysForbiddenWhenPolicyEnforcementIsOff() {
        var t = new CollaborationMysqlTest();
        requireLocal(CollaborationMysqlTest.source, "wh319_stage");
        t.prepare();
        var parent = t.items.create(t.lead, t.request()).id();
        var dev = t.makeTeam("DEVELOPMENT");
        var rule = new Governance.Rule(id(), 0L, t.team, t.scope, "ASSIST", -1, t.now.plusSeconds(3600));
        new Governance(t.cmd, t.acl).publish(t.lead, rule);
        var request = new TeamHandoff.Request(id(), 1L, dev, "合成核查", t.now.plusSeconds(900), List.of("demo"));
        var original = new TeamHandoff(t.cmd, t.acl);
        original.items = t.items;
        assertEquals(403, assertThrows(Rejected.class, () -> original.request(t.lead, parent, request)).status);

        var commands = new CollaborationCommands(t.db, new CollaborationSwitches(true, true, true, true, false),
                t.json, new DataSourceTransactionManager(CollaborationMysqlTest.source), Clock.fixed(t.now, ZoneOffset.UTC));
        var acl = new CollaborationAccess(t.access, t.agents, commands);
        var off = new TeamHandoff(commands, acl);
        off.items = new PatrolItems(commands, acl);
        var refusal = assertThrows(Rejected.class, () -> off.request(t.lead, parent, request));
        assertTrue(Set.of(403, 409, 503).contains(refusal.status));
        assertEquals(0, t.db.count("select count(*) from pm_collab_assist where item_id=?", parent));
        assertEquals(0, t.db.count("select count(*) from pm_collab_item where parent_id=?", parent));
    }

    @Test
    void assistanceIsRecheckedOnAcceptanceAndUnmanagedPilotStillWorks() {
        var t = new CollaborationMysqlTest();
        t.prepare();
        var parent = t.items.create(t.lead, t.request()).id();
        String target = t.makeTeam("DEVELOPMENT");
        var request = new TeamHandoff.Request(id(), 1L, target, "合成核查", t.now.plusSeconds(900), List.of("repo"));
        var original = new TeamHandoff(t.cmd, t.acl);
        original.items = t.items;
        assertThrows(Rejected.class, () -> original.request(t.lead, parent, request));
        var pending = t.approvedHelp(original, parent, request);
        var accept = new Action(id(), 1L, "承接", "worker", t.now.plusSeconds(900), null, null, "ACCEPT", null);
        var commands = new CollaborationCommands(t.db, new CollaborationSwitches(true, true, true, true, false),
                t.json, new DataSourceTransactionManager(CollaborationMysqlTest.source), Clock.fixed(t.now, ZoneOffset.UTC));
        var acl = new CollaborationAccess(t.access, t.agents, commands);
        var off = new TeamHandoff(commands, acl);
        off.items = new PatrolItems(commands, acl);
        assertThrows(Rejected.class, () -> off.decide(t.lead, pending.id(), accept));
        new Governance(t.cmd, t.acl).publish(t.lead, new Governance.Rule(id(), 1L, t.team, t.scope, "ASSIST", 1, t.now.plusSeconds(1800)));
        assertThrows(Rejected.class, () -> original.decide(t.lead, pending.id(), accept));
        t.db.db.update("update pm_collab_policy set valid_until=? where team_id=?", t.cmd.now(), t.team);
        assertThrows(Rejected.class, () -> original.decide(t.lead, pending.id(), accept));
        assertEquals(0, t.db.count("select count(*) from pm_collab_item where parent_id=?", parent));

        t.team = t.makeTeam("INSPECTION");
        String pilot = off.items.create(t.lead, t.request()).id();
        var legacy = off.request(t.lead, pilot, new TeamHandoff.Request(id(), 1L, target, "旧申请", t.now.plusSeconds(900)));
        t.db.db.update("update pm_collab_assist set policy_version=null where id=?", legacy.id());
        assertThrows(Rejected.class, () -> off.decide(t.lead, legacy.id(), accept));
        var decline = new Action(id(), 1L, "重新发起", null, null, null, null, "DECLINE", null);
        assertEquals("DECLINE", off.decide(t.lead, legacy.id(), decline).status());
        var next = off.request(t.lead, pilot, new TeamHandoff.Request(id(), 2L, target, "新申请", t.now.plusSeconds(900)));
        assertEquals(1,t.db.db.update("""
                update pm_collab_grant_scope set valid_until=? where team_id=? and subject_type='USER' and subject_id=?
                and action_code='ASSIST' and line_code='A' and env_code='TEST'
                """, t.cmd.now(), t.team, t.lead.user()));
        assertThrows(Rejected.class, () -> off.decide(t.lead, next.id(), accept));
        assertEquals(0,t.db.count("select count(*) from pm_collab_item where parent_id=?",pilot));
        t.db.db.update("""
                update pm_collab_grant_scope set valid_until=? where team_id=? and subject_type='USER' and subject_id=?
                and action_code='ASSIST' and line_code='A' and env_code='TEST'
                """, t.cmd.now().plusMinutes(60), t.team, t.lead.user());
        assertEquals("ACCEPT", off.decide(t.lead, next.id(), accept).status());
        assertEquals(1, t.db.count("select count(*) from pm_collab_item where parent_id=?", pilot));
    }

    @Test
    void canceledPlannedWindowMustNotEnqueueWork(TestInfo info) {
        var t = new PatrolRuntimeMysqlTest();
        requireLocal(t.source, "wh319_runtime");
        t.setup(info);
        // 夹具的原游标与每小时整点的 CRON 保持一致。
        var trigger = t.end.truncatedTo(java.time.temporal.ChronoUnit.HOURS).plusSeconds(7200);
        t.db.db.update("""
                update pm_agent_definition set schedule_mode='CRON',cron_expression='0 0 * * * *',schedule_enabled=1,
                next_run_at=?,schedule_instruction='synthetic',schedule_version=1 where id=?
                """, utc(trigger), t.worker);
        var plans = new PatrolPlans(t.cmd, t.acl, t.items);
        var plan = plans.save(t.actor, null, new PlanInput(id(), null, t.team, t.worker, t.scope, List.of("checks-1"),
                "Asia/Shanghai", 60, true, t.end, 1L));
        var key = t.db.value("""
                select i.id from pm_collab_due d join pm_collab_item i on i.due_id=d.id
                where d.plan_id=? order by d.trigger_at limit 1
                """, plan.id());
        var cancel = new Action(id(), t.db.item(key, false).version(), "合成取消", null, null, null, null, null, null);
        assertEquals("CANCELED", t.items.act(t.actor, key, "cancel", cancel).status());
        assertTrue(t.cmd.transaction(() -> plans.claim(t.mapper.findAgent(t.worker), false, utc(trigger))),
                "该窗口由协作调度消费，避免回落到旧调度");
        var item = t.db.item(key, false);
        assertTrue(item.closed());
        assertEquals("CANCELED", item.status());
        t.execution.tick();
        assertEquals("CANCELED", t.db.item(key, false).status());
        assertEquals(0, t.db.count("select count(*) from pm_collab_attempt where item_id=?", key));
        assertEquals(0, t.db.count("select count(*) from pm_collab_outbox where item_id=? and event_type='ITEM_ASSIGNED'", key));
        assertEquals("CANCELED", t.db.value("select state from pm_collab_due where id=?", item.dueId()));
        assertThrows(Rejected.class, () -> t.cmd.transaction(() -> {
            t.items.queue(item, t.actor, t.worker, item.dueAt(), "失效重放", id());
            return null;
        }));
        var next = utc(trigger.plusSeconds(3600));
        t.db.db.update("update pm_agent_definition set next_run_at=? where id=?", next, t.worker);
        assertTrue(t.cmd.transaction(() -> plans.claim(t.mapper.findAgent(t.worker), false, next)));
        assertEquals(1, t.db.count("""
                select count(*) from pm_collab_attempt a join pm_collab_item i on i.id=a.item_id
                join pm_collab_due d on d.id=i.due_id where d.plan_id=? and d.state='CLAIMED' and d.trigger_at=?
                """, plan.id(), next));
        assertEquals(0, t.db.count("select count(*) from pm_collab_attempt where item_id=?", key));
        var following=t.db.value("select id from pm_collab_item where team_id=? and attempt_id is not null", t.team);
        t.items.act(t.actor, following, "cancel", new Action(id(), t.db.item(following, false).version(),
                "合成测试清理", null, null, null, null, null, null));
    }

    @Test
    void lastCanceledWindowDoesNotFallBackOrReopenUnderConcurrentClaim() throws Exception {
        var t = new CollaborationMysqlTest();
        t.executorAlias = id();
        t.prepare();
        var agent = t.agents.findAgent(t.executorAlias);
        var plans = new PatrolPlans(t.cmd, t.acl, t.items);
        var plan = plans.save(t.lead, null, new PlanInput(id(), null, t.team, t.executorAlias, t.scope,
                List.of("A"), "Asia/Shanghai", 60, true, t.now, 1L));
        var windows = t.db.list(Item.class, "select * from pm_collab_item where team_id=? order by window_to limit 3", t.team);
        var second = windows.get(1);
        t.items.act(t.lead, second.id(), "cancel", new Action(id(), second.version(), "提前取消", null, null, null, null, null, null));
        // 模拟 R6 已关闭事项残留的 PLANNED 应交记录。
        t.db.db.update("update pm_collab_due set state='PLANNED' where id=?", second.dueId());
        assertTrue(t.cmd.transaction(() -> plans.claim(agent, false, second.windowTo())));
        assertEquals("MISSED", t.db.value("select state from pm_collab_due where id=?", windows.getFirst().dueId()));
        assertEquals("CANCELED", t.db.value("select state from pm_collab_due where id=?", second.dueId()));
        assertEquals(0, t.db.count("select count(*) from pm_collab_item where team_id=? and attempt_id is not null", t.team));

        var third = windows.get(2);
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var claim = pool.submit(() -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return t.cmd.transaction(() -> plans.claim(agent, false, third.windowTo()));
            });
            var cancel = pool.submit(() -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                try {
                    t.items.act(t.lead, third.id(), "cancel", new Action(id(), third.version(), "取消本窗", null, null, null, null, null, null));
                    return true;
                } catch (Rejected stale) {
                    assertEquals(409, stale.status);
                    return false;
                }
            });
            assertTrue(claim.get());
            if (cancel.get()) {
                assertEquals("CANCELED", t.db.value("select state from pm_collab_due where id=?", third.dueId()));
                assertEquals(0, t.db.count("select count(*) from pm_collab_attempt where item_id=?", third.id()));
            } else {
                assertEquals(1, t.db.count("select count(*) from pm_collab_attempt where item_id=?", third.id()));
                t.items.act(t.lead, third.id(), "cancel", new Action(id(), t.db.item(third.id(), false).version(),
                        "认领后撤销", null, null, null, null, null, null));
            }
        }
        assertTrue(t.db.item(third.id(), false).closed());
        assertEquals(0, t.db.count("select count(*) from pm_collab_attempt where item_id=? and finished_at is null", third.id()));
        assertEquals(0, t.db.count("select count(*) from pm_collab_run_link where item_id=?", third.id()));
        assertEquals(1, t.db.count("select count(*) from pm_collab_plan where id=? and enabled=true",plan.id()));
    }

    @Test
    void freezingEvidenceLeavesTheReviewPending() {
        var t = new CollaborationMysqlTest();
        requireLocal(CollaborationMysqlTest.source, "wh319_stage");
        t.prepare();
        var key = t.items.create(t.lead, t.request()).id();
        var art = t.deliver(key, true);
        var inbox = new CollaborationInbox(t.cmd, t.acl);
        var pending = "select count(*) from pm_collab_inbox where item_id=? and event_type='ARTIFACT_READY' and handled_at is null";
        inbox.drain();
        assertEquals(1, t.db.count(pending, key));
        var freeze = new Action(id(), t.db.item(key, false).version(), "保留证据", null, null, null, null, "FREEZE", null);
        t.items.hold(t.lead, key, freeze);
        inbox.drain();
        assertEquals(art.id(), t.db.item(key, false).activeArtifactId());
        assertEquals("PENDING", t.db.item(key, false).reviewState());
        assertEquals(0, t.db.count("select count(*) from pm_collab_review where item_id=?", key));
        assertEquals(1, t.db.count(pending, key));
        var notice = inbox.list(t.lead, 1, 20, true, true).items().stream()
                .filter(row -> "ARTIFACT_READY".equals(row.get("eventType")) && key.equals(row.get("itemId"))).findFirst().orElseThrow();
        String noticeId = (String) notice.get("id");
        var read = new CollaborationInbox.Read(id(), (Long) notice.get("version"));
        assertThrows(Rejected.class, () -> inbox.read(Subject.human("alpha"), noticeId, read));
        assertEquals(inbox.read(t.lead, noticeId, read), inbox.read(t.lead, noticeId, read));
        t.items.hold(t.lead, key, new Action(id(), t.db.item(key, false).version(), "解冻", null, null, null, null, "RELEASE", null));
        t.db.db.update("update pm_collab_outbox set delivered_at=null where item_id=?", key);
        inbox.drain();
        assertEquals(1, t.db.count(pending, key));
        assertEquals(1, t.db.count("select count(*) from pm_collab_inbox where id=? and read_at is not null and version=2", noticeId));
        t.items.act(t.lead, key, "reviews", t.review(art, "ACCEPT"));
        inbox.drain();
        inbox.drain();
        assertEquals(0, t.db.count(pending, key));
        assertEquals(1, t.db.count("select count(*) from pm_collab_inbox where id=? and handled_at is not null and version=3", noticeId));
        t.db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and subject_id=? and action_code='REVIEW'",
                t.cmd.now(), t.team, t.lead.user());
        assertTrue(inbox.list(t.lead, 1, 20).items().stream().noneMatch(row -> noticeId.equals(row.get("id"))));
        assertThrows(Rejected.class, () -> inbox.read(t.lead, noticeId, read));
    }

    @Test
    void employeeCanOnlyReadCurrentAssignmentWhileDelegationIsValid(TestInfo info) throws Exception {
        var t = new PatrolRuntimeMysqlTest();
        requireLocal(t.source, "wh319_runtime");
        t.setup(info);
        t.db.db.update("update pm_collab_team set auto_review=false where id=?", t.team);
        t.db.db.update("""
                insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
                values(?,1,'AGENT',?,'A','TEST','VIEW',?)
                """, t.team, t.worker, t.cmd.now().plusDays(1));
        var old = t.items.create(t.actor, new NewItem(id(), null, t.team, "SPECIAL_INSPECTION", t.scope,
                new Window(t.start, t.end), t.worker, t.reviewer, "之前的派工", List.of("checks-1"), "NORMAL", t.end.plusSeconds(3600)));
        t.items.act(t.actor, old.id(), "cancel", new Action(id(), old.version(), "撤回", null, null, null, null, null, null));
        var current = t.items.create(t.actor, new NewItem(id(), null, t.team, "SPECIAL_INSPECTION", t.scope,
                new Window(t.start, t.end), t.worker, t.reviewer, "本次派工", List.of("checks-1"), "HIGH", t.end.plusSeconds(3600)));
        t.execution.tick();
        var run = t.cmd.transaction(t.store::claim);
        assertNotNull(run);
        assertTrue(t.execution.start(run));
        var tools = t.execution.tools;
        String token = run.toolToken();
        assertEquals(Set.of("list_collaboration_inbox", "mark_collaboration_notice_read"), tools.visible(token));
        assertTrue(CollaborationTools.writes("mark_collaboration_notice_read"));
        assertFalse(CollaborationTools.writes("list_collaboration_inbox"));
        var query = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("recipient", "user/" + t.actor.user());
        var inbox = (Page<?>) tools.call(token, "list_collaboration_inbox", query);
        assertEquals(1, inbox.total());
        var row = (Map<?,?>) inbox.items().getFirst();
        assertEquals(current.id(), row.get("itemId"));
        assertEquals("ITEM_ASSIGNED", row.get("eventType"));
        String other = t.db.value("select id from pm_collab_inbox where item_id=? and event_type='ITEM_ASSIGNED'", old.id());
        assertNotNull(other);
        var mark = query.objectNode().put("id", other)
                .put("command", t.cmd.encode(new CollaborationInbox.Read(id(), (Long) row.get("version"))));
        assertEquals(404, assertThrows(Rejected.class, () -> tools.call(token, "mark_collaboration_notice_read", mark)).status);
        mark.put("id", row.get("id").toString());
        assertEquals("READ", ((Result) tools.call(token, "mark_collaboration_notice_read", mark)).status());
        assertThrows(Rejected.class, () -> tools.call(token, "list_collaboration_items", query));
        assertEquals(1, t.db.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and subject_id=? and action_code='VIEW'",
                t.cmd.now(), t.team, t.worker));
        assertTrue(tools.visible(token).isEmpty());
        assertThrows(Rejected.class, () -> tools.call(token, "mark_collaboration_notice_read", mark));
        assertThrows(Rejected.class, () -> tools.call(token, "list_collaboration_inbox", query));
        t.execution.submit(run, run.ownerToken(), t.report(true));
        t.cmd.transaction(() -> { t.store.finishChat(run.id(), run.ownerToken(), "完成", null, null, null); return null; });
        t.cmd.transaction(() -> { t.hooks.afterTurn(run.id()); return null; });
        new CollaborationInbox(t.cmd, t.acl).drain();
        assertEquals(1, t.db.count("select count(*) from pm_collab_inbox where id=? and read_at is not null and handled_at is not null", row.get("id")));
    }

    @Test
    void specialInspectionsDispatchByPriorityThenCreationTime() {
        var t = new CollaborationMysqlTest();
        t.prepare();
        var dispatcher = new PatrolExecution(t.cmd, t.acl, t.agents, null, null, new PatrolPlans(t.cmd, t.acl, t.items), t.evidence);
        var keys = new java.util.ArrayList<String>();
        for (String priority : List.of("LOW", "NORMAL", "HIGH", "HIGH")) {
            var input = t.request();
            var result = t.items.create(t.lead, new NewItem(id(), null, t.team, input.kind(), input.scope(), input.window(),
                    t.executorAlias, t.reviewerAlias, "派发顺序", input.requiredChecks(), priority, input.dueAt()));
            t.db.db.update("update pm_collab_attempt set created_at=? where id=?", t.cmd.now().plusSeconds(keys.size()), result.attemptId());
            keys.add(result.id());
            assertEquals(priority, t.queries.detail(t.lead, result.id()).get("priority"));
        }
        assertEquals(List.of(keys.get(2), keys.get(3), keys.get(1), keys.get(0)), dispatcher.dispatchQueue().stream()
                .map(Attempt::itemId).filter(keys::contains).toList());
    }

    @Test
    void sameBaselineCanBeResubmittedAfterReviewReturn(TestInfo info) throws Exception {
        var t = new PatrolRuntimeMysqlTest();
        requireLocal(t.source, "wh319_runtime");
        t.setup(info);
        var parent = t.items.create(t.actor, new NewItem(id(), null, t.team, "SPECIAL_INSPECTION", t.scope,
                new Window(t.start, t.end), t.worker, t.reviewer, "合成核对", List.of("checks-1"), "NORMAL",
                t.end.plusSeconds(3600))).id();
        t.db.db.update("update pm_collab_team set auto_review=false where id=?", t.team);
        t.cycle(false, t.report(true));
        long number = t.ticketMapper.findLatestBySignature("A", t.team).getId();
        var handoff = new TeamHandoff(t.cmd, t.acl);
        handoff.items = t.items;
        var bridge = new TicketBridge(t.cmd, t.acl, handoff, t.mapper, t.ticketMapper, t.reports, t.declarations);
        String employee = id();
        var cfg = new AgentConfiguration(employee, "synthetic", 1L, "synthetic", List.of(t.scope), 2, 60, 1);
        t.mapper.insertAgent(new AgentDefinitionEntity(employee, employee, t.cmd.encode(cfg), true, "synthetic-staff",
                1, t.cmd.now(), t.cmd.now()));
        String child = t.child(handoff, parent, "DEVELOPMENT", employee, List.of("repo1", "repo2"));
        String sha = "a".repeat(40);
        var expected = new TreeMap<String, TicketEvidence.Delivery>();
        expected.put("repo1", new TicketEvidence.Delivery("repo1", "demo", sha, "mr-a", true));
        expected.put("repo2", new TicketEvidence.Delivery("repo2", "demo", "b".repeat(40), "mr-b", true));
        String firstArtifact = null;
        java.time.LocalDateTime firstDelivery = null;
        for (int version = 1; version <= 2; version++) {
            var ticketVersion = t.ticketMapper.findById(number).getVersion();
            if (version == 1) {
                var start = fields("expectedVersion", ticketVersion, "action", "START_DEV", "devAgentId", employee,
                        "autoAiDev", true, "autoAiAcceptance", false, "acceptanceAgentId", employee,
                        "branchName", "demo", "note", "合成服务验证");
                var body = t.json.readValue(t.cmd.encode(start), IterationTicketTransitionRequest.class);
                t.cmd.transaction(() -> t.tickets.transition(number, body, t.actor.user()));
            } else {
                var req = new IterationTicketAiTriggerRequest(ticketVersion, "DEV", employee, "demo", "重验");
                t.cmd.transaction(() -> t.tickets.triggerAiStage(number, req, t.actor.user()));
            }
            var run = t.cmd.transaction(t.store::claim);
            assertNotNull(run);
            assertEquals(employee, run.agentId());
            var doc = (ObjectNode) t.json.readTree(t.report(true));
            ((ObjectNode) doc.path("report")).put("reportType", "CODE_REVIEW");
            t.cmd.transaction(() -> {
                for (var row : expected.values()) {
                    t.store.recordToolEvent(run.id(), "delivery:" + row.repository(), AgentDeliveryVerificationService.EVENT_KIND,
                            fields("status", "VERIFIED", "projectPath", row.repository(), "branch", row.branch(),
                                    "declaredCommit", row.sha(), "headCommit", row.sha(), "mrUrl", row.mr()));
                }
                t.reports.save(run, doc, id());
                t.store.finishChat(run.id(), run.ownerToken(), "合成", null, null, null);
                return null;
            });
            t.cmd.transaction(() -> {
                t.hooks.afterTurn(run.id());
                return null;
            });
            var link = new TicketBridge.Link(id(), t.db.item(child, false).version(), run.id(), Long.toString(number),
                    expected, null, null, Set.of("checks-1"));
            var receipt = bridge.link(t.actor, child, link);
            assertEquals(receipt, bridge.link(t.actor, child, link));
            var item = t.db.item(child, false);
            assertEquals("PENDING", item.reviewState());
            var art = t.db.artifact(item.activeArtifactId());
            assertEquals(version, art.versionNo());
            if (version == 1) {
                firstArtifact = art.id();
                firstDelivery = item.firstDeliveredAt();
                assertNotNull(firstDelivery);
                assertNull(art.previousId());
                var back = new Action(id(), item.version(), "需补充说明", null, t.end.plusSeconds(3600),
                        art.id(), art.versionNo(), "RETURN", List.of("repo1"));
                t.items.act(t.actor, child, "reviews", back);
                assertEquals("RETURNED", t.db.item(child, false).reviewState());
                t.transition(number, "SUBMIT_TEST", sha);
                t.transition(number, "TEST_PASS", sha);
                t.transition(number, "ACCEPT_REJECT", sha);
            } else {
                assertEquals(firstArtifact, art.previousId());
                assertEquals(firstDelivery, item.firstDeliveredAt());
                assertEquals(1, t.db.artifact(firstArtifact).versionNo());
                assertEquals(409, assertThrows(Rejected.class, () -> handoff.bind(child, Long.toString(number),
                        "TICKET_DEV", "f".repeat(64), expected)).status);
                assertEquals(1, t.db.count("select count(*) from pm_collab_handoff where item_id=? and expired_at is null", child));
            }
        }
        assertEquals(2, t.db.count("select count(*) from pm_collab_artifact where item_id=?", child));
    }

    @Test
    void takeoverOwnerCanReconcileAnUnknownTaskWithoutResending(@TempDir Path dir) throws Exception {
        var t = new CollaborationMysqlTest();
        requireLocal(CollaborationMysqlTest.source, "wh319_stage");
        t.prepare();
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + http.getAddress().getPort();
        var config = new HashMap<>(Map.of("base", base, "in", id(), "other", id(), "out", id(), "role", "server"));
        config.put("state", dir.resolve("tasks.json").toString());
        var process = t.launch(config);
        try {
            String endpoint = CollaborationMysqlTest.peerLine(process);
            assertEquals("127.0.0.1", URI.create(endpoint).getHost());
            String peer = id();
            var protocol = new EvidenceProtocol(t.cmd, peer, t.team, "peer-test", URI.create(endpoint));
            t.db.db.update("""
                    insert into pm_collab_peer(id,team_id,endpoint,principal,credential_ref,version,created_at)
                    values(?,?,?,'peer-test','temporary',1,?)
                    """, peer, t.team, endpoint, t.cmd.now());
            protocol.verify(config.get("out"));
            t.db.db.update("update pm_collab_peer set enabled=true where id=?", peer);
            var registry = new PeerRegistry(t.cmd, t.acl);
            http.createContext("/callbacks/", new PeerCallbacks(t.cmd, registry));
            http.start();
            registry.bindings = List.of(new PeerRegistry.Binding() {
                public int callbackPort() { return http.getAddress().getPort(); }
                public String alias() { return "temporary"; }
                public String teamId() { return t.team; }
                public String principal() { return "peer-test"; }
                public URI endpoint() { return URI.create(endpoint); }
                public String token() { return config.get("out"); }
                public Instant validUntil() { return t.now.plusSeconds(600); }
            });
            t.db.db.update("""
                    insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
                    values(?,1,'USER',?,'A','TEST','REMOTE',?)
                    """, t.team, t.lead.user(), t.cmd.now().plusDays(1));
            var dropped = t.items.create(t.lead, new NewItem(id(), null, t.team, "REMOTE_CHECK", t.scope,
                    t.request().window(), "worker", "reviewer", "合成断线", List.of("A"), "NORMAL", t.request().dueAt()));
            String key = dropped.id();
            String attempt = dropped.attemptId();
            var lost = new EvidenceProtocol.Input("check-evidence", "demo-99", List.of("A"), List.of());
            var send = new PeerRegistry.Remote(id(), 1L, peer, null, lost, null);
            var missingReply = assertThrows(Rejected.class, () -> t.approvedRemote(registry, key, "remote-attempts", send));
            assertEquals(503, missingReply.status);
            assertFalse(Thread.currentThread().isInterrupted(), "测试线程中断不能视为模拟断线");
            assertEquals(1, t.db.count("select count(*) from pm_collab_remote_message where item_id=? and direction='OUT' and state='UNKNOWN'", key));
            String candidate = CollaborationMysqlTest.peerLine(process).split(" ")[4];
            assertFalse(candidate.isBlank());
            assertEquals("UNKNOWN", t.db.attempt(attempt, false).status());
            var escalate = new Action(id(), t.db.item(key, false).version(), "合成断线", null, null, null, null, null, null);
            var escalated = t.items.act(t.lead, key, "escalations", escalate);
            var takeover = new Action(id(), escalated.version(), "接手核对", null, null, null, null, null, null);
            var taken = t.items.act(t.lead, key, "takeover", takeover);
            var detail=t.queries.detail(t.lead,key);
            assertEquals(true,detail.get("canReconcileRemote"));
            assertFalse(((List<?>)detail.get("allowedActions")).contains("resolutions"));
            t.db.db.update("""
                    insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
                    values(?,1,'USER','alpha','A','TEST','REMOTE',?)
                    """, t.team, t.cmd.now().plusDays(1));
            assertNull(t.queries.detail(Subject.human("alpha"),key).get("canReconcileRemote"));
            assertThrows(Rejected.class, () -> registry.remote(Subject.human("alpha"),attempt,"recover",
                    new PeerRegistry.Remote(id(),taken.version(),peer,candidate,null,null)));
            assertThrows(Rejected.class, () -> registry.remote(t.lead,attempt,"recover",
                    new PeerRegistry.Remote(id(),taken.version(),peer,id(),null,null)));
            assertNull(t.db.value("select task_id from pm_collab_remote_link where attempt_id=?", attempt));
            var recover = new PeerRegistry.Remote(id(), t.db.item(key,false).version(), peer, candidate, null, null);
            var found=registry.remote(t.lead, attempt, "recover", recover);
            assertEquals(candidate, t.db.value("select task_id from pm_collab_remote_link where attempt_id=?", attempt));
            assertEquals("INPUT_REQUIRED", t.db.attempt(attempt, false).status());
            assertEquals("ESCALATED", t.db.item(key,false).status());
            assertEquals(t.lead.user(), t.db.item(key,false).takenBy());
            assertEquals(1,t.db.count("select count(*) from pm_collab_watch where attempt_id=?",attempt));
            var runningLink=(Map<?,?>)((List<?>)t.queries.detail(t.lead,key).get("remoteTasks")).getFirst();
            assertEquals("ACTIVE",runningLink.get("watch_status"));
            assertNotNull(runningLink.get("next_at"));
            var canceled=registry.remote(t.lead,attempt,"cancel",new PeerRegistry.Remote(id(),found.version(),peer,candidate,null,null));
            assertEquals("CANCELED",canceled.status());
            assertEquals("DONE",t.db.value("select status from pm_collab_watch where attempt_id=?",attempt));
            var afterCancel=t.queries.detail(t.lead,key);
            var closedLink=(Map<?,?>)((List<?>)afterCancel.get("remoteTasks")).getFirst();
            assertEquals("DONE",closedLink.get("watch_status"));
            assertNull(closedLink.get("next_at"));
            assertTrue(((List<?>)afterCancel.get("allowedActions")).contains("resolutions"));
            var resolve=new Action(id(),canceled.version(),"已收到真实取消回执",null,null,null,null,"CANCEL",null);
            assertEquals("CANCELED",t.items.act(t.lead,key,"resolutions",resolve).status());
            assertEquals(1,t.db.count("select count(*) from pm_collab_ledger where attempt_id=? and entry_type='RESERVE'",attempt));
            assertEquals(1, t.db.count("select count(*) from pm_collab_remote_message where item_id=? and direction='OUT'", key));
        } finally {
            http.stop(0);
            process.destroyForcibly().waitFor();
        }
    }
}
