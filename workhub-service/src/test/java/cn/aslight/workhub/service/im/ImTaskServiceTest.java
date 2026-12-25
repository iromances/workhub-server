package cn.aslight.workhub.service.im;

import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.service.im.ImFakePlatform.Reply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_ACTIVE;
import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_TOKEN_INVALID;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_DUPLICATE;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_EXPIRED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_QUEUED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_RECEIVED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REJECTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORT_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-08：连接器的接收与对账。装配见 {@link ImServiceFixture}（真实迁移建在 H2 上的表、本地假接入平台、可拨动的时钟）。
 * 每一轮按 1 秒拨一次时钟；拉任务间隔用配置的 2 秒。任务处理（T-09）用一个记录调用的替身。
 */
class ImTaskServiceTest {
    private static final LocalDateTime NOW = ImServiceFixture.NOW;
    private static final Duration STEP = Duration.ofSeconds(1);
    private static final String PLATFORM_AGENT = "agt_shihao_001";
    private static final String HEARTBEAT = "POST /agent/v1/heartbeat";
    private static final String TASKS = "GET /agent/v1/tasks";
    private static final String ONLINE = "{\"status\":\"online\",\"serverTime\":\"2026-12-24T10:00:00Z\",\"nextHeartbeatBefore\":\"2026-12-24T10:00:12Z\"}";

    private ImServiceFixture f;
    private ImFakePlatform platform;
    private ImTestClock clock;
    private ImTaskService service;
    private RecordingProcessor processor;

    @BeforeEach
    void setUp() {
        f = ImServiceFixture.start();
        platform = f.platform;
        clock = f.clock;
        platform.tasks();
        service = f.taskService();
    }

    @AfterEach
    void tearDown() throws Exception {
        f.close();
    }

    // ================= 开关、心跳、轮询 =================

    @Test
    void withTheSwitchOffTheConnectorMakesNoOutboundRequestAtAll() {
        f.configValues.put("enabled", "false");
        withProcessor();
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        platform.tasks(ImFakePlatform.task("tsk_1", "shihao", "石浩", "在吗"));

        tick();
        tick();

        assertTrue(platform.requests.isEmpty(), "开关关着：不发心跳、不拉任务、不接单");
        assertEquals(0, f.db.count("pm_agent_integration_task"));
        assertNull(f.bindings.findByImAgentId(PLATFORM_AGENT).getNextPollAt(), "连下一次轮询时间都不记");
        assertTrue(processor.started.isEmpty());

        // 管理员打开开关：下一轮就开始
        f.configValues.put("enabled", "true");
        tick();
        assertEquals(1, count(HEARTBEAT));
        assertEquals(1, count(TASKS));
    }

    @Test
    void heartbeatIsSentEveryPlatformIntervalTimesZeroPointEightAndMarksTheBindingOnline() {
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);

        tick();
        List<ImFakePlatform.Recorded> beats = platform.requests("POST", "/agent/v1/heartbeat");
        assertEquals(1, beats.size(), "第一轮就发心跳");
        JsonNode sent = ImServiceFixture.JSON.readTree(beats.getFirst().body());
        assertEquals("workhub-test-host", sent.path("instanceId").asText(), "instanceId 是 workhub-主机名");
        assertEquals("Bearer " + ImServiceFixture.TOKEN, beats.getFirst().header("Authorization"));
        AgentImBindingEntity binding = f.bindings.findByImAgentId(PLATFORM_AGENT);
        assertEquals(Boolean.TRUE, binding.getImOnline(), "平台回复在线后记为在线");
        assertEquals(NOW, binding.getLastHeartbeatAt());

        clock.set(NOW.toInstant(java.time.ZoneOffset.UTC).plus(Duration.ofSeconds(11)));
        service.tick();                                                          // 11 秒：还不到 15 × 0.8 = 12 秒
        assertEquals(1, count(HEARTBEAT), "按平台间隔的 0.8 节流");

