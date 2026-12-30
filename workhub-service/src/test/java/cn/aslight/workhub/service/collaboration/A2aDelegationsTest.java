package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.collaboration.A2a.DelegationView;
import cn.aslight.workhub.model.collaboration.A2a.RecoverInput;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.CollaborationRules.Rejected;
import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static cn.aslight.workhub.service.collaboration.A2aTools.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 员工委派（REQ-79894896 T-11）：发起、查询、补交、取消与找回。回查与回报见 {@link A2aDelegationWatchTest}。
 * 对端是回环地址上的替身；对外入口与委派开关打开、治理关闭，对端卡片声明 task 与 alert-summary 两个技能。
 */
class A2aDelegationsTest extends A2aDelegationTestBase {
    static final List<String> SKILLS = List.of("task", "alert-summary");
    static final String NOTE_UNKNOWN = "结果未知，已转人工核对";
    FakeA2aPeer peer;
    AgentDefinitionResponse worker;
    AgentRunEntity turn;

    @BeforeEach
    void ready() throws Exception {
        // 回环地址始终在出站白名单内；卡片可以声明多个技能。
        open(false, true, true, "");
        peer = new FakeA2aPeer();
        registerPeer(peer, true);
        worker = agent("外联专员", OWNER, List.of(test));
        turn = useToken(startTurn(worker, OWNER));
    }

    @AfterEach
    void stopPeer() { peer.close(); }

    /** 默认授权：文本与结构化都可以，当日 20 次。 */
    private String grantBoth() { return grant(worker, true, true, SKILLS, 20); }

    /** 被拒绝的发起：给出原因，对端没有收到任何请求，也没有留下委派记录。 */
    private void rejected(String expected, Object... args) { rejectedTool(DELEGATE, expected, args); }

    /** 被拒绝的调用（任意工具）：给出原因，对端没有收到任何请求，委派记录也没有增减。 */
    private void rejectedTool(String tool, String expected, Object... args) {
        int requests = peer.requests.size();
        long rows = delegations();
        assertEquals(expected, reason(() -> call(tool, args)));
        assertEquals(requests, peer.requests.size(), "被拒绝的调用不应发出任何请求");
        assertEquals(rows, delegations(), "被拒绝的调用不应留下委派记录");
    }

    @Test
    void textTaskIsOneTextPartAndTheRecordKeepsOnlyIdentifiersAndADigest() {
        grantBoth();
        var result = delegate("peer", ALIAS, "text", "请汇总本周的告警");
        String id = (String) result.get("taskId");
        assertEquals(SENT, result.get("status"));
        assertEquals(ALIAS, result.get("peer"));
        assertEquals(1, peer.sends());
        assertEquals("Bearer " + TOKEN, peer.authorizations.getLast());
        // 报文：ROLE_USER 的单个 text Part、随机消息号、不带任务号；立即返回。
        var message = peer.messages.getFirst();
        assertEquals("ROLE_USER", message.path("role").asText());
        assertEquals(1, message.path("parts").size());
        assertEquals(1, message.path("parts").path(0).size());
        assertEquals("请汇总本周的告警", message.path("parts").path(0).path("text").asText());
        assertFalse(message.has("taskId"));
        assertFalse(message.has("contextId"));
        assertTrue(message.path("messageId").asText().matches("[a-f0-9-]{36}"));
        assertTrue(peer.bodies.getFirst().path("configuration").path("returnImmediately").asBoolean());
        // 记录：员工、原轮次、发起人、消息号与完整出站消息的摘要；约 15 秒后首次回查。
        var row = row(id);
        assertEquals(worker.id(), row.agentId());
        assertEquals(turn.id(), row.sourceRunId());
        assertEquals(turn.conversationId(), row.sourceConversationId());
        assertEquals(OWNER, row.requestedBy());
        assertEquals(TEXT, row.mode());
        assertEquals(message.path("messageId").asText(), row.messageId());
        assertEquals("请汇总本周的告警", row.inputText());
        assertEquals(A2aSupport.hash(A2aSupport.compact(json, message)), row.contentHash());
        assertEquals(utc().plusSeconds(15), row.nextCheckAt());
        assertEquals(peer.states.keySet().iterator().next(), row.remoteTaskId());
        assertEquals(List.of("CREATED", "SENT"), events(id));
        // 员工审计：操作者记成 agent/<员工>/by/<发起人>，载荷只有标识与摘要。
        assertEquals(List.of("agent/" + worker.id() + "/by/" + OWNER), auditActors("A2A_DELEGATE"));
        String payload = auditPayloads("A2A_DELEGATE").getFirst();
        assertTrue(payload.contains(row.contentHash()));
        assertTrue(payload.contains(turn.id()));
        assertFalse(payload.contains("请汇总本周的告警"));
        assertFalse(payload.contains(TOKEN));
    }

