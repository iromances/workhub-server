package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.im.AgentImBindingMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService.Selection;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentConversationService.SystemTurn;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.im.ImAgentClient.ImAttachment;
import cn.aslight.workhub.service.im.ImAgentClient.ImMessage;
import cn.aslight.workhub.service.im.ImAgentClient.ImTask;
import cn.aslight.workhub.service.im.ImAgentClient.ImTaskContext;
import cn.aslight.workhub.service.im.ImAgentClientException;
import cn.aslight.workhub.service.im.ImAgentClientException.Category;
import cn.aslight.workhub.service.im.ImAgentSettings.Settings;
import cn.aslight.workhub.service.im.ImTaskAttachments.AttachmentException;
import cn.aslight.workhub.service.im.ImTaskModels.Outcome;
import cn.aslight.workhub.service.im.ImTaskPromptBuilder.Attachment;
import cn.aslight.workhub.service.im.ImTaskPromptBuilder.Input;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * 平台任务的处理与收口（REQ-f28567e3 T-09，Design 3.6）：接单之后的任务在这里交给数字员工跑一轮，跑完把结果交回会话。
 * 连接器（{@link ImTaskService}）通过 {@link ImTaskProcessor} 把任务交过来；轮次结束的钩子（{@code AgentTurnHooks.afterTurn}）
 * 经 {@link ImTaskService#settle(String)} 回到这里收口。
 *
 * <p><b>发起</b>（{@link #start}）：触发消息是「/模型 名称」时不发起轮次，校验后写群设置并回确认；否则取群上下文、下载附件并核对校验值、
 * 定下模型（群设置 → 员工自己的模型 → 默认模型），然后在同一个事务里建会话入队、把任务从「已接单」改成「已发起」——改不到就一起回滚，
 * 所以同一个任务只会跑一轮。全局同时「已发起」的任务受 {@code maxConcurrentTasks} 限制，超出的留在「已接单」等对账。
 * 取上下文、下载附件、查模型目录都要等平台或命令行，放在后台线程里做，不挡连接器发心跳。发起后立即 drain()。
 *
 * <p><b>收口</b>（{@link #settle}）：轮次到终态后取 {@code pm_agent_run.result_text}，先脱敏再截到 {@code resultMaxLength}，交回平台；
 * 运行失败交回 {@code agent_failed} 和脱敏后的原因；轮次被取消或过了平台给的截止交回 {@code internal_error}；空答复按失败处理。
 * 交回成功记 REPORTED，失败留在 REPORT_FAILED（对账按 1、2、5、15 分钟重试），失败满 24 小时放弃并记审计。
 *
 * <p><b>截止</b>：距平台完成截止不到 5 分钟而轮次还没结束时请求停止，等它停下后按失败交回；截止已过还没停的不再等，直接交回失败。
 *
 * <p>两个入口都幂等，状态流转全靠带前置条件的更新。日志里只记任务号、状态和错误类别，不记群消息原文、答复内容和密钥。
 */
@Service
public class ImTaskExecutionService implements ImTaskProcessor {

    /** 轮次跑失败（数字员工自己出错，或被模型接入拒绝）。 */
    static final String FAILURE_AGENT_FAILED = "AGENT_FAILED";
    /** 轮次正常结束却没有答复，按失败处理。 */
    static final String FAILURE_EMPTY_REPLY = "EMPTY_REPLY";
    /** 轮次被取消，与平台的截止无关。 */
    static final String FAILURE_RUN_CANCELLED = "RUN_CANCELLED";
    /** 平台给的完成截止（接单后 24 小时）已经过了。 */
    static final String FAILURE_DEADLINE_PASSED = "DEADLINE_PASSED";
    /** 已发起，但轮次记录已经不在了（会话被删除）。 */
    static final String FAILURE_RUN_MISSING = "RUN_MISSING";
    /** 发起轮次没成功（入队被拒、接入密钥失效等）。 */
    static final String FAILURE_START_FAILED = "START_FAILED";
    /** 数字员工不存在或已停用。 */
    static final String FAILURE_AGENT_UNAVAILABLE = "AGENT_UNAVAILABLE";
    /** 取群上下文时平台返回的东西不对。 */
    static final String FAILURE_CONTEXT_FAILED = "CONTEXT_FAILED";
    /** 附件下载不了、没下完整或校验值对不上。 */
    static final String FAILURE_ATTACHMENT_FAILED = "ATTACHMENT_FAILED";
    static final String FAILURE_PREFIX = "处理失败：";
    static final String DEADLINE_PASSED_MESSAGE = FAILURE_PREFIX + "已超过接入平台给的处理时限（接单后 24 小时），这一条没有处理完";
    static final String DEADLINE_NEAR_MESSAGE = FAILURE_PREFIX + "离接入平台给的处理时限不到 5 分钟，处理没有完成，已停止";
    private static final String CANCELLED_MESSAGE = FAILURE_PREFIX + "处理被停止，没有取得答复";
    private static final String EMPTY_REPLY_MESSAGE = FAILURE_PREFIX + "数字员工没有给出答复";
    private static final String RUN_FAILED_MESSAGE = "数字员工运行出错，没有取得答复";
    private static final String RUN_MISSING_MESSAGE = FAILURE_PREFIX + "这一轮的对话记录已经被删除，取不到答复";
    /** 距平台完成截止不到这么久，就不再等轮次自己结束。 */
    static final Duration DEADLINE_MARGIN = Duration.ofMinutes(5);
    /** 交回失败后最多重试这么久，超过就放弃。 */
    static final Duration REPORT_GIVE_UP_AFTER = Duration.ofHours(24);
    /** 不向平台交回的收口：平台接单窗口里没被接单而过期的、随分身删除一并收口的（当时已经报过）。 */
    private static final Set<String> NOT_REPORTED = Set.of(ImTaskService.FAILURE_ACCEPT_EXPIRED, ImBindingService.FAILURE_AGENT_REMOVED);
    /** /模型 指令没满足条件时的失败码：发到群里的是原因本身，不冠「处理失败」。 */
    private static final Set<String> MODEL_COMMAND_CODES = Set.of(ImTaskModels.CODE_USAGE, ImTaskModels.CODE_UNKNOWN,
            ImTaskModels.CODE_NOT_OWNER, ImTaskModels.CODE_UNSUPPORTED, ImTaskModels.CODE_NOT_ON_PROVIDER,
            ImTaskModels.CODE_UNAVAILABLE, ImTaskModels.CODE_NO_GROUP);
    private static final Set<String> RUN_FINISHED = Set.of("COMPLETED", "FAILED", "CANCELLED");
    private static final Set<String> REPORTABLE = Set.of(AgentImTaskEntity.STATUS_COMPLETED, AgentImTaskEntity.STATUS_FAILED,
            AgentImTaskEntity.STATUS_EXPIRED, AgentImTaskEntity.STATUS_REPORT_FAILED);
    private static final int FAILURE_MESSAGE_LENGTH = ImAgentClient.MAX_FAILURE_MESSAGE_LENGTH;
    /** 运行失败的原因先截到这个长度再脱敏；加上「处理失败：」后总的再截到 500。 */
    private static final int REASON_LENGTH = 600;
    private static final int TITLE_LENGTH = 80;
    private static final int MODEL_LENGTH = 256;
    private static final Logger log = LoggerFactory.getLogger(ImTaskExecutionService.class);

    private final AgentImTaskMapper tasks;
    private final AgentImBindingMapper bindings;
    private final AgentMapper agents;
    private final ImBindingService bindingService;
    private final ImAgentClient client;
    private final ImAgentSettings settings;
    private final ImResultMasker masker;
    private final ImTaskModels models;
    private final ImTaskAttachments attachments;
    private final AgentConversationService conversations;
    private final AgentExecutionCoordinator coordinator;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Clock clock;
    private final Executor workers;
    /** 数并发、改「已发起」这两步同一个实例内一次只让一个任务做，上限才数得准。 */
    private final Object admission = new Object();
    /** 下载过附件的任务（任务号 → 员工编号），实例内的记忆：收口时据此清理。 */
    private final ConcurrentMap<Long, String> withAttachments = new ConcurrentHashMap<>();

    @Autowired
    public ImTaskExecutionService(AgentImTaskMapper tasks, AgentImBindingMapper bindings, AgentMapper agents,
                                  ImBindingService bindingService, ImAgentClient client, ImAgentSettings settings,
                                  ImResultMasker masker, ImTaskModels models, ImTaskAttachments attachments,
                                  AgentConversationService conversations, AgentExecutionCoordinator coordinator,
                                  PlatformTransactionManager transactions, ObjectMapper json) {
        this(tasks, bindings, agents, bindingService, client, settings, masker, models, attachments, conversations, coordinator,
                transactions, json, Clock.systemUTC(), Executors.newVirtualThreadPerTaskExecutor());
    }

    ImTaskExecutionService(AgentImTaskMapper tasks, AgentImBindingMapper bindings, AgentMapper agents,
                           ImBindingService bindingService, ImAgentClient client, ImAgentSettings settings,
                           ImResultMasker masker, ImTaskModels models, ImTaskAttachments attachments,
                           AgentConversationService conversations, AgentExecutionCoordinator coordinator,
                           PlatformTransactionManager transactions, ObjectMapper json, Clock clock, Executor workers) {
        this.tasks = tasks;
        this.bindings = bindings;
        this.agents = agents;
        this.bindingService = bindingService;
        this.client = client;
        this.settings = settings;
        this.masker = masker;
        this.models = models;
        this.attachments = attachments;
        this.conversations = conversations;
        this.coordinator = coordinator;
        this.transaction = new TransactionTemplate(transactions);
        this.json = json;
        this.clock = clock;
        this.workers = workers;
    }

    // ================= 发起 =================

    /**
     * 发起一轮。传入的任务是 ACCEPTED；已经发起过或已收口的直接算处理过。
     * 并发已满时返回 false，留在「已接单」等对账在有空位时再交；其余的交到后台线程去做，这里立即返回。
     */
    @Override
    public boolean start(AgentImTaskEntity task) {
        Long id = task == null ? null : task.getId();
        if (id == null) return true;
        AgentImTaskEntity current = tasks.findById(id);
        if (current == null || !AgentImTaskEntity.STATUS_ACCEPTED.equals(current.getStatus())) return true;
        if (atCapacity()) return false;
        workers.execute(() -> launch(id));
        return true;
    }

    private void launch(Long taskId) {
        try {
            startTask(taskId);
        } catch (IllegalStateException retryLater) {
            // 员工待执行的轮次到了上限、运行状态刚变过：不是这笔任务的错，留在「已接单」等对账再交
            log.info("平台任务这次没有发起，对账会补做. taskId={}, errorType={}", taskId, retryLater.getClass().getSimpleName());
        } catch (RuntimeException ex) {
            // 包括平台调不通、超时：同样留给对账
            log.warn("平台任务发起没有完成，对账会补做. taskId={}, errorType={}", taskId, ex.getClass().getSimpleName());
        }
    }

    private void startTask(Long taskId) {
        LocalDateTime now = now();
        AgentImTaskEntity task = tasks.findById(taskId);
        // 等到线程的时候别的实例或对账可能已经动过它
        if (task == null || !AgentImTaskEntity.STATUS_ACCEPTED.equals(task.getStatus())) return;
        var command = ImModelCommand.parse(task.getTriggerText());
        if (command.isPresent()) {
            switchModel(task, command.get(), now);
            return;
        }
        AgentImBindingEntity binding = bindings.findById(task.getBindingId());
        if (binding == null || AgentImBindingEntity.STATUS_REMOVED.equals(binding.getStatus())) {
            // 分身已删除同步，这条任务却还停在「已接单」：与删除同步同一口径收口，不再交回
            close(task, AgentImTaskEntity.STATUS_FAILED, ImBindingService.FAILURE_AGENT_REMOVED, "分身已删除，任务不再处理", now);
            return;
        }
        AgentDefinitionEntity agent = agents.findAgent(binding.getAgentId());
        if (agent == null || !agent.enabled()) {
            close(task, FAILURE_AGENT_UNAVAILABLE, agent == null ? "数字员工不存在，无法处理" : "数字员工已停用，启用后才能回答", now);
            return;
        }
        String requester = task.getRequesterUsername();
        if (requester == null || requester.isBlank()) {
            close(task, FAILURE_START_FAILED, "发起人没有对应上 WorkHub 账号", now);
            return;
        }
        ImAccess access = bindingService.access(binding);
        if (access == null) {
            bindingService.revoke(binding, "绑定的接入密钥解不开（主密钥可能已经更换）");
            close(task, FAILURE_START_FAILED, "分身在接入平台上的接入密钥不可用，暂时无法处理", now);
            return;
        }
        ImTaskContext context;
        List<Attachment> stored = List.of();
        try {
            context = client.context(access.gateway(), access.token(), task.getImTaskId());
            List<ImAttachment> described = attachmentsOf(access, task, context);
            if (!described.isEmpty()) {
                // 先记下再下载：下载到一半失败时，收口也会把这个目录清掉
                withAttachments.put(task.getId(), agent.id());
                stored = attachments.download(agent, task.getImTaskId(), described, access);
            }
        } catch (ImAgentClientException platform) {
            if (platform.tokenInvalid()) {
                bindingService.revoke(binding, platform.getMessage());
                close(task, FAILURE_START_FAILED, "分身在接入平台上的接入密钥已失效，暂时无法处理", now);
                return;
            }
            if (platform.category() == Category.BAD_RESPONSE) {
                close(task, FAILURE_CONTEXT_FAILED, "接入平台返回的群上下文不对，这一次没法处理", now);
                return;
            }
            // 调不通、超时、平台暂时出错：不收口，留给对账隔一会儿再试
            throw platform;
        } catch (AttachmentException broken) {
            close(task, FAILURE_ATTACHMENT_FAILED, broken.getMessage(), now);
            return;
        }
        Selection selection = models.forTurn(binding.getId(), task.getImGroupId(), agent);
        String prompt = ImTaskPromptBuilder.build(new Input(task.getImTaskId(), task.getImGroupName(), task.getTriggerText(),
                task.getSenderDisplayName(), task.getSenderId(), task.getTriggerMessageId(), binding.getImAgentId(),
                context == null ? List.of() : context.messages(), stored));
        enqueue(task, agent, prompt, requester, selection, stored.size(), now);
    }

    /**
     * 在同一个事务里建会话入队、把任务改成「已发起」。改不到（任务已经不在「已接单」）就抛出，让会话、消息和轮次一起回滚。
     * 返回 null 表示并发已满，这次不发起。
     */
    private Launch admit(AgentImTaskEntity task, AgentDefinitionEntity agent, String prompt, String requester,
                         Selection selection, LocalDateTime now) {
        synchronized (admission) {
            if (atCapacity()) return null;
            return transaction.execute(status -> {
                SystemTurn turn = conversations.startImTurn(agent.id(), task.getImTaskId(), title(task), prompt, requester, selection);
                if (turn.run() == null) throw new IllegalStateException("平台任务轮次没有建立运行记录");
                String modelUsed = modelOf(turn.run());
                if (tasks.markQueued(task.getId(), turn.conversationId(), turn.run().id(), modelUsed, now) != 1) {
                    throw new IllegalStateException("平台任务已不在待发起状态");
                }
                return new Launch(turn, modelUsed);
            });
        }
    }

    private void enqueue(AgentImTaskEntity task, AgentDefinitionEntity agent, String prompt, String requester,
                         Selection selection, int attachmentCount, LocalDateTime now) {
        Launch launch;
        try {
            launch = admit(task, agent, prompt, requester, selection, now);
        } catch (IllegalArgumentException | AccessDeniedException cannotStart) {
            // 入队前的准入或校验没过（发起人账号停用、模型写不进会话……）：原因都是平台自己的固定文案，脱敏后发到群里
            close(task, FAILURE_START_FAILED, cannotStart.getMessage(), now);
            return;
        }
        if (launch == null) return;
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("platformTaskId", task.getImTaskId());
        payload.put("conversationId", launch.turn().conversationId());
        payload.put("runId", launch.turn().run().id());
        payload.put("modelUsed", launch.modelUsed());
        payload.put("attachments", attachmentCount);
        audit(task, "START", payload, now);
        try {
            coordinator.drain();
        } catch (RuntimeException ex) {
            // 派发循环每 5 秒也会来领，这里只是让它早一点开跑
            log.info("平台任务的轮次已入队，立即派发没有成功，由派发循环领取. taskId={}, errorType={}",
                    task.getId(), ex.getClass().getSimpleName());
        }
    }

    // ================= 群内切换模型 =================

    /** 「/模型 名称」：不发起轮次。切成了记 COMPLETED 并回确认；不满足条件记 FAILED 并回原因。两者都照常交回。 */
    private void switchModel(AgentImTaskEntity task, ImModelCommand command, LocalDateTime now) {
        AgentImBindingEntity binding = bindings.findById(task.getBindingId());
        AgentDefinitionEntity agent = binding == null ? null : agents.findAgent(binding.getAgentId());
        Outcome outcome = models.switchModel(binding == null ? null : binding.getId(), task.getImGroupId(), agent,
                task.getRequesterUsername(), command.name(), now);
        String status = outcome.switched() ? AgentImTaskEntity.STATUS_COMPLETED : AgentImTaskEntity.STATUS_FAILED;
        if (tasks.closeWithoutRun(task.getId(), status, outcome.model(), outcome.code(), outcome.switched() ? null : outcome.text(), now) != 1) {
            return;
        }
        audit(task, "MODEL_SWITCH", Map.of("platformTaskId", task.getImTaskId(), "platformGroupId", String.valueOf(task.getImGroupId()),
                "switched", outcome.switched(), "model", String.valueOf(outcome.model()), "code", String.valueOf(outcome.code()),
                "by", String.valueOf(task.getRequesterUsername())), now);
        AgentImTaskEntity closed = tasks.findById(task.getId());
        if (closed != null) report(closed);
    }

    // ================= 收口 =================

    /**
     * 收口。传入的任务是三种之一：QUEUED 且轮次已到终态；COMPLETED、FAILED、EXPIRED 还没交回；REPORT_FAILED 等着重试。
     * QUEUED 而轮次没结束、平台的截止也不临近时返回 false，等轮次结束的钩子再来。其余情况都算处理过。
     */
    @Override
    public boolean settle(AgentImTaskEntity task) {
        Long id = task == null ? null : task.getId();
        if (id == null) return true;
        AgentImTaskEntity current = tasks.findById(id);
        if (current == null) return true;
        if (AgentImTaskEntity.STATUS_QUEUED.equals(current.getStatus())) {
            if (!finishRun(current)) return false;
            current = tasks.findById(id);
            if (current == null) return true;
        } else if (!REPORTABLE.contains(current.getStatus())) {
            // 已接单的归发起；已交回、已拒绝、已放弃的到此为止
            return true;
        }
        return report(current);
    }

    /**
     * 已发起的任务按轮次的情况收口。轮次没结束、平台的截止也不临近时返回 false；轮次记录已经不在了的（会话被删除）没有可等的，直接收口。
     * 临近截止（不到 5 分钟）或已经过了截止的，先请求停止这一轮；只是临近的等它停下后由钩子再来，已经过了的不再等，直接按过期交回。
     */
    private boolean finishRun(AgentImTaskEntity task) {
        LocalDateTime now = now();
        AgentRunEntity run = task.getRunId() == null ? null : agents.findRun(task.getRunId());
        // 轮次记录已经不在了的没有可等的：直接按失败收口
        boolean finished = run == null || RUN_FINISHED.contains(run.status());
        LocalDateTime deadline = task.getImDeadlineAt();
        boolean nearly = deadline != null && !now.isBefore(deadline.minus(DEADLINE_MARGIN));
        boolean overdue = deadline != null && !now.isBefore(deadline);
        if (!finished && !nearly) return false;
        if (run != null && !finished) stop(task, run, now);
        if (run != null && !finished && !overdue) return false;

        String status;
        String code;
        String reason;
        if (run == null) {
            status = AgentImTaskEntity.STATUS_FAILED;
            code = FAILURE_RUN_MISSING;
            reason = RUN_MISSING_MESSAGE;
        } else if (!finished) {
            status = AgentImTaskEntity.STATUS_EXPIRED;
            code = FAILURE_DEADLINE_PASSED;
            reason = DEADLINE_PASSED_MESSAGE;
        } else if ("COMPLETED".equals(run.status()) && run.resultText() != null && !run.resultText().isBlank()) {
            status = AgentImTaskEntity.STATUS_COMPLETED;
            code = null;
            reason = null;
        } else if ("COMPLETED".equals(run.status())) {
            status = AgentImTaskEntity.STATUS_FAILED;
            code = FAILURE_EMPTY_REPLY;
            reason = EMPTY_REPLY_MESSAGE;
        } else if ("FAILED".equals(run.status())) {
            status = AgentImTaskEntity.STATUS_FAILED;
            code = FAILURE_AGENT_FAILED;
            reason = FAILURE_PREFIX + (run.errorMessage() == null || run.errorMessage().isBlank() ? RUN_FAILED_MESSAGE
                    : masker.mask(ImBindingService.clip(run.errorMessage().strip(), REASON_LENGTH)));
        } else if (nearly || overdue) {
            // 因平台截止停下的：没来得及在时限内完成
            status = AgentImTaskEntity.STATUS_EXPIRED;
            code = FAILURE_DEADLINE_PASSED;
            reason = overdue ? DEADLINE_PASSED_MESSAGE : DEADLINE_NEAR_MESSAGE;
        } else {
            status = AgentImTaskEntity.STATUS_FAILED;
            code = FAILURE_RUN_CANCELLED;
            reason = CANCELLED_MESSAGE;
        }
        if (tasks.finish(task.getId(), status, now, code, ImBindingService.clip(reason, FAILURE_MESSAGE_LENGTH), now) != 1) return true;
        audit(task, "FINISH", Map.of("platformTaskId", task.getImTaskId(), "status", status, "failureCode", String.valueOf(code)), now);
        return true;
    }

    /** 请求停止这一轮，与页面停止是同一条更新：排队中的直接取消，执行中的置为取消中，由执行器确认进程树停了之后收尾。已到终态或已请求过的不再写。 */
    private void stop(AgentImTaskEntity task, AgentRunEntity run, LocalDateTime now) {
        try {
            transaction.executeWithoutResult(status -> {
                AgentRunEntity locked = agents.lockRun(run.id());
                if (locked == null || RUN_FINISHED.contains(locked.status()) || locked.cancelRequested()) return;
                if (agents.requestCancel(locked.id(), locked.version(), now) != 1) {
                    throw new IllegalStateException("运行状态已变化，请稍后重试");
                }
                agents.insertEvent(new AgentEventEntity(UUID.randomUUID().toString(), locked.id(), "agent-integration-deadline:" + locked.version(),
                        agents.nextEventOrdinal(locked.id()), "CANCEL_REQUESTED",
                        json.writeValueAsString(Map.of("reason", "接入平台的完成截止临近", "platformTaskId", task.getImTaskId(),
                                "agentId", locked.agentId(), "runId", locked.id())),
                        ImBindingService.CONNECTOR_ACTOR, now));
            });
            log.warn("平台任务的轮次临近或超过接入平台的完成截止，已请求停止. platformTaskId={}, runId={}", task.getImTaskId(), run.id());
        } catch (RuntimeException ex) {
            // 这一轮刚好结束或版本变了：对账隔一会儿再看
            log.info("平台任务临近截止，请求停止轮次没有成功，对账会再试. platformTaskId={}, errorType={}",
                    task.getImTaskId(), ex.getClass().getSimpleName());
        }
    }

    /**
     * 把已收口的任务交回接入平台。成功记 REPORTED；平台说这个任务在它那边已经结束（409）也记 REPORTED，不再重试；
     * 其余失败记 REPORT_FAILED 等对账按退避重试。失败过一次且距收口已满 24 小时的放弃，记审计。
     * 随分身删除一并收口的、平台接单窗口里没被接单而过期的，本来就不交回。
     */
    private boolean report(AgentImTaskEntity task) {
        LocalDateTime now = now();
        String code = task.getFailureCode();
        if (code != null && NOT_REPORTED.contains(code)) {
            cleanup(task);
            return true;
        }
        int attempts = task.getReportAttempts() == null ? 0 : task.getReportAttempts();
        LocalDateTime completedAt = task.getCompletedAt() == null ? task.getUpdatedAt() : task.getCompletedAt();
        if (attempts >= 1 && completedAt != null && !now.isBefore(completedAt.plus(REPORT_GIVE_UP_AFTER))) {
            if (tasks.abandonReport(task.getId(), now) == 1) {
                log.warn("平台任务交回失败已满 24 小时，放弃重试. platformTaskId={}, failureCode={}, attempts={}",
                        task.getImTaskId(), code, attempts);
                audit(task, "REPORT_ABANDON", Map.of("platformTaskId", task.getImTaskId(), "failureCode", String.valueOf(code),
                        "attempts", attempts), now);
                cleanup(task);
            }
            return true;
        }
        AgentImBindingEntity binding = bindings.findById(task.getBindingId());
        ImAccess access = binding == null ? null : bindingService.access(binding);
        String outcome;
        String category = null;
        if (access == null) {
            // 密文解不开：按密钥失效处理，等管理员重新绑定后由对账再交
            if (binding != null) bindingService.revoke(binding, "绑定的接入密钥解不开（主密钥可能已经更换）");
            outcome = "NO_ACCESS";
        } else {
            try {
                deliver(access, task);
                outcome = code == null ? "COMPLETE" : "FAIL";
            } catch (ImAgentClientException failure) {
                category = failure.category().name();
                if (failure.tokenInvalid()) bindingService.revoke(binding, failure.getMessage());
                outcome = failure.category() == Category.ALREADY_TAKEN ? "CLOSED_ON_PLATFORM" : "UNDELIVERED";
            }
        }
        boolean delivered = !"UNDELIVERED".equals(outcome) && !"NO_ACCESS".equals(outcome);
        int changed = delivered ? tasks.markReported(task.getId(), now) : tasks.markReportFailed(task.getId(), now);
        if (changed == 1) {
            audit(task, "REPORT", Map.of("platformTaskId", task.getImTaskId(), "outcome", outcome, "failureCode", String.valueOf(code),
                    "attempt", attempts + 1, "category", String.valueOf(category)), now);
        }
        if (delivered) cleanup(task);
        return true;
    }

    private void deliver(ImAccess access, AgentImTaskEntity task) {
        if (task.getFailureCode() == null) {
            // 没有轮次的成功收口只有一种：/模型 切换成功的确认，文字按记下的模型重新拼
            String text = task.getRunId() == null && task.getModelUsed() != null
                    ? Outcome.switched(task.getModelUsed()).text() : resultOf(task);
            if (text == null || text.isBlank()) {
                client.fail(access.gateway(), access.token(), task.getImTaskId(), ImAgentClient.REASON_AGENT_FAILED, EMPTY_REPLY_MESSAGE);
                return;
            }
            client.complete(access.gateway(), access.token(), task.getImTaskId(),
                    masker.maskAndTruncate(text, settings.current().resultMaxLength()));
            return;
        }
        client.fail(access.gateway(), access.token(), task.getImTaskId(), reasonFor(task.getFailureCode()), task.getFailureMessage());
    }

    /** 没有发起轮次就收口，随后立刻交回一次（对账 10 秒内不会再把同一个任务交回来）。 */
    private void close(AgentImTaskEntity task, String code, String reason, LocalDateTime now) {
        close(task, AgentImTaskEntity.STATUS_FAILED, code, reason, now);
    }

    private void close(AgentImTaskEntity task, String status, String code, String reason, LocalDateTime now) {
        String message = MODEL_COMMAND_CODES.contains(String.valueOf(code)) ? reason : FAILURE_PREFIX + reason;
        if (tasks.closeWithoutRun(task.getId(), status, null, code, ImBindingService.clip(masker.mask(message), FAILURE_MESSAGE_LENGTH), now) != 1) {
            return;
        }
        audit(task, "FINISH", Map.of("platformTaskId", task.getImTaskId(), "status", status, "failureCode", String.valueOf(code)), now);
        AgentImTaskEntity closed = tasks.findById(task.getId());
        if (closed != null) report(closed);
    }

    /** 交回失败时给平台的原因：数字员工没跑成是 agent_failed；/模型 指令不满足条件是 unsupported；其余是 internal_error。 */
    static String reasonFor(String failureCode) {
        if (failureCode == null) return ImAgentClient.REASON_AGENT_FAILED;
        return switch (failureCode) {
            case FAILURE_AGENT_FAILED, FAILURE_EMPTY_REPLY -> ImAgentClient.REASON_AGENT_FAILED;
            case ImTaskModels.CODE_USAGE, ImTaskModels.CODE_UNKNOWN, ImTaskModels.CODE_NOT_OWNER,
                 ImTaskModels.CODE_UNSUPPORTED, ImTaskModels.CODE_NOT_ON_PROVIDER, ImTaskModels.CODE_UNAVAILABLE,
                 ImTaskModels.CODE_NO_GROUP -> ImAgentClient.REASON_UNSUPPORTED;
            default -> ImAgentClient.REASON_INTERNAL_ERROR;
        };
    }

    // ================= 内部 =================

    private record Launch(SystemTurn turn, String modelUsed) {
    }

    /** 本次 @ 的消息带的附件：优先取群上下文里那一条消息上的附件清单；上下文里没有这条消息时，向平台查任务本身。 */
    private List<ImAttachment> attachmentsOf(ImAccess access, AgentImTaskEntity task, ImTaskContext context) {
        if (context != null && task.getTriggerMessageId() != null) {
            for (ImMessage message : context.messages()) {
                if (message != null && task.getTriggerMessageId().equals(message.messageId())) {
                    return message.attachments() == null ? List.of() : message.attachments();
                }
            }
        }
        ImTask remote = client.getTask(access.gateway(), access.token(), task.getImTaskId());
        return remote == null || remote.trigger() == null || remote.trigger().attachments() == null
                ? List.of() : remote.trigger().attachments();
    }

    private boolean atCapacity() {
        return tasks.countByStatus(AgentImTaskEntity.STATUS_QUEUED) >= settings.current().maxConcurrentTasks();
    }

    private String resultOf(AgentImTaskEntity task) {
        AgentRunEntity run = task.getRunId() == null ? null : agents.findRun(task.getRunId());
        return run == null ? null : run.resultText();
    }

    /** 这一轮实际用的模型，取轮次快照里的（群设置、员工自己的模型还是默认模型，都以它为准）。 */
    private String modelOf(AgentRunEntity run) {
        try {
            String model = json.readValue(run.configurationJson(), AgentConfiguration.class).model();
            return model == null || model.isBlank() ? null : ImBindingService.clip(model, MODEL_LENGTH);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static String title(AgentImTaskEntity task) {
        String text = task.getTriggerText() == null ? "" : task.getTriggerText().strip();
        return "会话：" + ImBindingService.clip(text, TITLE_LENGTH);
    }

    private void cleanup(AgentImTaskEntity task) {
        String agentId = withAttachments.remove(task.getId());
        if (agentId != null) attachments.cleanup(agentId, task.getImTaskId());
    }

    private void audit(AgentImTaskEntity task, String action, Object payload, LocalDateTime now) {
        agents.insertAudit(UUID.randomUUID().toString(), ImTaskService.AUDIT_TYPE, String.valueOf(task.getId()), action,
                ImBindingService.CONNECTOR_ACTOR, json.writeValueAsString(payload), now);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
