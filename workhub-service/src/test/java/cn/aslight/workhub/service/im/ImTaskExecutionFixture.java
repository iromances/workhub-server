package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentImGroupSettingMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse;
import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse.Model;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService.Selection;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentConversationService.SystemTurn;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.agent.AgentWorkspaceService;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.im.ImFakePlatform.Reply;
import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_QUEUED;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-09 服务层测试的装配，叠在 {@link ImServiceFixture} 上：真实的任务表、群设置表、绑定服务、出站客户端、
 * 脱敏器、模型取值、附件处理和任务处理；数字员工的运行时用替身——发轮次（{@code startImTurn}）、派发（{@code drain}）、
 * 轮次记录（内存里的一张表）、员工工作区（临时目录）。连接器服务接的是真实的任务处理，可以整条链路跑。
 *
 * <p>用例让一轮「跑完」的办法是改内存里的轮次记录，再调连接器的 {@code settle(runId)}——与轮次结束钩子（AgentTurnHooks.afterTurn）
 * 走的是同一个入口。每次这么做之前把时钟往前拨 11 秒：连接器对同一个任务 10 秒内不重复交接。
 */
final class ImTaskExecutionFixture implements AutoCloseable {
    static final LocalDateTime NOW = ImServiceFixture.NOW;
    static final String PLATFORM_AGENT = "agt_shihao_001";
    static final Duration SETTLE_DELAY = Duration.ofSeconds(11);
    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED");

    final ImServiceFixture f;
    final ImFakePlatform platform;
    final ImTestClock clock;
    final AgentImGroupSettingMapper groupSettings;
    final Map<String, FakeRun> runs = new ConcurrentHashMap<>();
    /** imTaskId → 交给数字员工的输入。 */
    final Map<String, String> prompts = new ConcurrentHashMap<>();
    /** imTaskId → 发轮次时指定的模型；没有记录表示沿用员工自己的模型。 */
    final Map<String, Selection> selections = new ConcurrentHashMap<>();
    final AtomicInteger drains = new AtomicInteger();
    /** 发轮次时要抛的异常（用例按需设）。 */
    final AtomicReference<RuntimeException> startFailure = new AtomicReference<>();
    final AgentConversationService conversations = mock(AgentConversationService.class);
    final AgentExecutionCoordinator coordinator = mock(AgentExecutionCoordinator.class);
    final AgentWorkspaceService workspaces = mock(AgentWorkspaceService.class);
    final AiProviderConfigService providers = mock(AiProviderConfigService.class);
    final AiProviderConfigEntity provider = new AiProviderConfigEntity();
    final Path workspaceRoot;
    final ImAgentSettings settings;
    final ImResultMasker masker = new ImResultMasker(new McpExternalOutputMasker(null));
    final ImTaskExecutionService processor;
    final ImTaskService connector;
    String agentId;
    AgentImBindingEntity binding;