    @Test
    void aPeerThatAnswersWithTheTaskItselfIsAcceptedToo() {
        grantBoth();
        // A2A 规范里发送消息直接返回 Task；对接规范里包在 {"task": …} 里。两种写法都接受。
        peer.bareReceipt = true;
        assertEquals(SENT, status(delegateText("请汇总本周的告警")));
        peer.bareReceipt = false;
        assertEquals(SENT, status(delegateText("再汇总一次")));
        assertEquals(List.of("Bearer " + TOKEN, "Bearer " + TOKEN), peer.authorizations.subList(peer.authorizations.size() - 2, peer.authorizations.size()));
    }

    @Test
    void structuredTaskCarriesTheSkillAndTheInput() {
        grantBoth();
        Object input = CollaborationRules.fields("window", "7d", "lines", List.of("BL000012"));
        String id = (String) delegate("peer", ALIAS, "skill", "alert-summary", "input", input).get("taskId");
        var part = peer.messages.getFirst().path("parts").path(0);
        assertEquals(1, part.size());
        assertEquals("alert-summary", part.path("data").path("skill").asText());
        assertEquals("{\"window\":\"7d\",\"lines\":[\"BL000012\"]}", part.path("data").path("input").toString());
        var row = row(id);
        assertEquals(DATA, row.mode());
        assertEquals("alert-summary", row.skillId());
        assertEquals("{\"window\":\"7d\",\"lines\":[\"BL000012\"]}", row.inputText());
        assertEquals(A2aSupport.hash(A2aSupport.compact(json, peer.messages.getFirst())), row.contentHash());
    }