        clock.set(NOW.toInstant(java.time.ZoneOffset.UTC).plus(Duration.ofSeconds(12)));
        service.tick();                                                          // 12 秒
        assertEquals(2, count(HEARTBEAT));
        assertEquals(NOW.plusSeconds(12), f.bindings.findByImAgentId(PLATFORM_AGENT).getLastHeartbeatAt());

        // 平台又给了更短的间隔：10 秒按 8 秒发
        f.bindingService.noteHeartbeatInterval(binding.getId(), 10);
        clock.set(NOW.toInstant(java.time.ZoneOffset.UTC).plus(Duration.ofSeconds(19)));
        service.tick();                                                          // 距上次 7 秒
        assertEquals(2, count(HEARTBEAT));
        clock.set(NOW.toInstant(java.time.ZoneOffset.UTC).plus(Duration.ofSeconds(20)));
        service.tick();                                                          // 距上次 8 秒
        assertEquals(3, count(HEARTBEAT));
    }

    @Test
    void aHeartbeatThePlatformDoesNotConfirmLeavesTheBindingOffline() {
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        f.bindings.markOnline(f.bindings.findByImAgentId(PLATFORM_AGENT).getId(), NOW.minusMinutes(2));
        platform.json("POST", "/agent/v1/heartbeat", "{\"status\":\"offline\"}");

        tick();

        AgentImBindingEntity binding = f.bindings.findByImAgentId(PLATFORM_AGENT);
        assertEquals(Boolean.FALSE, binding.getImOnline(), "库里的在线标记按 45 秒窗口收口，平台没确认也不记在线");
        assertEquals(NOW.minusMinutes(2), binding.getLastHeartbeatAt(), "没有新的心跳成功，时间停在上次");
        assertEquals(STATUS_ACTIVE, binding.getStatus());
    }

    @Test
    void pollingFollowsTheConfiguredIntervalAndLocalOrRemovedBindingsAreLeftAlone() {
        String agent = f.agent("周报助手", "shihao", true, "说明");
        f.bound(agent, PLATFORM_AGENT, null);
        f.bound(f.agent("本地分身", "shihao", true, "说明"), "agt_local", null);
        f.bound(f.agent("已删除", "shihao", true, "说明"), "agt_removed", null);
        f.db.jdbc.update("UPDATE pm_agent_integration_binding SET run_mode='LOCAL', platform_token_encrypted=? WHERE platform_agent_id='agt_local'",
                f.crypto.encrypt("agt-local-secret"));
        f.db.jdbc.update("UPDATE pm_agent_integration_binding SET status='REMOVED', platform_token_encrypted=? WHERE platform_agent_id='agt_removed'",
                f.crypto.encrypt("agt-local-secret"));

        tick();                                           // 0 秒：第一次拉
        assertEquals(1, count(TASKS));
        assertEquals("status=pending&limit=50", platform.requests("GET", "/agent/v1/tasks").getFirst().query());
        tick();                                           // 1 秒：间隔 2 秒加最多 0.5 秒抖动，还不到
        assertEquals(1, count(TASKS));
        tick();                                           // 2 秒
        tick();                                           // 3 秒：最晚这时
        assertEquals(2, count(TASKS));
        // 只有服务器运行且启用的那一个绑定在发请求：本地运行的和已删除的都不碰
        assertFalse(platform.requests.isEmpty());
        for (ImFakePlatform.Recorded recorded : platform.requests) {
            assertEquals("Bearer " + ImServiceFixture.TOKEN, recorded.header("Authorization"),
                    "每个请求带的都是这个服务器运行的绑定自己的密钥");
        }
    }

    // ================= 接收任务 =================

    @Test
    void aTaskIsAcceptedWithinFiveSecondsAndHandedToTheProcessor() {
        withProcessor();
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        tick();                                                                  // 0 秒：平台上还没有任务

        platform.tasks(ImFakePlatform.task("tsk_1", "shihao", "石浩", "@石浩分身 帮我查一下青松 12 月 30 日的排期"))
                .accept("tsk_1");
        int seconds = 0;
        while (accepted("tsk_1") == null && seconds < 5) {
            seconds++;
            tick();
        }

        assertNotNull(accepted("tsk_1"), "5 秒内被接单");
        assertTrue(seconds < 5, "任务生成后 5 秒内被接单，实际在第 " + seconds + " 秒");
        var accept = platform.last("POST", "/agent/v1/tasks/tsk_1/accept");
        assertEquals("wh-accept-tsk_1", accept.header("Idempotency-key"), "接单的幂等键");
        assertEquals("Bearer " + ImServiceFixture.TOKEN, accept.header("Authorization"));

        AgentImTaskEntity task = f.tasks.findByImTaskId("tsk_1");
        assertEquals(STATUS_ACCEPTED, task.getStatus());
        assertEquals("shihao", task.getRequesterUsername(), "发起人解析成了 WorkHub 账号");
        assertEquals("石浩", task.getSenderDisplayName());
        assertEquals("@石浩分身 帮我查一下青松 12 月 30 日的排期", task.getTriggerText());
        assertEquals(LocalDateTime.of(2026, 12, 24, 10, 4, 0), task.getImAcceptBefore(), "平台的接单截止");
        assertEquals(LocalDateTime.of(2026, 12, 25, 10, 0, 5), task.getImDeadlineAt(), "平台给的完成截止");
        assertEquals(NOW.plusSeconds(seconds), task.getAcceptedAt());
        assertEquals(List.of("tsk_1"), processor.started, "接单后立即交给任务处理发起一轮");
        assertTrue(f.audits.stream().anyMatch(audit -> audit.startsWith("ACCEPT")));
        assertFalse(String.join("\n", f.audits).contains("青松"), "审计里不记群消息原文");
    }

    @Test
    void theSameTaskPulledAgainIsRecordedAndAcceptedOnlyOnce() {
        withProcessor();
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        // 平台把同一条任务连续列在待接里好几轮
        platform.tasks(ImFakePlatform.task("tsk_1", "shihao", "石浩", "在吗")).accept("tsk_1");

        for (int round = 0; round < 8; round++) tick();

        assertTrue(count(TASKS) >= 3, "至少拉到了三次");
        assertEquals(1, f.db.count("pm_agent_integration_task"), "只产生一条任务记录");
        assertEquals(1, platform.count("POST", "/agent/v1/tasks/tsk_1/accept"), "只接单一次");
        assertEquals(List.of("tsk_1"), processor.started, "只交给任务处理一次");
    }

    @Test
    void aTaskLeftReceivedByAnInterruptedRunIsResumedOnTheNextPoll() {
        withProcessor();
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        // 上一轮落了库还没来得及接单就中断了（例如重启）
        f.task(binding.getId(), "tsk_leftover", STATUS_RECEIVED, null, NOW.minusSeconds(3));
        platform.tasks(ImFakePlatform.task("tsk_leftover", "shihao", "石浩", "在吗")).accept("tsk_leftover");

        tick();

        assertEquals(STATUS_ACCEPTED, f.tasks.findByImTaskId("tsk_leftover").getStatus(), "平台还列着它，接着接单");
        assertEquals(1, f.db.count("pm_agent_integration_task"), "不会再插一条");
        assertEquals(List.of("tsk_leftover"), processor.started);
    }

    @Test
    void anUnmappedRequesterIsRejectedReportedToImAndNeverStarted() {
        withProcessor();
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        platform.tasks(ImFakePlatform.task("tsk_1", "zhangsan", "张三", "@石浩分身 在吗"))
                .accept("tsk_1")
                .json("POST", "/agent/v1/tasks/tsk_1/fail", "{\"status\":\"failed\"}");

        tick();

        AgentImTaskEntity task = f.tasks.findByImTaskId("tsk_1");
        assertEquals(STATUS_REJECTED, task.getStatus());
        assertEquals("UNMAPPED_REQUESTER", task.getFailureCode());
        assertNull(task.getRequesterUsername(), "没对应上时不写 requester_username，这个标识才会进「待对应」");
        assertEquals(ImTaskService.unmappedMessage("zhangsan"), task.getFailureMessage());

        var fail = platform.last("POST", "/agent/v1/tasks/tsk_1/fail");
        assertNotNull(fail, "向接入平台报了失败");
        JsonNode body = ImServiceFixture.JSON.readTree(fail.body());
        assertEquals("unsupported", body.path("reason").asText());
        assertEquals(ImTaskService.unmappedMessage("zhangsan"), body.path("message").asText());
        String message = body.path("message").asText();
        assertTrue(message.contains("zhangsan"), "提示里有他的平台标识");
        assertTrue(message.contains("先开通") && message.contains("Agent 接入管理"), "提示里写了该怎么办");
        assertEquals("wh-fail-tsk_1", fail.header("Idempotency-key"));

        assertTrue(processor.started.isEmpty(), "数字员工没有运行");
        assertTrue(f.identities.listUnmapped().stream().anyMatch(view -> view.platformUserId().equals("zhangsan")), "进了待对应列表");
        assertTrue(f.audits.stream().anyMatch(audit -> audit.startsWith("REJECT")));
        assertFalse(String.join("\n", f.audits).contains("在吗"), "审计里不记群消息原文");
    }

    @Test
    void anAcceptConflictIsResolvedByRecheckingTheTask() {
        withProcessor();
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        platform.tasks(ImFakePlatform.task("tsk_1", "shihao", "石浩", "在吗"));
        // 平台说已被接单，本方记录还停在「已收到」：是别的程序接走了这个任务
        platform.route("POST", "/agent/v1/tasks/tsk_1/accept",
                recorded -> Reply.json(409, "{\"error\":{\"code\":\"ALREADY_ACCEPTED\",\"message\":\"taken\"}}"));
        platform.json("GET", "/agent/v1/tasks/tsk_1", "{\"taskId\":\"tsk_1\",\"status\":\"accepted\"}");

        tick();
        tick();
        tick();
        tick();

        assertEquals(STATUS_DUPLICATE, f.tasks.findByImTaskId("tsk_1").getStatus(), "记为重复并放弃");
        assertEquals(1, platform.count("GET", "/agent/v1/tasks/tsk_1"), "接单遇到 409 后重查了一次任务");
        assertEquals(1, platform.count("POST", "/agent/v1/tasks/tsk_1/accept"), "放弃后不再接单");
        assertTrue(processor.started.isEmpty());
    }

    @Test
    void anAcceptThatTimesOutIsConfirmedByRecheckingTheTask() throws Exception {
        withProcessor();
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        service = f.taskService(ImServiceFixture.clientWithTimeout(Duration.ofMillis(300)));
        service.setProcessor(processor);
        platform.tasks(ImFakePlatform.task("tsk_slow", "shihao", "石浩", "在吗"));
        // 平台处理了接单，只是回得比客户端的超时慢
        platform.route("POST", "/agent/v1/tasks/tsk_slow/accept", recorded -> {
            Thread.sleep(900);
            return Reply.json(200, "{\"status\":\"accepted\",\"deadlineAt\":\"2026-12-25T10:00:05Z\"}");
        });
        platform.json("GET", "/agent/v1/tasks/tsk_slow",
                "{\"taskId\":\"tsk_slow\",\"status\":\"accepted\",\"deadlineAt\":\"2026-12-25T10:00:05Z\"}");

        tick();

        assertEquals(STATUS_ACCEPTED, f.tasks.findByImTaskId("tsk_slow").getStatus(), "重查到已接单，按本方接单继续");
        assertEquals(LocalDateTime.of(2026, 12, 25, 10, 0, 5), f.tasks.findByImTaskId("tsk_slow").getImDeadlineAt());
        assertEquals(List.of("tsk_slow"), processor.started);
    }

    @Test
    void anAcceptThatTimesOutWhileTheTaskIsStillPendingIsRetriedOnTheNextPoll() {
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        service = f.taskService(ImServiceFixture.clientWithTimeout(Duration.ofMillis(300)));
        platform.tasks(ImFakePlatform.task("tsk_pending", "shihao", "石浩", "在吗"));
        platform.route("POST", "/agent/v1/tasks/tsk_pending/accept", recorded -> {
            Thread.sleep(900);
            return Reply.json(200, "{\"status\":\"accepted\"}");
        });
        platform.json("GET", "/agent/v1/tasks/tsk_pending", "{\"taskId\":\"tsk_pending\",\"status\":\"pending\"}");

        tick();

        assertEquals(STATUS_RECEIVED, f.tasks.findByImTaskId("tsk_pending").getStatus(), "仍待接：留在「已收到」，下一轮再试");
        assertNull(f.tasks.findByImTaskId("tsk_pending").getAcceptedAt());
    }

    // ================= 对账 =================

    @Test
    void reconcileStartsTasksThatWereAcceptedButNeverStarted() {
        withProcessor();
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        // 把一条任务手工改成「已接单、未发起」
        f.task(binding.getId(), "tsk_stuck", STATUS_ACCEPTED, NOW.minusMinutes(2), NOW.minusMinutes(2));
        f.task(binding.getId(), "tsk_fresh", STATUS_ACCEPTED, NOW.minusSeconds(10), NOW.minusSeconds(10));

        tick();

        assertEquals(List.of("tsk_stuck"), processor.started, "超过 1 分钟没发起的下一次运行补做；刚接下的还不急");
        tick();
        assertEquals(List.of("tsk_stuck"), processor.started, "10 秒内不重复交给处理方");
    }

    @Test
    void reconcileStopsHandingOverWhenTheConcurrentLimitIsReached() {
        withProcessor();
        f.configValues.put("maxConcurrentTasks", "1");
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        f.task(binding.getId(), "tsk_running", STATUS_QUEUED, NOW.minusMinutes(5), NOW.minusMinutes(5));
        f.task(binding.getId(), "tsk_waiting", STATUS_ACCEPTED, NOW.minusMinutes(2), NOW.minusMinutes(2));

        tick();

        assertTrue(processor.started.isEmpty(), "全局已有 1 个在跑，超出的停在已接单等有空位");
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET status='REPORTED' WHERE platform_task_id='tsk_running'");
        tick();
        tick();
        assertEquals(List.of("tsk_waiting"), processor.started, "有空位后由对账发起，没有丢失");
    }

    @Test
    void reconcileSettlesFinishedRunsAndRetriesFailedReportsWithBackoff() {
        withProcessor();
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        // 手工改成「已结束、未交回」
        queued(binding, "tsk_done", "COMPLETED");
        queued(binding, "tsk_crashed", "FAILED");
        queued(binding, "tsk_still_running", "RUNNING");
        f.task(binding.getId(), "tsk_report_due", STATUS_REPORT_FAILED, NOW.minusMinutes(20), NOW.minusMinutes(10));
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET report_attempts=3 WHERE platform_task_id='tsk_report_due'");
        f.task(binding.getId(), "tsk_report_waiting", STATUS_REPORT_FAILED, NOW.minusMinutes(5), NOW.minusSeconds(30));
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET report_attempts=1 WHERE platform_task_id='tsk_report_waiting'");

        tick();

        assertEquals(Set.of("tsk_done", "tsk_crashed", "tsk_report_due"), Set.copyOf(processor.settled),
                "轮次已结束没交回的交回；交回失败的按 1、2、5、15 分钟退避重试，刚失败的还不急");
    }

    @Test
    void tasksThePlatformStoppedWaitingForAreExpiredAndAudited() {
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        AgentImTaskEntity stale = f.task(binding.getId(), "tsk_stale", STATUS_RECEIVED, null, NOW.minusMinutes(6));
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET platform_accept_before=? WHERE id=?", NOW.minusSeconds(30), stale.getId());
        f.task(binding.getId(), "tsk_waiting", STATUS_RECEIVED, null, NOW);

        tick();

        AgentImTaskEntity expired = f.tasks.findById(stale.getId());
        assertEquals(STATUS_EXPIRED, expired.getStatus());
        assertEquals("ACCEPT_EXPIRED", expired.getFailureCode());
        assertEquals(NOW, expired.getCompletedAt());
        assertEquals(STATUS_RECEIVED, f.tasks.findByImTaskId("tsk_waiting").getStatus(), "接单窗口还没过的不过期");
        assertTrue(f.audits.stream().anyMatch(audit -> audit.startsWith("EXPIRE")));
    }

    @Test
    void withoutAProcessorEverythingUpToAcceptingStillWorksAndReconcileSkipsSafely() {
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        platform.tasks(ImFakePlatform.task("tsk_1", "shihao", "石浩", "在吗")).accept("tsk_1");
        f.task(binding.getId(), "tsk_stuck", STATUS_ACCEPTED, NOW.minusMinutes(2), NOW.minusMinutes(2));
        queued(binding, "tsk_done", "COMPLETED");
        f.task(binding.getId(), "tsk_failed_report", STATUS_REPORT_FAILED, NOW.minusMinutes(20), NOW.minusMinutes(20));

        tick();
        tick();

        assertEquals(STATUS_ACCEPTED, f.tasks.findByImTaskId("tsk_1").getStatus(), "任务照常落库、接单");
        assertEquals(STATUS_ACCEPTED, f.tasks.findByImTaskId("tsk_stuck").getStatus(), "停在已接单等 T-09");
        assertEquals(STATUS_QUEUED, f.tasks.findByImTaskId("tsk_done").getStatus());
        assertEquals(STATUS_REPORT_FAILED, f.tasks.findByImTaskId("tsk_failed_report").getStatus());
    }

    @Test
    void settlingARunHandsItsTaskToTheProcessor() {
        withProcessor();
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        queued(binding, "tsk_done", "COMPLETED");

        service.settle("run-tsk_done");

        assertEquals(List.of("tsk_done"), processor.settled);
        service.settle("run-nobody");
        service.settle(null);
        assertEquals(List.of("tsk_done"), processor.settled);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theProcessorIsTakenFromTheContainerOnlyWhenAnImplementationIsRegistered() {
        AgentImBindingEntity binding = f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        queued(binding, "tsk_done", "COMPLETED");
        queued(binding, "tsk_crashed", "FAILED");
        ObjectProvider<ImTaskProcessor> container = mock(ObjectProvider.class);
        service.setProcessors(container);

        service.settle("run-tsk_done");
        tick();

        assertEquals(STATUS_QUEUED, f.tasks.findByImTaskId("tsk_done").getStatus(),
                "T-09 还没有实现类：任务原地等待，不报错，连接器照常");

        RecordingProcessor registered = new RecordingProcessor();
        when(container.getIfAvailable()).thenReturn(registered);
        tick();

        assertEquals(List.of("tsk_done", "tsk_crashed"), registered.settled, "实现类登记进容器后，对账把等着的任务补交上去");
    }

    // ================= 密钥失效、平台调不通 =================

    @Test
    void aRejectedTokenStopsHeartbeatAndPollingAndNotifiesManagersOnce() {
        withProcessor();
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        // 上一次心跳在 13 秒前：超过 15 × 0.8 = 12 秒，这一轮该发心跳了
        f.bindings.markOnline(f.bindings.findByImAgentId(PLATFORM_AGENT).getId(), NOW.minusSeconds(13));
        platform.route("POST", "/agent/v1/heartbeat",
                recorded -> Reply.json(401, "{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"revoked\"}}"));

        tick();

        AgentImBindingEntity binding = f.bindings.findByImAgentId(PLATFORM_AGENT);
        assertEquals(STATUS_TOKEN_INVALID, binding.getStatus(), "平台返回 401 后绑定变为 TOKEN_INVALID");
        assertEquals(Boolean.FALSE, binding.getImOnline());
        assertEquals(List.of(HEARTBEAT), platform.requests.stream().map(r -> r.method() + " " + r.path()).toList(),
                "心跳被拒后这一轮不再拉任务");
        verify(f.notifications, times(1)).createSystemNotification(eq("admin"), eq("AGENT_INTEGRATION_AGENT"), any(), any(), isNull(),
                isNull(), startsWith("agent-integration-token-invalid-"));

        platform.forgetRequests();
        tick();
        tick();
        assertTrue(platform.requests.isEmpty(), "不再心跳和轮询");
        verify(f.notifications, times(1)).createSystemNotification(eq("admin"), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRejectedTokenWhilePollingStopsTheBindingToo() {
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        platform.route("GET", "/agent/v1/tasks", recorded -> Reply.json(403, "{\"error\":{\"code\":\"FORBIDDEN\",\"message\":\"revoked\"}}"));

        tick();

        assertEquals(STATUS_TOKEN_INVALID, f.bindings.findByImAgentId(PLATFORM_AGENT).getStatus(), "403 同样算密钥失效");
        verify(f.notifications, times(1)).createSystemNotification(eq("admin"), any(), any(), any(), any(), any(), any());
    }

    @Test
    void platformOutagesBackOffExponentiallyAndRecover() {
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        AtomicBoolean down = new AtomicBoolean(true);
        platform.route("POST", "/agent/v1/heartbeat", recorded -> down.get()
                ? Reply.json(500, "{\"error\":{\"code\":\"INTERNAL\",\"message\":\"boom\"}}")
                : Reply.json(200, ONLINE));

        tick();                                                   // 0 秒：第 1 次失败，退避 2 秒
        assertEquals(1, count(HEARTBEAT));
        assertEquals(Boolean.FALSE, f.bindings.findByImAgentId(PLATFORM_AGENT).getImOnline());
        tick();                                                   // 1 秒：退避中
        assertEquals(1, count(HEARTBEAT));
        tick();                                                   // 2 秒：第 2 次失败，退避 4 秒
        assertEquals(2, count(HEARTBEAT));
        tick();
        tick();
        tick();                                                   // 3、4、5 秒：退避中
        assertEquals(2, count(HEARTBEAT));
        tick();                                                   // 6 秒：第 3 次失败，退避 8 秒
        assertEquals(3, count(HEARTBEAT));
        for (int second = 7; second <= 13; second++) tick();
        assertEquals(3, count(HEARTBEAT));

        down.set(false);
        tick();                                                   // 14 秒：恢复
        assertEquals(4, count(HEARTBEAT));
        assertEquals(Boolean.TRUE, f.bindings.findByImAgentId(PLATFORM_AGENT).getImOnline());
        assertEquals(NOW.plusSeconds(14), f.bindings.findByImAgentId(PLATFORM_AGENT).getLastHeartbeatAt());
    }

    @Test
    void aBindingWhoseTokenCannotBeDecryptedIsTreatedAsTokenInvalid() {
        f.bound(f.agent("周报助手", "shihao", true, "说明"), PLATFORM_AGENT, null);
        f.db.jdbc.update("UPDATE pm_agent_integration_binding SET platform_token_encrypted=? WHERE platform_agent_id=?", "mcp:v1:not-a-real-cipher", PLATFORM_AGENT);

        tick();

        assertEquals(STATUS_TOKEN_INVALID, f.bindings.findByImAgentId(PLATFORM_AGENT).getStatus());
        assertTrue(platform.requests.isEmpty(), "解不开密钥就不发请求");
    }

    // ================= 任务列表 =================

    @Test
    void taskPageIsNewestFirstWithClippedTextAndResolvedNames() {
        String agentId = f.agent("周报助手", "shihao", true, "说明");
        AgentImBindingEntity binding = f.bound(agentId, PLATFORM_AGENT, null);
        f.task(binding.getId(), "tsk_old", STATUS_REPORTED, NOW.minusMinutes(30), NOW.minusMinutes(29));
        AgentImTaskEntity longText = f.task(binding.getId(), "tsk_new", STATUS_ACCEPTED, NOW.minusMinutes(1), NOW);
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET trigger_text=? WHERE id=?", "长".repeat(500), longText.getId());
        AgentImTaskEntity stranger = f.task(binding.getId(), "tsk_middle", STATUS_REJECTED, NOW.minusMinutes(10), NOW.minusMinutes(10));
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET requester_username=NULL, sender_display_name='张三', "
                + "failure_code='UNMAPPED_REQUESTER' WHERE id=?", stranger.getId());

        var page = service.listTasks(agentId, "shihao", 1, 2);

        assertEquals(3, page.total());
        assertEquals(List.of("tsk_new", "tsk_middle"), page.items().stream().map(item -> item.platformTaskId()).toList(), "新的在前");
        var newest = page.items().getFirst();
        assertEquals(200, newest.triggerText().length(), "triggerText 截到 200 字");
        assertEquals("shihao", newest.requesterUserName());
        assertEquals("石浩", newest.requesterDisplayName(), "WorkHub 账号的显示名");
        assertEquals("grp_workhub", newest.platformGroupId());
        assertEquals("WorkHub分身联调测试", newest.platformGroupName(), "群名取自平台此刻的 /me");
        assertEquals(STATUS_ACCEPTED, newest.status());
        assertEquals(NOW.minusMinutes(1), newest.acceptedAt());
        assertEquals("张三", page.items().get(1).requesterDisplayName(), "没对应上时是接入平台里的显示名");
        assertEquals("UNMAPPED_REQUESTER", page.items().get(1).failureCode());

        assertEquals(1, service.listTasks(agentId, "shihao", 2, 2).items().size());
        assertEquals(0, service.listTasks(agentId, "shihao", 5, 2).items().size());
        assertEquals(3, service.listTasks(agentId, "admin", 1, 20).items().size(), "持 agent:manage 的人也能看");
        assertThrows(AccessDeniedException.class, () -> service.listTasks(agentId, "wangwu", 1, 20));
    }

    @Test
    void anAgentWithoutABindingHasAnEmptyTaskPage() {
        String agentId = f.agent("周报助手", "shihao", true, "说明");

        var page = service.listTasks(agentId, "shihao", 1, 20);

        assertEquals(0, page.total());
        assertTrue(page.items().isEmpty());
        assertTrue(platform.requests.isEmpty(), "没有绑定就不去调平台");
    }

    // ================= 工具 =================

    /** 记录调用的任务处理（T-09 的替身）：不改任务状态。 */
    private static final class RecordingProcessor implements ImTaskProcessor {
        final List<String> started = new ArrayList<>();
        final List<String> settled = new ArrayList<>();

        @Override
        public boolean start(AgentImTaskEntity task) {
            started.add(task.getImTaskId());
            return true;
        }

        @Override
        public boolean settle(AgentImTaskEntity task) {
            settled.add(task.getImTaskId());
            return true;
        }
    }

    private void withProcessor() {
        processor = new RecordingProcessor();
        service.setProcessor(processor);
    }

    /** 连接器跑一轮，时钟往前拨 1 秒。 */
    private void tick() {
        service.tick();
        clock.advance(STEP);
    }

    private int count(String methodAndPath) {
        String[] parts = methodAndPath.split(" ");
        return platform.count(parts[0], parts[1]);
    }

    private String accepted(String imTaskId) {
        AgentImTaskEntity task = f.tasks.findByImTaskId(imTaskId);
        return task == null ? null : task.getStatus();
    }

    /** 把一条任务手工改成「已发起」，并给它的轮次一个终态。 */
    private void queued(AgentImBindingEntity binding, String imTaskId, String runStatus) {
        AgentImTaskEntity task = f.task(binding.getId(), imTaskId, STATUS_QUEUED, NOW.minusMinutes(30), NOW.minusMinutes(30));
        f.db.jdbc.update("INSERT INTO pm_agent_run (id, agent_id, status) VALUES (?, ?, ?)", "run-" + imTaskId,
                binding.getAgentId(), runStatus);
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET run_id=? WHERE id=?", "run-" + imTaskId, task.getId());
    }
}