    private ImTaskExecutionFixture() throws IOException {
        f = ImServiceFixture.start();
        platform = f.platform;
        clock = f.clock;
        groupSettings = f.db.mapper(AgentImGroupSettingMapper.class);
        workspaceRoot = Files.createTempDirectory("wh-im-execution-");
        // 平台的兜底应答：接单、交回、报失败一律成功。群上下文默认是空的——没有本次 @ 的那条消息，任务处理会转去查任务本身，
        // 查任务返回一条没有附件的任务。用例按需用精确路由覆盖
        platform.route("POST", recorded -> Reply.json(200, "{\"status\":\"ok\"}"));
        platform.route("GET", recorded -> {
            String path = recorded.path();
            if (path.endsWith("/context")) return Reply.json(200, "{\"groupId\":\"grp_workhub\",\"messages\":[]}");
            if (path.startsWith("/agent/v1/tasks/")) {
                return Reply.json(200, ImFakePlatform.task(path.substring("/agent/v1/tasks/".length()), "shihao", "石浩",
                        "@石浩分身 帮我查一下").replace("\"status\":\"pending\"", "\"status\":\"accepted\""));
            }
            return Reply.json(404, "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"no route\"}}");
        });
        platform.tasks();

        // 轮次记录放在内存里：数字员工运行时的替身。pm_agent_run 里同时放一行只有状态的最小记录，对账的几条查询要连这张表
        when(f.agents.findRun(anyString())).thenAnswer(call -> entity(runs.get(call.<String>getArgument(0))));
        when(f.agents.lockRun(anyString())).thenAnswer(call -> entity(runs.get(call.<String>getArgument(0))));
        when(f.agents.requestCancel(anyString(), anyLong(), any())).thenAnswer(call -> {
            FakeRun run = runs.get(call.<String>getArgument(0));
            if (run == null || run.version != call.<Long>getArgument(1) || TERMINAL.contains(run.status)) return 0;
            run.cancelRequested = true;
            run.version++;
            run.status("RUNNING".equals(run.status()) ? "CANCELLING" : "CANCELLED");
            return 1;
        });
        when(f.agents.insertEvent(any())).thenReturn(1);
        when(f.agents.nextEventOrdinal(anyString())).thenReturn(1L);

        when(conversations.startImTurn(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            RuntimeException failure = startFailure.get();
            if (failure != null) throw failure;
            String imTaskId = call.getArgument(1);
            Selection selection = call.getArgument(5);
            FakeRun run = new FakeRun(f.db.jdbc, "run-" + imTaskId, call.getArgument(0), call.getArgument(4),
                    selection == null ? ImServiceFixture.MODEL : selection.model());
            runs.put(run.id, run);
            prompts.put(imTaskId, call.getArgument(3));
            // ConcurrentHashMap 不收空值：沿用员工自己的模型时没有记录
            if (selection != null) selections.put(imTaskId, selection);
            return new SystemTurn("conv-" + imTaskId, "msg-" + imTaskId, run.entity());
        });
        when(workspaces.ensureWorkspace(anyString())).thenAnswer(call ->
                Files.createDirectories(workspaceRoot.resolve(call.<String>getArgument(0))));

        doAnswer(call -> {
            drains.incrementAndGet();
            return null;
        }).when(coordinator).drain();

        provider.setId(7L);
        provider.setEnabled(true);
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        when(providers.requireExisting(anyLong())).thenReturn(provider);
        when(providers.getEnabledById(anyLong())).thenReturn(provider);
        var configs = mock(SysConfigService.class);
        when(configs.findPlainValues("agent.integration")).thenReturn(f.configValues);
        settings = new ImAgentSettings(configs);

        processor = new ImTaskExecutionService(f.tasks, f.bindings, f.agents, f.bindingService, f.client, settings, masker,
                new ImTaskModels(groupSettings, f.models, providers, settings, ImServiceFixture.JSON),
                new ImTaskAttachments(f.client, workspaces), conversations, coordinator, f.db.transactions,
                ImServiceFixture.JSON, clock, Runnable::run);
        connector = f.taskService();
        connector.setProcessor(processor);
    }

