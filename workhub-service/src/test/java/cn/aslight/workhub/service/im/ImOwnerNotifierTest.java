package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.notification.NotificationMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.service.notification.NotificationSchemaInitializer;
import cn.aslight.workhub.service.notification.NotificationService;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDateTime;

import static cn.aslight.workhub.model.agent.AgentConversationEntity.AGENT_TASK;
import static cn.aslight.workhub.model.agent.AgentConversationEntity.USER;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_QUEUED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-07：notify_agent_owner。平台任务表和站内信表是真实的（H2，MODE=MySQL，站内信带 (接收人, 去重键) 唯一键），
 * 去重靠的是这条唯一键；员工、会话与轮次用替身。
 */
class ImOwnerNotifierTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 24, 9, 0);
    private static final String PATH = "/agents/agent-1/conversations/c-im";
    private ImServiceTestDatabase db;
    private AgentImTaskMapper tasks;
    private AgentMapper agents;
    private NotificationService notifications;
    private ImOwnerNotifier notifier;

    @BeforeEach
    void setUp() throws Exception {
        db = ImServiceTestDatabase.create();
        var schema = new NotificationSchemaInitializer(db.source);
        schema.ensureInitialized();
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(NotificationMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(db.source);
        factory.setConfiguration(configuration);
        notifications = new NotificationService(new SqlSessionTemplate(factory.getObject()).getMapper(NotificationMapper.class), schema);
        tasks = db.mapper(AgentImTaskMapper.class);
        agents = mock(AgentMapper.class);
        notifier = new ImOwnerNotifier(agents, tasks, notifications);
        // 一轮平台任务轮次：发起人 member，会话 c-im，员工 agent-1 归 owner
        when(agents.findActiveRunByToolToken("t-im")).thenReturn(run("r-1", "c-im", "member", false));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AGENT_TASK, "im_n001", "agent-1"));
        when(agents.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "石浩分身", "{}", true, "owner", 0, AT, AT));
    }

    @AfterEach
    void close() throws Exception {
        db.close();
    }

    /** 给员工归属人发一条站内信：谁在哪个群问了什么、为什么需要他处理、对话记录在哪；同一个任务重复调用只有一条。 */
    @Test
    void ownerGetsOneNotificationPerTask() {
        task("im_n001", "member", "c-im", STATUS_QUEUED, "联调测试群", "张三");

        var result = notifier.notifyForChatTurn("t-im", "这个版本几号上线？", null, "上线时间要主人本人确认");

        assertEquals(true, result.get("notified"));
        assertEquals(PATH, result.get("conversationPath"));
        assertEquals(1, count());
        assertEquals("owner", text("recipient_user_name"));
        assertEquals(ImBindingService.NOTIFICATION_TYPE, text("notification_type"));
        assertEquals("agent-integration-owner-im_n001", text("dedupe_key"));
        assertEquals("你的数字分身转来一个需要你处理的问题：石浩分身", text("title"));
        assertEquals("张三 在会话「联调测试群」@ 了你的数字分身「石浩分身」。\n"
                + "问题：这个版本几号上线？\n"
                + "需要你处理的原因：上线时间要主人本人确认\n"
                + "对话记录：" + PATH, text("content"));
        // 归属人在自己的站内信里能看到
        assertEquals(1, notifications.list("owner", 10).size());
        assertEquals(0, notifications.list("member", 10).size(), "只发给归属人，不发给提问的人");

        // 同一个任务再调用（哪怕是另一个问题）：仍然只有这一条
        notifier.notifyForChatTurn("t-im", "另外还有一件事", null, "也要主人确认");
        assertEquals(1, count());
        assertTrue(text("content").contains("这个版本几号上线？"));
    }

    /** 只对平台任务的轮次开放：不在平台任务轮次里、任务对不上、轮次已请求停止，一律拒绝且不发站内信。 */
    @Test
    void refusesOutsideItsOwnImTaskTurn() {
        var denied = AccessDeniedException.class;
        assertThrows(denied, () -> notifier.notifyForChatTurn(null, "问题", null, "原因"));
        assertThrows(denied, () -> notifier.notifyForChatTurn(" ", "问题", null, "原因"));
        when(agents.findActiveRunByToolToken("dead")).thenReturn(null);
        assertThrows(denied, () -> notifier.notifyForChatTurn("dead", "问题", null, "原因"));
        // 非 AGENT_TASK 来源的轮次
        when(agents.findActiveRunByToolToken("t-user")).thenReturn(run("r-u", "c-user", "owner", false));
        when(agents.findConversation("c-user")).thenReturn(conversation("c-user", USER, null, "agent-1"));
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-user", "问题", null, "原因"));
        when(agents.findActiveRunByToolToken("t-sched")).thenReturn(run("r-s", "c-sched", "owner", false));
        when(agents.findConversation("c-sched")).thenReturn(conversation("c-sched", AgentConversationEntity.SCHEDULE, null, "agent-1"));
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-sched", "问题", null, "原因"));
        // 轮次没有会话，或会话不属于这个员工
        when(agents.findActiveRunByToolToken("t-bare")).thenReturn(run("r-b", null, "member", false));
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-bare", "问题", null, "原因"));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AGENT_TASK, "im_n001", "agent-2"));
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-im", "问题", null, "原因"));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AGENT_TASK, "im_n001", "agent-1"));
        // 已请求停止的轮次
        when(agents.findActiveRunByToolToken("t-stop")).thenReturn(run("r-x", "c-im", "member", true));
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-stop", "问题", null, "原因"));

        // 平台任务轮次，但没有任务记录；任务登记的是别的会话；发起人对不上；任务已收口
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-im", "问题", null, "原因"));
        task("im_n001", "member", "c-other", STATUS_QUEUED, null, null);
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-im", "问题", null, "原因"));
        jdbc("UPDATE pm_agent_integration_task SET conversation_id='c-im' WHERE platform_task_id='im_n001'");
        jdbc("UPDATE pm_agent_integration_task SET requester_username='third' WHERE platform_task_id='im_n001'");
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-im", "问题", null, "原因"));
        jdbc("UPDATE pm_agent_integration_task SET requester_username='member', status='COMPLETED' WHERE platform_task_id='im_n001'");
        assertThrows(denied, () -> notifier.notifyForChatTurn("t-im", "问题", null, "原因"));

        assertEquals(0, count());
    }

    /** 问题与原因必填；群名以任务记录为准，记录里没有才用传入的；过长的文字截断；没有显示名时写账号。 */
    @Test
    void questionAndReasonAreRequiredAndLongTextIsClipped() {
        task("im_n001", "member", "c-im", STATUS_ACCEPTED, "联调测试群", "张三");
        assertThrows(IllegalArgumentException.class, () -> notifier.notifyForChatTurn("t-im", " ", null, "原因"));
        assertThrows(IllegalArgumentException.class, () -> notifier.notifyForChatTurn("t-im", "问题", null, " "));
        assertEquals(0, count());

        // 传了 groupName 也以任务记录为准
        notifier.notifyForChatTurn("t-im", "问题", "别的群", "原因");
        assertTrue(text("content").contains("「联调测试群」"));
        assertFalse(text("content").contains("别的群"));

        // 任务记录没有群名时才用传入的；都没有时写「会话」；没有显示名时写账号
        when(agents.findActiveRunByToolToken("t-im")).thenReturn(run("r-2", "c-im", "wangwu", false));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AGENT_TASK, "im_n002", "agent-1"));
        task("im_n002", "wangwu", "c-im", STATUS_QUEUED, null, null);
        notifier.notifyForChatTurn("t-im", "问题", "研发群", "原因");
        assertTrue(text("content").contains("wangwu 在会话「研发群」"));
        when(agents.findActiveRunByToolToken("t-im")).thenReturn(run("r-3", "c-im", "wangwu", false));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AGENT_TASK, "im_n003", "agent-1"));
        task("im_n003", "wangwu", "c-im", STATUS_QUEUED, "  ", null);
        notifier.notifyForChatTurn("t-im", "问题", " ", "原因");
        assertTrue(text("content").contains("wangwu 在会话「会话」"));
        assertEquals(3, count());

        // 过长的问题与原因截到 500 字
        when(agents.findActiveRunByToolToken("t-im")).thenReturn(run("r-4", "c-im", "wangwu", false));
        when(agents.findConversation("c-im")).thenReturn(conversation("c-im", AGENT_TASK, "im_n004", "agent-1"));
        task("im_n004", "wangwu", "c-im", STATUS_QUEUED, "群", "王五");
        notifier.notifyForChatTurn("t-im", "问".repeat(600), null, "因".repeat(600));
        String[] lines = text("content").split("\n");
        assertEquals("问题：" + "问".repeat(500) + "…", lines[1]);
        assertEquals("需要你处理的原因：" + "因".repeat(500) + "…", lines[2]);
    }

    private void task(String imTaskId, String requester, String conversationId, String status, String groupName,
                      String displayName) {
        var task = new AgentImTaskEntity();
        task.setBindingId(1L);
        task.setImTaskId(imTaskId);
        task.setImGroupId("grp_workhub");
        task.setImGroupName(groupName);
        task.setSenderId(requester);
        task.setSenderDisplayName(displayName);
        task.setRequesterUsername(requester);
        task.setConversationId(conversationId);
        task.setStatus(status);
        task.setReportAttempts(0);
        task.setCreatedAt(AT);
        task.setUpdatedAt(AT);
        tasks.insert(task);
    }

    private int count() {
        return db.count("sys_notification");
    }

    private String text(String column) {
        return db.jdbc.queryForObject("SELECT " + column + " FROM sys_notification WHERE dedupe_key LIKE 'agent-integration-owner-%' ORDER BY id DESC LIMIT 1",
                String.class);
    }

    private void jdbc(String sql) {
        db.jdbc.execute(sql);
    }

    private static AgentConversationEntity conversation(String id, String source, String sourceRef, String agentId) {
        return new AgentConversationEntity(id, agentId, "标题", null, null, 0, "member", 0, AT, AT, source, sourceRef);
    }

    private static AgentRunEntity run(String id, String conversationId, String requestedBy, boolean cancelRequested) {
        return new AgentRunEntity(id, "agent-1", "system:" + id, requestedBy, "{}", "{}", "{}", "RUNNING", 0, 0, cancelRequested,
                "owner", AT.plusMinutes(10), null, null, null, 0, AT, AT, conversationId, "m-" + id, "turn-" + id);
    }
}