    @Test
    void everyRejectionNamesItsReasonAndSendsNothing() {
        String conversation = turn.conversationId();
        String card = peers.peer(peerId).cardHash();
        // 1. 当前轮次：没有令牌、令牌失效、租约过期、正在停止、已结束。
        clearToken();
        assertEquals("delegate_a2a_task 工具只能在数字员工的对话轮次中调用", reason(() -> delegateText("第一项")));
        jdbc.update("update pm_agent_run set tool_token='turn-replaced' where id=?", turn.id());
        useToken(turn);
        assertEquals("delegate_a2a_task 工具只能在数字员工的对话轮次中调用，本轮对话已结束或令牌已失效", reason(() -> delegateText("第一项")));
        jdbc.update("update pm_agent_run set tool_token=? where id=?", token(turn.id()), turn.id());
        useToken(turn);
        jdbc.update("update pm_agent_run set lease_until=? where id=?", utc().minusSeconds(1), turn.id());
        rejected("当前轮次的租约已过期，不能操作委派", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_agent_run set lease_until=?,cancel_requested=true where id=?", utc().plusDays(1), turn.id());
        rejected("delegate_a2a_task 工具只能在数字员工的对话轮次中调用，本轮对话已结束或令牌已失效", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_agent_run set cancel_requested=false,status='COMPLETED' where id=?", turn.id());
        rejected("delegate_a2a_task 工具只能在数字员工的对话轮次中调用，本轮对话已结束或令牌已失效", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_agent_run set status='RUNNING' where id=?", turn.id());
        // 2. 会话来源：回报会话与带来源引用的定时轮次不能发起。
        jdbc.update("update pm_agent_conversation set source='A2A_REPORT' where id=?", conversation);
        rejected("当前会话不能发起委派", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_agent_conversation set source='SCHEDULE',source_ref='plan-1' where id=?", conversation);
        rejected("当前会话不能发起委派", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_agent_conversation set source='USER',source_ref=null where id=?", conversation);
        // 3. 对端：不存在、停用、仅接收、未允许委派、未核验、没有令牌。
        rejected("对端不存在或未启用", "peer", "nobody", "text", "第一项");
        jdbc.update("update pm_collab_peer set enabled=false where id=?", peerId);
        rejected("对端不存在或未启用", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_collab_peer set enabled=true,flow_mode='IN' where id=?", peerId);
        rejected("对端仅接收，不能向它发起委派", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_collab_peer set flow_mode='BOTH',delegation_enabled=false where id=?", peerId);
        rejected("对端未允许数字员工委派", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_collab_peer set delegation_enabled=true,card_hash=null where id=?", peerId);
        rejected("对端连接不可用：对端尚未核验", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_collab_peer set card_hash=? where id=?", card, peerId);
        // 入口开关打开后令牌可以来自配置；宿主注入与配置都没有时不可用，不回落为空令牌。
        peers.bindings = List.of();
        rejected("对端连接不可用：未配置引用 " + ALIAS + " 的令牌", "peer", ALIAS, "text", "第一项");
        configToken(ALIAS, "   ");
        rejected("对端连接不可用：未配置引用 " + ALIAS + " 的令牌", "peer", ALIAS, "text", "第一项");
        configToken(ALIAS, TOKEN);
        // 4. 授权：没有、停用、过期、模式或技能不在范围内。
        rejected("没有授权：该对端没有授权给当前员工", "peer", ALIAS, "text", "第一项");
        String gid = grantBoth();
        jdbc.update("update pm_a2a_delegation_grant set enabled=false where id=?", gid);
        rejected("没有授权：授权已停用", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_a2a_delegation_grant set enabled=true,valid_until=? where id=?", utc().plusSeconds(60), gid);
        clock.advance(60);
        rejected("没有授权：授权已过期", "peer", ALIAS, "text", "第一项");
        jdbc.update("update pm_a2a_delegation_grant set valid_until=? where id=?", utc().plusDays(1), gid);
        jdbc.update("update pm_a2a_delegation_grant set allow_data=false where id=?", gid);
        rejected("模式或技能未授权：该授权不允许结构化任务", "peer", ALIAS, "skill", "alert-summary", "input", Map.of("a", 1));
        jdbc.update("update pm_a2a_delegation_grant set allow_data=true,allow_text=false where id=?", gid);
        rejected("模式或技能未授权：该授权不允许文本任务", "peer", ALIAS, "text", "第一项");
        rejected("模式或技能未授权：技能 unknown-skill 不在授权范围内", "peer", ALIAS, "skill", "unknown-skill", "input", Map.of("a", 1));
        jdbc.update("update pm_a2a_delegation_grant set allow_text=true where id=?", gid);
        // 5. 文本权限：治理开启时须由另一名管理员确认（见 A2aDelegationGrantsTest）。
        // 6. 入参形状：text 与 skill、input 二选一；不接受指名员工或操作者的参数。
        rejected("须提供 text，或 skill 与 input", "peer", ALIAS);
        rejected("text 与 skill、input 只能提供其一", "peer", ALIAS, "text", "第一项", "skill", "alert-summary", "input", Map.of());
        rejected("skill 须是对端卡片里的技能标识（1 至 64 位的小写字母、数字、下划线或连字符）；文本任务请用 text",
                "peer", ALIAS, "skill", "task", "input", Map.of("a", 1));
        rejected("input 须是 JSON 对象", "peer", ALIAS, "skill", "alert-summary", "input", List.of(1));
        rejected("peer 不能为空", "text", "第一项");
        rejected("delegate_a2a_task 不接受参数 agentId：员工与操作者由当前轮次确定", "peer", ALIAS, "text", "第一项", "agentId", "someone");
        rejected("delegate_a2a_task 不接受参数 operator：员工与操作者由当前轮次确定", "peer", ALIAS, "text", "第一项", "operator", ADMIN);
        rejected("delegate_a2a_task 不接受参数 foo", "peer", ALIAS, "text", "第一项", "foo", "bar");
        assertEquals("delegate_a2a_task 的参数须是 JSON 对象", reason(() -> delegations.delegate("[\"第一项\"]")));
        assertEquals("delegate_a2a_task 的参数不是合法的 JSON", reason(() -> delegations.delegate("{")));
        assertEquals("list_a2a_tasks 不接受参数 agentId：员工与操作者由当前轮次确定", reason(() -> call(LIST, "agentId", worker.id())));
        // 数量上限见 limitsApplyPerTurnPerEmployeeAndPerGrantPerDay。
        // 以上都没有触达对端；配置里的令牌可用，恢复原状后可以正常发起。
        assertEquals(SENT, status(delegateText("第一项")));
        assertEquals("Bearer " + TOKEN, peer.authorizations.getLast());
    }

    @Test
    void delegationNeedsTheCollaborationA2AAndDelegationSwitches() {
        grantBoth();
        // 三个开关逐个关闭：都给出各自的原因，且不触达对端。
        open(new CollaborationSwitches(false, false, false, false, false), true, true, "");
        rejected("协作能力尚未启用", "peer", ALIAS, "text", "第一项");
        open(new CollaborationSwitches(true, true, true, false, false), true, true, "");
        rejected("A2A 连接未启用", "peer", ALIAS, "text", "第一项");
        open(false, true, false, "");
        rejected("数字员工委派未启用", "peer", ALIAS, "text", "第一项");
        // 重新装配后宿主注入的连接不在了：令牌改由配置提供，同样可以发起。
        open(false, true, true, "");
        rejected("对端连接不可用：未配置引用 " + ALIAS + " 的令牌", "peer", ALIAS, "text", "第一项");
        configToken(ALIAS, TOKEN);
        assertEquals(SENT, status(delegateText("第一项")));
        assertEquals("Bearer " + TOKEN, peer.authorizations.getLast());
    }

    @Test
    void limitsApplyPerTurnPerEmployeeAndPerGrantPerDay() {
        grantBoth();
        String gid = a2a.grant(peerId, worker.id(), false).id();
        // 已完成的委派不占“同时未结束”的名额：本轮第 6 个被拒。
        peer.replyState = FakeA2aPeer.COMPLETED;
        for (int i = 1; i <= 5; i++) assertEquals(COMPLETED, status(delegateText("第 " + i + " 项")), "第 " + i + " 项");
        rejected("数量已达上限：本轮已发起 5 个委派", "peer", ALIAS, "text", "第 6 项");
        // 换一轮：本轮计数从零开始，但同时未结束的委派全员工最多 3 个。
        peer.replyState = FakeA2aPeer.WORKING;
        var second = useToken(startTurn(worker, OWNER));
        for (int i = 1; i <= 3; i++) assertEquals(SENT, status(delegateText("进行中 " + i)), "进行中 " + i);
        rejected("数量已达上限：同时未结束的委派已达 3 个", "peer", ALIAS, "text", "进行中 4");
        // 其中一个结束后又能发起。
        peer.polls(FakeA2aPeer.CANCELED);
        clock.advance(15);
        delegations.sweep();
        assertEquals(CANCELED, jdbc.queryForObject("select status from pm_a2a_delegation where input_text='进行中 1'", String.class));
        assertEquals(SENT, status(delegateText("进行中 4")));
        // 每日上限按授权计：当日第 3 个被拒，次日恢复。
        jdbc.update("update pm_a2a_delegation_grant set daily_limit=2 where id=?", gid);
        var other = agent("夜间值班员", COLLEAGUE, List.of(test));
        var grant = grants.save(Subject.human(ADMIN), peerId, null, grantInput(other.id(), true, false, List.of(TASK_SKILL), 2)).stream()
                .filter(view -> view.agentId().equals(other.id())).findFirst().orElseThrow();
        useToken(startTurn(other, COLLEAGUE));
        peer.replyState = FakeA2aPeer.COMPLETED;
        assertEquals(COMPLETED, status(delegateText("日报一")));
        assertEquals(COMPLETED, status(delegateText("日报二")));
        rejected("数量已达上限：今日该授权的委派数已达每日上限 2", "peer", ALIAS, "text", "日报三");
        clock.advance(21 * 3600 + 1);
        assertEquals(COMPLETED, status(delegateText("次日的日报")));
        assertEquals(grant.id(), row((String) delegate("peer", ALIAS, "text", "次日的日报二").get("taskId")).grantId());
    }

    @Test
    void textIsMaskedBeforeItIsSentAndStored() {
        grantBoth();
        String text = "请用测试账号登录后导出明细，账号 password=Test@123，谢谢";
        String id = delegateText(text);
        String sent = peer.messages.getFirst().path("parts").path(0).path("text").asText();
        assertEquals(new McpExternalOutputMasker(null).maskExternalResult(text), sent);
        assertFalse(sent.contains("Test@123"));
        // 记录里只有脱敏后的文本；审计与事件不含正文。
        assertEquals(sent, row(id).inputText());
        assertEquals(A2aSupport.hash(A2aSupport.compact(json, peer.messages.getFirst())), row(id).contentHash());
        assertFalse(auditPayloads("A2A_DELEGATE").getFirst().contains("password"));
        assertFalse(String.join(" ", jdbc.queryForList("select detail from pm_a2a_event where target_id=?", String.class, id)).contains("password"));
    }

    @Test
    void sendingIntentIsCommittedBeforeTheRequestLeaves() {
        grantBoth();
        var seen = new CopyOnWriteArrayList<String>();
        // 对端在处理请求时从另一个连接读库：此时发送意图必须已经提交。
        peer.onSend = message -> seen.add(jdbc.queryForObject(
                "select status from pm_a2a_delegation where message_id=?", String.class, message.path("messageId").asText()));
        String id = delegateText("先落库再发送");
        peer.onSend = null;
        assertEquals(List.of(SENDING), seen);
        assertEquals(SENT, status(id));
        assertEquals(List.of("CREATED", "SENT"), events(id));
    }

    @Test
    void unconfirmedSendsBecomeUnknownAndAreNeverResent() throws Exception {
        grantBoth();
        // 对端失联：没有拿到合格回执，记为结果未知。
        int port = peer.port();
        peer.stop();
        String lost = delegateText("对端失联");
        assertEquals(UNKNOWN, status(lost));
        assertEquals(NOTE_UNKNOWN, row(lost).errorText());
        assertNotNull(row(lost).finishedAt());
        assertEquals(List.of("CREATED", "UNKNOWN", "REPORTED"), events(lost));
        assertEquals(1, reportRuns(lost).size());
        // 对端在原地址恢复后多次扫描也不会重发。
        peer = new FakeA2aPeer("127.0.0.1", port, null);
        for (int i = 0; i < 4; i++) { clock.advance(30); delegations.sweep(); }
        assertEquals(List.of(), peer.requests);
        // 回执不符契约、对端 5xx、重定向：同样记为结果未知；重定向不跟随。
        peer.breakNext = "{\"task\":{\"id\":\"\"}}";
        assertEquals(UNKNOWN, status(delegateText("回执缺少任务号")));
        peer.breakNext = "{\"task\":{\"id\":\"abc\",\"contextId\":\"ctx\",\"status\":{\"state\":\"TASK_STATE_QUEUED\"}}}";
        assertEquals(UNKNOWN, status(delegateText("回执状态不在约定里")));
        peer.failNext = 1;
        assertEquals(UNKNOWN, status(delegateText("对端返回 500")));
        int requests = peer.requests.size();
        peer.redirectNext = true;
        assertEquals(UNKNOWN, status(delegateText("对端要求跳转")));
        assertEquals(requests + 1, peer.requests.size());
        assertEquals(4, peer.sends());
        for (int i = 0; i < 3; i++) { clock.advance(30); delegations.sweep(); }
        assertEquals(4, peer.sends());
        assertEquals(5, a2a.count("select count(*) from pm_a2a_delegation where status='UNKNOWN' and finished_at is not null"));
        // 员工在之后的一轮里自己再发起，是一次新的委派（新的消息号），不是平台重发。
        useToken(startTurn(worker, OWNER));
        String again = delegateText("重新交代");
        assertEquals(SENT, status(again));
        assertEquals(5, peer.sends());
        assertNotEquals(row(lost).messageId(), row(again).messageId());
    }

    @Test
    void recoverLinksATaskOnlyWhenTheMessageIdAndTheContentHashBothMatch() {
        grantBoth();
        // 对端已收件，但回执在路上坏了：本地记为结果未知，对端任务号不得而知。
        peer.breakNext = "{\"task\":{\"id\":\"\"}}";
        String lost = delegateText("请生成周报");
        String candidate = peer.states.keySet().iterator().next();
        assertEquals(UNKNOWN, status(lost));
        var admin = Subject.human(ADMIN);
        assertThrows(AccessDeniedException.class, () -> delegations.recover(Subject.human(OWNER), lost, new RecoverInput(id(), candidate)));
        assertEquals(403, assertThrows(Rejected.class, () -> delegations.recover(
                new Subject(OWNER, worker.id(), team, test), lost, new RecoverInput(id(), candidate))).status);
        assertEquals("候选任务号无效", reason(() -> delegations.recover(admin, lost, new RecoverInput(id(), "不是任务号"))));
        var unavailable = assertThrows(Rejected.class, () -> delegations.recover(admin, lost, new RecoverInput(id(), "no-such-task")));
        assertEquals(503, unavailable.status);
        assertEquals("对端不可用，未读取到任务历史", unavailable.getMessage());
        // 同号异文：不建立关联，保持人工核对。
        String mismatch = "候选任务 " + candidate + " 的历史里没有消息号与内容摘要都相符的消息，保持人工核对";
        peer.tamperHistory = true;
        assertEquals(mismatch, reason(() -> delegations.recover(admin, lost, new RecoverInput(id(), candidate))));
        assertEquals(UNKNOWN, status(lost));
        // 同文异号：同样不建立关联。
        peer.tamperHistory = false;
        peer.rewriteMessageId = true;
        var once = new RecoverInput(id(), candidate);
        assertEquals(mismatch, reason(() -> delegations.recover(admin, lost, once)));
        assertEquals(UNKNOWN, status(lost));
        assertEquals("候选任务 " + candidate + " 的历史里没有消息号与内容摘要都相符的消息，保持人工核对",
                reason(() -> delegations.recover(admin, lost, once)));
        // 两次匹配不上各记一条操作日志；同一请求键重复提交读收据，不再记。
        verify(audit, times(2)).operation(eq(ADMIN), eq("agent:manage"), eq("RECOVER"), eq("A2A_DELEGATION"), eq(lost), isNull(), any(), eq("UNMATCHED"), isNull(), isNull());
        assertFalse(events(lost).contains("RECOVERED"));
        // 消息号与内容摘要都相符（对端回显的键序不同）：建立关联，对端的当前状态立即落库。
        peer.rewriteMessageId = false;
        peer.reorderHistory = true;
        peer.states.put(candidate, FakeA2aPeer.COMPLETED);
        var recovered = delegations.recover(admin, lost, new RecoverInput(id(), candidate));
        assertEquals(COMPLETED, recovered.status());
        assertEquals(candidate, row(lost).remoteTaskId());
        assertEquals(List.of("CREATED", "UNKNOWN", "REPORTED", "RECOVERED", "COMPLETED", "REPORTED"), events(lost));
        // 结果未知时回报过一次；建立关联并拿到结果后再回报一次。
        assertEquals(2, reportRuns(lost).size());
        verify(audit).operation(eq(ADMIN), eq("agent:manage"), eq("RECOVER"), eq("A2A_DELEGATION"), eq(lost), isNull(), contains("已关联对端任务"), eq("RECOVERED"), isNull(), isNull());
        // 状态已知的委派不需要核对。
        String open = delegateText("另一项");
        assertEquals("只有结果未知或已转人工的委派需要核对", reason(() -> delegations.recover(admin, open, new RecoverInput(id(), candidate))));
    }

    @Test
    void inputIsSuppliedOnlyWhenThePeerAsksForIt() {
        grantBoth();
        String id = delegateText("分析近 seven 天的告警");
        String remote = row(id).remoteTaskId();
        rejectedTool(SUPPLY, "只在委派状态为 INPUT_REQUIRED（对端需要补充输入）时才能补交", "taskId", id, "text", "环境是 TEST");
        // 对端要求补充输入：状态落库并回报一次。
        peer.question = "请补充业务线与环境";
        peer.polls(FakeA2aPeer.INPUT_REQUIRED);
        clock.advance(15);
        delegations.sweep();
        assertEquals(INPUT_REQUIRED, status(id));
        assertEquals("请补充业务线与环境", row(id).result());
        assertEquals(List.of("CREATED", "SENT", "INPUT_REQUIRED", "REPORTED"), events(id));
        assertEquals(1, reportRuns(id).size());
        clock.advance(30);
        delegations.sweep();
        assertEquals(1, reportRuns(id).size(), "仍在等待输入时不重复回报");
        // 补交：沿用任务号与上下文号，文本脱敏；之后继续跟踪，最终结果再回报一次。
        peer.replyState = FakeA2aPeer.COMPLETED;
        peer.question = null;
        var supplied = call(SUPPLY, "taskId", id, "text", "环境是 TEST，账号 password=Test@123");
        assertEquals(COMPLETED, supplied.get("status"));
        var message = peer.messages.getLast();
        assertEquals(remote, message.path("taskId").asText());
        assertEquals(row(id).remoteContextId(), message.path("contextId").asText());
        String suppliedText = "环境是 TEST，账号 password=Test@123";
        assertEquals(new McpExternalOutputMasker(null).maskExternalResult(suppliedText), message.path("parts").path(0).path("text").asText());
        assertFalse(message.path("parts").path(0).path("text").asText().contains("Test@123"));
        assertEquals(2, reportRuns(id).size());
        assertEquals(List.of("agent/" + worker.id() + "/by/" + OWNER), auditActors("A2A_SUPPLY"));
        rejectedTool(SUPPLY, "只在委派状态为 INPUT_REQUIRED（对端需要补充输入）时才能补交", "taskId", id, "text", "再来一次");
        // 形状与归属：text 与 input 二选一；只能补交本员工的委派。
        peer.replyState = FakeA2aPeer.WORKING;
        String second = delegateText("第二项");
        peer.polls(FakeA2aPeer.INPUT_REQUIRED);
        clock.advance(15);
        delegations.sweep();
        assertEquals(INPUT_REQUIRED, status(second));
        rejectedTool(SUPPLY, "text 与 input 须提供其一", "taskId", second);
        rejectedTool(SUPPLY, "text 与 input 须提供其一", "taskId", second, "text", "一", "input", Map.of("a", 1));
        var other = agent("夜班复核员", COLLEAGUE, List.of(test));
        useToken(startTurn(other, COLLEAGUE));
        assertEquals("委派不存在或不属于当前员工", reason(() -> call(SUPPLY, "taskId", second, "text", "一")));
        assertEquals("委派不存在或不属于当前员工", reason(() -> call(GET, "taskId", second)));
        useToken(turn);
    }

    @Test
    void cancelClosesAnOpenDelegationAndDefersToThePeerWhenUnconfirmed() {
        grantBoth();
        String first = delegateText("第一项");
        var cancelled = call(CANCEL, "taskId", first);
        assertEquals(CANCELED, cancelled.get("status"));
        assertEquals("已按你的请求取消。", cancelled.get("note"));
        assertEquals(1, peer.cancels());
        assertEquals("Bearer " + TOKEN, peer.authorizations.getLast());
        assertEquals(List.of("agent/" + worker.id() + "/by/" + OWNER), auditActors("A2A_CANCEL"));
        rejectedTool(CANCEL, "委派已结束，不能取消", "taskId", first);
        // 对端不响应取消：保持原状态，由回查决定。
        String second = delegateText("第二项");
        peer.cancelState = null;
        var pending = call(CANCEL, "taskId", second);
        assertEquals(SENT, pending.get("status"));
        assertEquals("已向对端发出取消请求，结束后结果会作为回报回到你的会话。", pending.get("note"));
        // 取消请求未获确认：很快回查一次，以对端的实际状态为准。
        peer.failNext = 1;
        clock.advance(10);
        var unconfirmed = call(CANCEL, "taskId", second);
        assertEquals(SENT, unconfirmed.get("status"));
        assertEquals("取消请求未获对端确认，将回查对端的实际状态", unconfirmed.get("note"));
        assertEquals(utc(), row(second).nextCheckAt());
        var other = agent("夜班复核员", COLLEAGUE, List.of(test));
        useToken(startTurn(other, COLLEAGUE));
        assertEquals("委派不存在或不属于当前员工", reason(() -> call(CANCEL, "taskId", second)));
        useToken(turn);
        rejectedTool(CANCEL, "taskId 不能为空");
    }

    @Test
    void listAndGetOnlyShowTheEmployeesOwnDelegations() {
        grantBoth();
        peer.replyState = FakeA2aPeer.COMPLETED;
        String done = delegateText("一");
        peer.replyState = FakeA2aPeer.WORKING;
        clock.advance(1);
        String open = delegateText("二");
        assertEquals(2, call(LIST).get("count"));
        assertEquals(List.of(open, done), ((List<?>) call(LIST).get("items")).stream().map(item -> ((Map<?, ?>) item).get("taskId")).toList());
        assertEquals(List.of(done), ((List<?>) call(LIST, "status", "completed").get("items")).stream().map(item -> ((Map<?, ?>) item).get("taskId")).toList());
        assertEquals(0, call(LIST, "status", "UNKNOWN").get("count"));
        assertEquals(1, ((List<?>) call(LIST, "limit", 1).get("items")).size());
        assertEquals("limit 须是 1 至 50 的整数", reason(() -> call(LIST, "limit", "abc")));
        assertEquals("status 只能是 CANCELED、COMPLETED、FAILED、INPUT_REQUIRED、MANUAL、REJECTED、SENDING、SENT、UNKNOWN",
                reason(() -> call(LIST, "status", "DONE")));
        assertEquals(SENT, call(GET, "taskId", open).get("status"));
        assertEquals(false, call(GET, "taskId", open).get("reported"));
        var other = agent("夜班复核员", COLLEAGUE, List.of(test));
        useToken(startTurn(other, COLLEAGUE));
        assertEquals("委派不存在或不属于当前员工", reason(() -> call(GET, "taskId", open)));
        assertEquals(0, call(LIST).get("count"));
        useToken(turn);
        assertEquals("taskId 不能为空", reason(() -> call(GET)));
        // 管理页面：持 agent:view 的登录用户可读，受托的数字员工身份拒绝。
        var page = delegations.page(Subject.human(VIEWER), 1, 20, null);
        assertEquals(2, page.total());
        assertEquals(List.of("外联专员", "外联专员"), page.items().stream().map(DelegationView::agentName).toList());
        assertEquals(PRINCIPAL, page.items().getFirst().peerName());
        assertEquals(1, delegations.page(Subject.human(VIEWER), 1, 20, "completed").total());
        assertEquals("status 只能是 CANCELED、COMPLETED、FAILED、INPUT_REQUIRED、MANUAL、REJECTED、SENDING、SENT、UNKNOWN",
                reason(() -> delegations.page(Subject.human(VIEWER), 1, 20, "done")));
        assertEquals(Rejected.class, assertThrows(RuntimeException.class,
                () -> delegations.page(new Subject(OWNER, worker.id(), team, test), 1, 20, null)).getClass());
        assertEquals(AccessDeniedException.class, assertThrows(RuntimeException.class,
                () -> delegations.page(Subject.human("outsider"), 1, 20, null)).getClass());
    }
}