    static ImTaskExecutionFixture start() {
        try {
            return new ImTaskExecutionFixture();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** 建一个归属人是 owner 的员工，并绑到假平台的分身上。 */
    void bound(String owner) {
        agentId = f.agent("石浩分身", owner, true, "替归属人回答同事的日常问题");
        binding = f.bound(agentId, PLATFORM_AGENT, null);
    }

    /** 连接器跑一轮，时钟往前拨 1 秒。 */
    void tick() {
        connector.tick();
        clock.advance(Duration.ofSeconds(1));
    }

    /** 把时钟拨到 NOW 加 offset，连接器跑一轮。 */
    void at(Duration offset) {
        clock.set(NOW.toInstant(java.time.ZoneOffset.UTC).plus(offset));
        connector.tick();
    }

    /** 平台返回的群上下文：messages 是已经拼好的 JSON 数组元素。 */
    void context(String imTaskId, String... messages) {
        platform.json("GET", "/agent/v1/tasks/" + imTaskId + "/context",
                "{\"groupId\":\"grp_workhub\",\"triggerMessageId\":\"msg_" + imTaskId + "\",\"messages\":["
                        + String.join(",", messages) + "]}");
    }

    /** 群里的一条消息。 */
    static String message(String messageId, long seq, String time, String senderId, String senderName, String text) {
        return message(messageId, seq, time, senderId, senderName, text, "[]");
    }

    static String message(String messageId, long seq, String time, String senderId, String senderName, String text,
                          String attachments) {
        return "{\"messageId\":\"" + messageId + "\",\"groupId\":\"grp_workhub\",\"seq\":" + seq
                + ",\"sentAt\":\"2026-12-24T" + time + "Z\",\"sender\":{\"type\":\"user\",\"id\":\"" + senderId
                + "\",\"displayName\":\"" + senderName + "\"},\"text\":\"" + text + "\",\"attachments\":" + attachments
                + ",\"mentions\":[],\"quote\":null}";
    }

    static String attachment(String fileId, String fileName, String content, String mimeType) {
        return attachment(fileId, fileName, mimeType, content.getBytes(StandardCharsets.UTF_8).length, sha(content));
    }

    /** 平台对一个附件的描述，大小和校验值由用例给（用来模拟对不上的情况）。 */
    static String attachment(String fileId, String fileName, String mimeType, long sizeBytes, String sha256) {
        return "{\"fileId\":\"" + fileId + "\",\"fileName\":\"" + fileName + "\",\"sizeBytes\":" + sizeBytes
                + ",\"sha256\":\"" + sha256 + "\",\"mimeType\":\"" + mimeType + "\"}";
    }

    /** 平台对一个附件的应答。 */
    void file(String fileId, String content) {
        platform.json("GET", "/agent/v1/files/" + fileId, content);
    }

    /** 接单时平台给的完成截止（相对 NOW 的偏移）。 */
    void acceptWithDeadline(String imTaskId, Duration deadline) {
        platform.json("POST", "/agent/v1/tasks/" + imTaskId + "/accept",
                "{\"status\":\"accepted\",\"deadlineAt\":\"" + NOW.plus(deadline).toInstant(java.time.ZoneOffset.UTC) + "\"}");
    }

    /** 模型目录：这些模型都在员工当前的接入上，默认推理强度 high。 */
    void catalog(String... names) {
        List<Model> models = Arrays.stream(names).map(name -> new Model(name, List.of("high", "low"), "high")).toList();
        when(f.models.options(anyString(), anyBoolean(), anyString())).thenReturn(
                new AgentConfigurationModelsResponse(models, false, names[0], "high", true));
    }

    /** 执行器领走这一轮：状态变为执行中。 */
    FakeRun claim(String imTaskId) {
        FakeRun run = runs.get("run-" + imTaskId);
        run.status("RUNNING");
        return run;
    }

    /** 这一轮跑完，有了答复；轮次结束的钩子把任务交回来收口。 */
    void complete(String imTaskId, String text) {
        FakeRun run = runs.get("run-" + imTaskId);
        run.status("COMPLETED");
        run.resultText = text;
        settledByHook(run.id);
    }

    /** 这一轮跑失败；钩子把任务交回来收口。 */
    void failRun(String imTaskId, String error) {
        FakeRun run = runs.get("run-" + imTaskId);
        run.status("FAILED");
        run.errorMessage = error;
        settledByHook(run.id);
    }

    /** 请求停止之后执行器确认进程已停，按取消收尾。 */
    void cancelConfirmed(String imTaskId) {
        runs.get("run-" + imTaskId).status("CANCELLED");
        settledByHook("run-" + imTaskId);
    }

    /** 一条「已发起」的任务，它的轮次在内存里是 runStatus（COMPLETED、FAILED 等），可以带最终文本或失败原因。 */
    FakeRun queuedWithRun(String imTaskId, String runStatus, String text) {
        AgentImTaskEntity task = f.task(binding.getId(), imTaskId, STATUS_QUEUED, NOW.minusMinutes(30), NOW.minusMinutes(30));
        FakeRun run = new FakeRun(f.db.jdbc, "run-" + imTaskId, agentId, "shihao", ImServiceFixture.MODEL);
        runs.put(run.id, run);
        run.status(runStatus);
        if ("COMPLETED".equals(runStatus)) run.resultText = text;
        else run.errorMessage = text;
        f.db.jdbc.update("UPDATE pm_agent_integration_task SET run_id=? WHERE id=?", run.id, task.getId());
        return run;
    }

    /** 轮次结束钩子（AgentTurnHooks.afterTurn）把这一轮交回连接器收口。 */
    void settledByHook(String runId) {
        clock.advance(SETTLE_DELAY);
        connector.settle(runId);
    }

    AgentImTaskEntity task(String imTaskId) {
        return f.tasks.findByImTaskId(imTaskId);
    }

    /** 某个状态下的任务号，按插入顺序。 */
    List<String> tasksWithStatus(String status) {
        return f.db.jdbc.query("SELECT platform_task_id FROM pm_agent_integration_task WHERE status=? ORDER BY id", (row, index) -> row.getString(1), status);
    }

    JsonNode lastBody(String method, String path) {
        ImFakePlatform.Recorded recorded = platform.last(method, path);
        return recorded == null ? null : ImServiceFixture.JSON.readTree(recorded.body());
    }

    String completePath(String imTaskId) {
        return "/agent/v1/tasks/" + imTaskId + "/complete";
    }

    String failPath(String imTaskId) {
        return "/agent/v1/tasks/" + imTaskId + "/fail";
    }

    Path attachmentDirectory(String imTaskId) {
        return workspaceRoot.resolve(agentId).resolve(ImTaskAttachments.DIRECTORY).resolve(imTaskId);
    }

    @Override
    public void close() throws Exception {
        f.close();
        try (Stream<Path> walk = Files.walk(workspaceRoot)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static AgentRunEntity entity(FakeRun run) {
        return run == null ? null : run.entity();
    }

    static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** 内存里的一条轮次记录（数字员工运行时的替身）。改状态用 {@link #status}，它会同步 pm_agent_run 里那一行。 */
    static final class FakeRun {
        final String id;
        final String agentId;
        final String requestedBy;
        final String model;
        private final JdbcTemplate jdbc;
        private volatile String status = "QUEUED";
        volatile boolean cancelRequested;
        volatile long version = 1;
        volatile String resultText;
        volatile String errorMessage;

        FakeRun(JdbcTemplate jdbc, String id, String agentId, String requestedBy, String model) {
            this.jdbc = jdbc;
            this.id = id;
            this.agentId = agentId;
            this.requestedBy = requestedBy;
            this.model = model;
            jdbc.update("INSERT INTO pm_agent_run (id, agent_id, status) VALUES (?,?,?)", id, agentId, status);
        }

        String status() {
            return status;
        }

        void status(String next) {
            status = next;
            jdbc.update("UPDATE pm_agent_run SET status=? WHERE id=?", next, id);
        }

        AgentRunEntity entity() {
            return new AgentRunEntity(id, agentId, "system:msg", requestedBy,
                    ImServiceFixture.JSON.writeValueAsString(new AgentConfiguration("石浩分身", "说明", 7L, model, List.of(), null, "high")),
                    "{}", "{}", status, 0, 0L, cancelRequested, null, null, null, resultText, errorMessage, version, NOW, NOW,
                    "conv-" + id, "msg-" + id, null);
        }
    }
}
