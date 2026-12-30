package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.im.AgentImBindingMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.agent.AgentPage;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.model.im.ImGroupView;
import cn.aslight.workhub.model.im.ImTaskView;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.im.ImAgentClient.ImAcceptance;
import cn.aslight.workhub.service.im.ImAgentClient.ImActor;
import cn.aslight.workhub.service.im.ImAgentClient.ImHeartbeat;
import cn.aslight.workhub.service.im.ImAgentClient.ImTask;
import cn.aslight.workhub.service.im.ImAgentClient.ImTrigger;
import cn.aslight.workhub.service.im.ImAgentClientException;
import cn.aslight.workhub.service.im.ImAgentClientException.Category;
import cn.aslight.workhub.service.im.ImAgentSettings.Settings;
import cn.aslight.workhub.service.im.ImIdentityService.Resolution;
import cn.aslight.workhub.service.im.ImIdentityService.Sender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 平台任务的接收与对账（REQ-f28567e3 T-08，Design 2.2、3.3、3.5、3.8）。连接器每一轮（{@link #tick}）对每个启用且由服务器运行的绑定
 * 发心跳、拉任务；拉到的任务先落库（platform_task_id 唯一，只处理一次），认出发起人，接单，然后交给 {@link ImTaskProcessor}（T-09 实现）；
 * 最后对一次账，把中断的步骤补做。发起轮次和交回结果本身不在这里。
 *
 * <p>平台调不通按指数退避重试，连续失败 5 次记一条告警日志，不停止重试；平台拒绝分身密钥（401/403）时把绑定置为 TOKEN_INVALID、
 * 停止心跳和轮询，并通知管理员（见 {@link ImBindingService#revoke}）。
 * 日志里只记条数、任务号、状态和错误类别，不记群消息原文，也不记密钥。
 */
@Service
public class ImTaskService {

    /** 发起人没对应上 WorkHub 账号（failure_code）。 */
    public static final String FAILURE_UNMAPPED_REQUESTER = "UNMAPPED_REQUESTER";
    /** 平台的接单窗口过了还没被接单（failure_code）。 */
    public static final String FAILURE_ACCEPT_EXPIRED = "ACCEPT_EXPIRED";
    /** 审计的对象类型；object_id 用任务记录的数字主键（平台任务号可能超过 object_id 的宽度）。 */
    static final String AUDIT_TYPE = "AGENT_INTEGRATION_TASK";
    /** 接单后超过这么久还没发起轮次的，对账补做。 */
    static final Duration START_GRACE = Duration.ofMinutes(1);
    /** 交回失败后的重试间隔（分钟）：第 n 次失败后等第 min(n, 4) 档。 */
    static final List<Long> REPORT_BACKOFF_MINUTES = List.of(1L, 2L, 5L, 15L);
    /** 对账把同一个任务交给处理方的最小间隔：处理方失败了又不改状态时，不会每一轮都去调平台。 */
    static final Duration HANDOVER_INTERVAL = Duration.ofSeconds(10);
    private static final int RECONCILE_LIMIT = 100;
    private static final int POLL_LIMIT = 50;
    /** 心跳按平台返回的间隔乘以它发送（Design 3.3）。 */
    private static final double HEARTBEAT_RATIO = 0.8;
    /** 轮询间隔之外再加 0 到 25% 的随机抖动，让各个绑定错开。 */
    private static final double POLL_JITTER = 0.25;
    private static final int MAX_BACKOFF_SECONDS = 60;
    private static final int ALERT_AFTER_FAILURES = 5;
    private static final int TRIGGER_TEXT_LIMIT = 200;
    private static final int PAGE_SIZE_LIMIT = 100;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final long DEFAULT_DEADLINE_HOURS = 24;
    private static final int MAX_SENDER_TEXT = 128;
    private static final int MAX_SHORT_TEXT = 64;
    private static final Logger log = LoggerFactory.getLogger(ImTaskService.class);

    private final AgentImBindingMapper bindings;
    private final AgentImTaskMapper tasks;
    private final AgentMapper agents;
    private final UserMapper users;
    private final ImIdentityService identities;
    private final ImBindingService bindingService;
    private final ImAgentClient client;
    private final ImAgentSettings settings;
    private final ObjectMapper json;
    private final Clock clock;
    private final String instanceId;
    /** 每个绑定的连续失败次数与退避截止时间。实例内的记忆，重启后清零。 */
    private final ConcurrentMap<Long, Failures> failures = new ConcurrentHashMap<>();
    /** 最近一次把某个任务交给处理方的时间，用来限制对账重交的频率。 */
    private final ConcurrentMap<Long, LocalDateTime> handovers = new ConcurrentHashMap<>();

    /**
     * 容器里任务处理（T-09 实现）的提供方。装配时只拿到提供方、不把实现类拉进来：轮次结束的钩子会反过来调本类的 settle，
     * 直接持有实现类容易和轮次执行形成循环依赖。每一次要交给任务处理时才取，容器里没有实现类就是「没有」。
     */
    private volatile ObjectProvider<ImTaskProcessor> processors;
    /** 不经容器直接指定的任务处理（测试或手工装配）；为空时再看容器里有没有。 */
    private volatile ImTaskProcessor processor;

    private record Failures(int count, LocalDateTime retryAt) {
    }

    @Autowired
    public ImTaskService(AgentImBindingMapper bindings, AgentImTaskMapper tasks, AgentMapper agents, UserMapper users,
                         ImIdentityService identities, ImBindingService bindingService, ImAgentClient client,
                         ImAgentSettings settings, ObjectMapper json) {
        this(bindings, tasks, agents, users, identities, bindingService, client, settings, json, Clock.systemUTC(), instanceId());
    }

    ImTaskService(AgentImBindingMapper bindings, AgentImTaskMapper tasks, AgentMapper agents, UserMapper users,
                  ImIdentityService identities, ImBindingService bindingService, ImAgentClient client,
                  ImAgentSettings settings, ObjectMapper json, Clock clock, String instanceId) {
        this.bindings = bindings;
        this.tasks = tasks;
        this.agents = agents;
        this.users = users;
        this.identities = identities;
        this.bindingService = bindingService;
        this.client = client;
        this.settings = settings;
        this.json = json;
        this.clock = clock;
        this.instanceId = instanceId;
    }

    /**
     * 任务处理（T-09）：容器里有 {@link ImTaskProcessor} 的实现类时由这里给。T-09 把实现类登记成 Bean 即可，
     * 连接器这边不用再改。还没有实现类时连接器照常心跳、拉任务、接单，任务停在「已接单」或「已结束」，等有了实现由对账补做。
     */
    @Autowired
    public void setProcessors(ObjectProvider<ImTaskProcessor> processors) {
        this.processors = processors;
    }

    /** 不经容器直接指定任务处理（测试或手工装配时用）；传 null 表示没有实现。 */
    public void setProcessor(ImTaskProcessor processor) {
        this.processor = processor;
    }

    /** 这次该用的任务处理：直接指定的优先，其次容器里的实现类；都没有返回 null。 */
    private ImTaskProcessor processor() {
        ImTaskProcessor direct = processor;
        if (direct != null) return direct;
        ObjectProvider<ImTaskProcessor> provider = processors;
        return provider == null ? null : provider.getIfAvailable();
    }

    /** 心跳里的实例标识（Design 3.3）：workhub-主机名。多个实例都发也无害。 */
    static String instanceId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            host = "unknown";
        }
        return "workhub-" + host.strip().replace(' ', '-');
    }

    // ================= 连接器每一轮 =================

    /**
     * 连接器每一轮。总开关 agent.integration.enabled 关着时直接返回，不读绑定、不发任何请求。
     * 打开时对每个启用且由服务器运行的绑定发心跳、拉任务、处理拉到的任务，最后对一次账。一个绑定出问题不影响其余的。
     */
    public void tick() {
        Settings config = settings.current();
        if (!config.enabled()) return;
        LocalDateTime now = now();
        bindings.markOfflineBefore(now.minusSeconds(ImBindingService.ONLINE_WINDOW_SECONDS));
        for (AgentImBindingEntity binding : bindings.listConnectorBindings()) {
            try {
                connect(binding, config, now);
            } catch (RuntimeException ex) {
                // 只记类型：别的异常的消息里难保不带请求内容
                log.warn("Agent 接入连接器处理一个绑定失败. bindingId={}, platformAgentId={}, errorType={}",
                        binding.getId(), binding.getImAgentId(), ex.getClass().getSimpleName());
            }
        }
        try {
            reconcile(config, now);
        } catch (RuntimeException ex) {
            log.warn("Agent 接入连接器对账失败. errorType={}", ex.getClass().getSimpleName());
        }
    }

    private void connect(AgentImBindingEntity binding, Settings config, LocalDateTime now) {
        Failures state = failures.get(binding.getId());
        if (state != null && state.retryAt() != null && now.isBefore(state.retryAt())) return;
        ImAccess access = bindingService.access(binding);
        if (access == null) {
            log.warn("平台 Agent 绑定的接入密钥解不开，按密钥失效处理. bindingId={}, platformAgentId={}", binding.getId(), binding.getImAgentId());
            bindingService.revoke(binding, "绑定的接入密钥解不开（主密钥可能已经更换）");
            return;
        }
        try {
            heartbeat(binding, access, now);
            poll(binding, access, config, now);
            failures.remove(binding.getId());
        } catch (ImAgentClientException ex) {
            if (ex.tokenInvalid()) {
                log.warn("接入平台拒绝了分身密钥，停止为这个绑定发心跳和拉任务. bindingId={}, platformAgentId={}",
                        binding.getId(), binding.getImAgentId());
                bindingService.revoke(binding, ex.getMessage());
                failures.remove(binding.getId());
                return;
            }
            backoff(binding, ex, now);
        }
    }

    /** 心跳节流：距上次成功不足「平台间隔 × 0.8」时不发。平台回复在线才把绑定记为在线。 */
    private void heartbeat(AgentImBindingEntity binding, ImAccess access, LocalDateTime now) {
        long intervalNanos = bindingService.heartbeatIntervalSeconds(binding) * 1_000_000_000L;
        LocalDateTime last = binding.getLastHeartbeatAt();
        if (last != null && now.isBefore(last.plusNanos((long) (intervalNanos * HEARTBEAT_RATIO)))) return;
        ImHeartbeat reply = client.heartbeat(access.gateway(), access.token(), instanceId);
        if (!reply.online()) {
            log.warn("接入平台没有确认心跳. bindingId={}, status={}", binding.getId(), reply.status());
            return;
        }
        bindings.markOnline(binding.getId(), now);
        bindingService.noteHeartbeatInterval(binding.getId(), reply.heartbeatIntervalSeconds());
    }

    /** 轮询节流：到了 next_poll_at 才拉，拉之前先把下一次记上（间隔加随机抖动），一轮里同一个绑定不会被重复拉。 */
    private void poll(AgentImBindingEntity binding, ImAccess access, Settings config, LocalDateTime now) {
        LocalDateTime next = binding.getNextPollAt();
        if (next != null && now.isBefore(next)) return;
        long interval = config.pollIntervalMs();
        long jitter = (long) (interval * POLL_JITTER * ThreadLocalRandom.current().nextDouble());
        bindings.scheduleNextPoll(binding.getId(), now.plusNanos((interval + jitter) * 1_000_000L));
        List<ImTask> pending = client.listPendingTasks(access.gateway(), access.token(), POLL_LIMIT);
        for (ImTask task : pending) {
            try {
                receive(binding, access, task, now);
            } catch (ImAgentClientException ex) {
                if (ex.tokenInvalid()) throw ex;
                log.warn("平台任务处理中调平台失败，下一轮重试. platformTaskId={}, category={}", task.taskId(), ex.category());
            } catch (RuntimeException ex) {
                log.warn("平台任务处理失败，下一轮重试. platformTaskId={}, errorType={}", task.taskId(), ex.getClass().getSimpleName());
            }
        }
    }

    /** 平台调不通：指数退避（2、4、8…最多 60 秒），连续失败 5 次记一条告警，不停止重试。 */
    private void backoff(AgentImBindingEntity binding, ImAgentClientException ex, LocalDateTime now) {
        Failures previous = failures.get(binding.getId());
        int count = (previous == null ? 0 : previous.count()) + 1;
        int seconds = (int) Math.min(1L << Math.min(count, 6), MAX_BACKOFF_SECONDS);
        failures.put(binding.getId(), new Failures(count, now.plusSeconds(seconds)));
        bindings.markOffline(binding.getId());
        if (count == ALERT_AFTER_FAILURES) {
            log.warn("接入平台连续 5 次调不通，继续按退避重试. bindingId={}, platformAgentId={}, category={}",
                    binding.getId(), binding.getImAgentId(), ex.category());
        }
    }

    // ================= 接收一个任务 =================

    /**
     * 处理从平台拉到的一个任务：落库 → 认出发起人 → 接单 → 交给任务处理发起一轮；发起人没对应上则向接入平台报失败并记 REJECTED。
     * 任务记录不是「已收到」时直接返回：别的实例刚插入的由它处理，已经处理过的不再处理。
     */
    void receive(AgentImBindingEntity binding, ImAccess access, ImTask task, LocalDateTime now) {
        AgentImTaskEntity record = record(binding, task, now);
        if (record == null || !AgentImTaskEntity.STATUS_RECEIVED.equals(record.getStatus())) return;
        ImTrigger trigger = task.trigger();
        Sender sender = Sender.of(trigger == null ? null : trigger.sender(), null);
        // 没对应上时不写 requester_username：这个标识才会进 Agent 接入管理的「待对应」
        Resolution resolution = identities.resolve(sender);
        if (resolution.matched()) tasks.bindRequester(record.getId(), resolution.user().userName());

        ImAcceptance acceptance = null;
        try {
            acceptance = client.accept(access.gateway(), access.token(), task.taskId());
        } catch (ImAgentClientException ex) {
            if (ex.tokenInvalid()) throw ex;
            if (ex.category() == Category.ALREADY_TAKEN) {
                onTaken(binding, access, record, now);
                return;
            }
            if (ex.category() == Category.TIMEOUT) {
                // 请求可能已经被平台处理：重查任务，已接单就按本方接单接着往下走（幂等键相同，重放不会重复接）
                if (!confirmAfterTimeout(binding, access, record, now)) return;
            } else {
                // 平台暂时出错：记录留在「已收到」，任务仍在待接，下一轮还会拉到
                log.warn("平台任务接单没有成功，下一轮重试. platformTaskId={}, category={}", task.taskId(), ex.category());
                return;
            }
        }
        if (acceptance != null) {
            LocalDateTime deadline = platformTime(acceptance.deadlineAt());
            if (tasks.markAccepted(record.getId(), deadline == null ? now.plusHours(DEFAULT_DEADLINE_HOURS) : deadline, now) != 1) {
                return;
            }
        }
        record = tasks.findById(record.getId());
        audit(record, "ACCEPT", Map.of("platformTaskId", record.getImTaskId(), "requester", String.valueOf(record.getRequesterUsername())), now);
        if (resolution.matched()) {
            start(record, now);
        } else {
            reject(binding, access, record, sender, now);
        }
    }

    /** 先落库。platform_task_id 的唯一索引挡住重复的任务：别的实例刚插入的不再处理；自己上次没收完的（重启后）接着做。 */
    private AgentImTaskEntity record(AgentImBindingEntity binding, ImTask task, LocalDateTime now) {
        AgentImTaskEntity existing = tasks.findByImTaskId(task.taskId());
        if (existing != null) return existing;
        ImTrigger trigger = task.trigger();
        ImActor sender = trigger == null ? null : trigger.sender();
        AgentImTaskEntity entity = new AgentImTaskEntity();
        entity.setBindingId(binding.getId());
        entity.setImTaskId(task.taskId());
        entity.setImGroupId(ImBindingService.clip(task.groupId(), MAX_SHORT_TEXT));
        entity.setTriggerMessageId(ImBindingService.clip(trigger == null ? null : trigger.messageId(), MAX_SHORT_TEXT));
        entity.setTriggerSeq(trigger == null ? null : trigger.seq());
        entity.setTriggerText(trigger == null ? null : trigger.text());
        entity.setSenderType(ImBindingService.clip(sender == null ? null : sender.type(), 32));
        entity.setSenderId(ImBindingService.clip(sender == null ? null : sender.id(), MAX_SENDER_TEXT));
        entity.setSenderDisplayName(ImBindingService.clip(sender == null ? null : sender.displayName(), MAX_SENDER_TEXT));
        entity.setStatus(AgentImTaskEntity.STATUS_RECEIVED);
        entity.setImAcceptBefore(platformTime(task.acceptBefore()));
        entity.setReportAttempts(0);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        try {
            tasks.insert(entity);
            return entity;
        } catch (DuplicateKeyException concurrent) {
            return null;
        }
    }

    /**
     * 接单遇到 409（Design 3.3）：重查任务。本方记录已是「已接单」就继续，别的实例会接着处理；
     * 否则是别的程序接走了这个任务，记为重复并放弃。重查本身失败时先不动，下一轮再判断。
     */
    private void onTaken(AgentImBindingEntity binding, ImAccess access, AgentImTaskEntity record, LocalDateTime now) {
        try {
            client.getTask(access.gateway(), access.token(), record.getImTaskId());
        } catch (ImAgentClientException ex) {
            if (ex.tokenInvalid()) throw ex;
            log.warn("平台任务接单冲突后没能重查任务，下一轮再判断. platformTaskId={}, category={}", record.getImTaskId(), ex.category());
            return;
        }
        AgentImTaskEntity local = tasks.findById(record.getId());
        if (local != null && AgentImTaskEntity.STATUS_ACCEPTED.equals(local.getStatus())) return;
        if (tasks.markDuplicate(record.getId(), now) == 1) {
            log.info("平台任务已被别的程序接走，放弃. platformTaskId={}", record.getImTaskId());
            audit(record, "DUPLICATE", Map.of("platformTaskId", record.getImTaskId()), now);
        }
    }

    /** 接单请求超时后的重查：平台说已接单就把本方记录改成「已接单」并返回 true；仍待接或查不到返回 false，下一轮再试。 */
    private boolean confirmAfterTimeout(AgentImBindingEntity binding, ImAccess access, AgentImTaskEntity record, LocalDateTime now) {
        try {
            ImTask remote = client.getTask(access.gateway(), access.token(), record.getImTaskId());
            if (remote == null || !"accepted".equalsIgnoreCase(remote.status())) return false;
            LocalDateTime deadline = platformTime(remote.deadlineAt());
            return tasks.markAccepted(record.getId(), deadline == null ? now.plusHours(DEFAULT_DEADLINE_HOURS) : deadline, now) == 1;
        } catch (ImAgentClientException ex) {
            if (ex.tokenInvalid()) throw ex;
            log.warn("平台任务接单超时后没能重查任务，下一轮再试. platformTaskId={}, category={}", record.getImTaskId(), ex.category());
            return false;
        }
    }

    /**
     * 发起人没对应上（Design 3.6「发起人解析」）：不运行，向接入平台报失败（reason=unsupported），任务记为 REJECTED。
     * 提示里写清他的平台标识和该怎么办；群消息原文不进日志。
     */
    private void reject(AgentImBindingEntity binding, ImAccess access, AgentImTaskEntity record, Sender sender, LocalDateTime now) {
        String message = unmappedMessage(sender.imUserId());
        boolean reported = true;
        try {
            client.fail(access.gateway(), access.token(), record.getImTaskId(), ImAgentClient.REASON_UNSUPPORTED, message);
        } catch (ImAgentClientException ex) {
            reported = false;
            if (ex.tokenInvalid()) {
                bindingService.revoke(binding, ex.getMessage());
            } else {
                log.warn("平台任务已拒绝，但没能向平台报失败. platformTaskId={}, category={}", record.getImTaskId(), ex.category());
            }
        }
        tasks.markRejected(record.getId(), FAILURE_UNMAPPED_REQUESTER, message, now);
        audit(record, "REJECT", Map.of("platformUserId", String.valueOf(sender.imUserId()), "reported", reported), now);
    }

    /** 没对应上时发到群里的说明（Design 3.6「发起人解析」的文案）。 */
    static String unmappedMessage(String imUserId) {
        return "你的平台账号（" + (imUserId == null ? "未知" : imUserId)
                + "）还没有对应 WorkHub 账号。没有账号的请先开通；已有账号的请联系管理员在 Agent 接入管理里做对应";
    }

    // ================= 对账 =================

    /**
     * 对账（Design 2.2、3.8），每一轮顺带做一次：
     * 平台 5 分钟内没被接单而过期的记 EXPIRED 并审计；已接单却过了平台完成截止的同样记 EXPIRED（T-09）；
     * 已接单超过 1 分钟没发起的（全局有空位时）补做发起；已发起、轮次已结束却没收口的、临近截止还没结束的（T-09）、
     * 已收口却没交回的和交回失败的，交给任务处理收口，交回失败按 1、2、5、15 分钟退避。
     */
    void reconcile(Settings config, LocalDateTime now) {
        for (AgentImTaskEntity task : tasks.listReceivedPastAcceptWindow(now)) {
            if (tasks.expire(task.getId(), FAILURE_ACCEPT_EXPIRED, "平台等待接单的时间已过（生成后 5 分钟），任务没有被接单", now) == 1) {
                log.warn("平台任务过了平台的接单窗口，记为过期. platformTaskId={}", task.getImTaskId());
                audit(task, "EXPIRE", Map.of("reason", FAILURE_ACCEPT_EXPIRED), now);
            }
        }
        // T-09：停在「已接单」却已经过了平台的完成截止（接单后 24 小时）：不再发起，记 EXPIRED 并审计，下面由任务处理向平台交回失败
        for (AgentImTaskEntity task : tasks.listAcceptedPastDeadline(now)) {
            if (tasks.expire(task.getId(), ImTaskExecutionService.FAILURE_DEADLINE_PASSED, ImTaskExecutionService.DEADLINE_PASSED_MESSAGE,
                    now) == 1) {
                log.warn("平台任务过了平台的完成截止还没有发起，记为过期. platformTaskId={}", task.getImTaskId());
                audit(task, "EXPIRE", Map.of("reason", ImTaskExecutionService.FAILURE_DEADLINE_PASSED), now);
            }
        }
        pruneHandovers(now);
        if (tasks.countByStatus(AgentImTaskEntity.STATUS_QUEUED) < config.maxConcurrentTasks()) {
            for (AgentImTaskEntity task : tasks.listAcceptedBefore(now.minus(START_GRACE))) start(task, now);
        }
        // T-09：已发起、轮次还没结束，但平台的完成截止已经到了或不到 5 分钟：交给任务处理停止轮次并交回失败
        for (AgentImTaskEntity task : tasks.listQueuedStillRunningBeforeDeadline(now.plus(ImTaskExecutionService.DEADLINE_MARGIN))) settle(task, now);
        // T-09：已发起但轮次记录已经不在了的（会话被删除），按失败收口
        for (AgentImTaskEntity task : tasks.listQueuedWithoutRun()) settle(task, now);
        for (AgentImTaskEntity task : tasks.listQueuedWithFinishedRuns()) settle(task, now);
        // T-09：没有发起轮次就收口的（/模型 指令、发起前就失败）、收口后交回前中断的
        for (AgentImTaskEntity task : tasks.listFinishedUnreported(RECONCILE_LIMIT)) settle(task, now);
        for (AgentImTaskEntity task : tasks.listByStatus(AgentImTaskEntity.STATUS_REPORT_FAILED, RECONCILE_LIMIT)) {
            if (reportDue(task, now)) settle(task, now);
        }
    }

    /** 交回失败后的退避（Design 3.6）：第 n 次失败后等 1、2、5、15 分钟，更多的失败都按 15 分钟。 */
    static boolean reportDue(AgentImTaskEntity task, LocalDateTime now) {
        int attempts = task.getReportAttempts() == null ? 1 : Math.max(task.getReportAttempts(), 1);
        long minutes = REPORT_BACKOFF_MINUTES.get(Math.min(attempts, REPORT_BACKOFF_MINUTES.size()) - 1);
        LocalDateTime last = task.getUpdatedAt() == null ? task.getCompletedAt() : task.getUpdatedAt();
        return last == null || !now.isBefore(last.plusMinutes(minutes));
    }

    /** 交给任务处理发起一轮。没有实现时任务停在「已接单」，对账会再交，等有了实现就补做。 */
    private void start(AgentImTaskEntity task, LocalDateTime now) {
        ImTaskProcessor handler = processor();
        if (handler == null) {
            skip("发起");
            return;
        }
        if (!handover(task, now)) return;
        try {
            handler.start(task);
        } catch (RuntimeException ex) {
            log.warn("平台任务发起失败，对账会补做. platformTaskId={}, errorType={}", task.getImTaskId(), ex.getClass().getSimpleName());
        }
    }

    /** 交给任务处理收口、交回接入平台。没有实现时任务停在「已结束」，对账会再交。 */
    private void settle(AgentImTaskEntity task, LocalDateTime now) {
        ImTaskProcessor handler = processor();
        if (handler == null) {
            skip("收口");
            return;
        }
        if (!handover(task, now)) return;
        try {
            handler.settle(task);
        } catch (RuntimeException ex) {
            log.warn("平台任务收口失败，对账会补做. platformTaskId={}, errorType={}", task.getImTaskId(), ex.getClass().getSimpleName());
        }
    }

    /** 同一个任务两次交给处理方至少隔 HANDOVER_INTERVAL；紧接在接单后的那次不受限制。 */
    private boolean handover(AgentImTaskEntity task, LocalDateTime now) {
        LocalDateTime last = handovers.get(task.getId());
        if (last != null && now.isBefore(last.plus(HANDOVER_INTERVAL))) return false;
        handovers.put(task.getId(), now);
        return true;
    }

    private void pruneHandovers(LocalDateTime now) {
        handovers.entrySet().removeIf(entry -> entry.getValue().isBefore(now.minus(HANDOVER_INTERVAL.multipliedBy(6))));
    }

    private volatile boolean skippedLogged;

    /** 处理方还没有实现（T-09 之前）：只记一次日志，任务原地等待。 */
    private void skip(String step) {
        if (!skippedLogged) {
            skippedLogged = true;
            log.info("平台任务在等待{}：任务处理（ImTaskProcessor）还没有实现，任务原地等待，对账会继续补做", step);
        }
    }

    // ================= 轮次结束后的收口入口（T-09 的 AgentTurnHooks.afterTurn 调这里） =================

    /**
     * 轮次结束后收口对应的平台任务。只对「已发起」的任务起作用，其余的什么都不做，留给对账。
     * 没有任务处理时同样安全跳过。
     */
    public void settle(String runId) {
        if (runId == null || runId.isBlank()) return;
        AgentImTaskEntity task = tasks.findByRunId(runId);
        if (task == null || !AgentImTaskEntity.STATUS_QUEUED.equals(task.getStatus())) return;
        settle(task, now());
    }

    // ================= 任务列表（Design 3.4） =================

    /** 某个数字员工的平台任务，新的在前；triggerText 截到 200 字。没有绑定时是空页。 */
    public AgentPage<ImTaskView> listTasks(String agentId, String user, int page, int size) {
        bindingService.requireAccessibleAgent(agentId, user);
        int pageSize = Math.clamp(size, 1, PAGE_SIZE_LIMIT);
        int offset = Math.multiplyExact(Math.max(page, 1) - 1, pageSize);
        long total = tasks.countByAgentId(agentId);
        if (offset >= total) return new AgentPage<>(total, List.of());
        Map<String, String> names = new HashMap<>();
        for (UserIdentity identity : users.findActiveUserIdentities()) names.put(identity.userName(), identity.displayName());
        Map<String, String> groups = new HashMap<>();
        AgentImBindingEntity binding = bindings.findByAgentId(agentId);
        if (binding != null) {
            for (ImGroupView group : bindingService.groupsOf(binding)) groups.put(group.id(), group.name());
        }
        return new AgentPage<>(total, tasks.listByAgentId(agentId, offset, pageSize).stream()
                .map(task -> view(task, names, groups)).toList());
    }

    private static ImTaskView view(AgentImTaskEntity task, Map<String, String> names, Map<String, String> groups) {
        String requester = task.getRequesterUsername();
        return new ImTaskView(task.getId(), task.getImTaskId(), task.getImGroupId(),
                task.getImGroupName() != null ? task.getImGroupName() : groups.get(task.getImGroupId()), requester,
                requester != null ? names.get(requester) : task.getSenderDisplayName(), task.getStatus(),
                ImBindingService.clip(task.getTriggerText(), TRIGGER_TEXT_LIMIT), task.getModelUsed(), task.getConversationId(),
                task.getRunId(), task.getCreatedAt(), task.getAcceptedAt(), task.getCompletedAt(), task.getFailureCode(),
                task.getFailureMessage());
    }

    // ================= 内部 =================

    private void audit(AgentImTaskEntity task, String action, Object payload, LocalDateTime now) {
        agents.insertAudit(UUID.randomUUID().toString(), AUDIT_TYPE, String.valueOf(task.getId()), action,
                ImBindingService.CONNECTOR_ACTOR, json.writeValueAsString(payload), now);
    }

    /** 平台给的时间（ISO 8601）转成库里的 UTC 时间；空白或认不出的格式返回 null。 */
    private static LocalDateTime platformTime(String raw) {
        try {
            Instant instant = ImAgentClient.parsePlatformTime(raw);
            return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        } catch (IllegalArgumentException unrecognized) {
            return null;
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
