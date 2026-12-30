package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.collaboration.A2aStore;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.collaboration.A2a.*;
import cn.aslight.workhub.model.collaboration.Collaboration.Command;
import cn.aslight.workhub.model.collaboration.Collaboration.Page;
import cn.aslight.workhub.model.collaboration.Collaboration.Result;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import cn.aslight.workhub.service.collaboration.CollaborationCommands.Target;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static cn.aslight.workhub.service.collaboration.A2aTools.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/**
 * REQ-79894896（T-11、T-12）：数字员工经内部工具发起的 A2A 委派、跟踪与回报。
 * <ul>
 *   <li>发起分两段：事务内按顺序校验并写入状态为 SENDING 的委派，提交后才发 HTTP。拿不到合格回执记为 UNKNOWN，永不重发。</li>
 *   <li>离开 WorkHub 的文本先经 {@link McpExternalOutputMasker} 脱敏，回到 WorkHub 的成果同样脱敏后才保存；
 *       记录里只有脱敏后的内容与内容摘要，审计、事件与日志不写正文，事件只放标识、状态与原因代码。</li>
 *   <li>工具只认本轮令牌定位员工与操作者，不接受指定员工或操作者的参数。只有普通对话轮次和未纳管的定时轮次能发起。</li>
 *   <li>员工委派不复用协作事项的出站路径：只借 {@link EvidenceProtocol} 的出站 HTTP、目的地准入与连接限流。</li>
 *   <li>回查与回报由 {@link A2aDelegationWatch} 定时驱动，逻辑都在这里，时钟取自 {@link CollaborationCommands}，便于用可调时钟验证。</li>
 * </ul>
 */
@Service
public class A2aDelegations {
    private static final Logger log = LoggerFactory.getLogger(A2aDelegations.class);
    /** 同一发起轮次最多发起的委派数、同一员工同时未结束的委派数、连续失败转人工的次数。 */
    static final int RUN_LIMIT = 5;
    static final int OPEN_LIMIT = 3;
    static final int FAILURE_LIMIT = 5;
    /** 首次回查在发起约 15 秒后，此后每次成功回查约 30 秒一次。 */
    static final int FIRST_CHECK_SECONDS = 15;
    static final int CHECK_SECONDS = 30;
    /** 认领一次回查后下次可认领的时间：回查本身超过它时另一实例可以接手。 */
    static final int CLAIM_SECONDS = 45;
    /** 连接限流（429）不算对端失败，稍后再查。 */
    static final int THROTTLED_SECONDS = 5;
    /** SENDING 停留超过它即视为发送途中进程退出，记为结果未知。 */
    static final int STUCK_SECONDS = 60;
    static final int SWEEP_LIMIT = 100;
    static final int LIST_DEFAULT = 10;
    static final int LIST_MAX = 50;
    static final int INPUT_MAX = A2aSupport.DEFAULT_INPUT_MAX;
    static final int ERROR_MAX = 1000;
    /** 回报消息里结果最多带这么多字，其余让员工用 get_a2a_task 读取（使用者消息上限 12000 字）。 */
    static final int REPORT_RESULT_CHARS = 8000;
    static final int HINT_MAX = 2000;
    static final String NOTE_UNKNOWN = "结果未知，已转人工核对";
    private static final String EVIDENCE_SKILL = "check-evidence";
    private static final String READ_ONLY_NOTE = "这是只读的回报会话：不能再发起委派；可以用 get_a2a_task 查询、supply_a2a_input 补交输入、cancel_a2a_task 取消。";
    private static final String OPEN_SQL = "('SENDING','SENT','INPUT_REQUIRED')";
    private static final String TRACKED_SQL = "('SENT','INPUT_REQUIRED')";
    private static final String FINAL_SQL = "('COMPLETED','FAILED','CANCELED','REJECTED','UNKNOWN','MANUAL')";
    private static final Set<String> STATUSES = Set.of(SENDING, SENT, INPUT_REQUIRED, REJECTED, UNKNOWN, MANUAL, COMPLETED, FAILED, CANCELED);
    private static final Set<String> WORKING = Set.of("SUBMITTED", "WORKING");
    /** 五个工具各自接受的参数。清单之外一律拒绝，员工与操作者只来自本轮令牌。 */
    private static final Map<String, List<String>> PARAMS = Map.of(
            DELEGATE, List.of("peer", "text", "skill", "input"),
            LIST, List.of("status", "limit"),
            GET, List.of("taskId"),
            SUPPLY, List.of("taskId", "text", "input"),
            CANCEL, List.of("taskId"));
    /** 指名员工或操作者的参数名。 */
    private static final Pattern IDENTITY_KEY = Pattern.compile("(?i)agent|employee|operator|owner|user|request|creator|subject|behalf");
    private static final Pattern TASK_KEY = Pattern.compile("[A-Za-z0-9-]{1,36}");

    private final CollaborationCommands cmd;
    private final A2aStore store;
    private final AgentMapper agents;
    private final AgentAccessService access;
    private final CollaborationAccess acl;
    private final PeerRegistry peers;
    private McpExternalOutputMasker masker = new McpExternalOutputMasker(null);
    private A2aProperties properties = new A2aProperties("", "", 20, 20, 1800, "", false, false);
    private SystemAuditService audit;
    private AgentConversationService conversations;

    @Autowired
    public A2aDelegations(CollaborationCommands cmd, A2aStore store, AgentMapper agents, AgentAccessService access,
                          CollaborationAccess acl, PeerRegistry peers) {
        this.cmd = cmd;
        this.store = store;
        this.agents = agents;
        this.access = access;
        this.acl = acl;
        this.peers = peers;
    }

    @Autowired(required = false)
    public void setMasker(McpExternalOutputMasker masker) { if (masker != null) this.masker = masker; }

    @Autowired(required = false)
    public void setProperties(A2aProperties properties) { if (properties != null) this.properties = properties; }

    @Autowired(required = false)
    public void setAudit(SystemAuditService audit) { if (audit != null) this.audit = audit; }

    /** 延迟注入：会话服务经工作台引用平台 MCP，而平台 MCP 延迟引用本类，不能成环。 */
    @Autowired(required = false)
    @Lazy
    public void setConversations(AgentConversationService conversations) { if (conversations != null) this.conversations = conversations; }

    // ---- 定位当前轮次 ----

    /** 当前请求携带的轮次令牌（平台 MCP 地址参数 turn），与对话工具的定位同一口径；不在请求线程中时为空。 */
    static String turnToken() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes servlet
                ? servlet.getRequest().getParameter("turn") : null;
    }

    /** 只认本轮令牌：没有令牌或令牌已失效即拒绝，不回落到“唯一进行中的轮次”。 */
    private AgentRunEntity requireTurn(String tool) {
        String token = turnToken();
        check(token != null && !token.isBlank(), tool + " 工具只能在数字员工的对话轮次中调用");
        var run = agents.findActiveRunByToolToken(token);
        check(run != null && token.equals(run.toolToken()), tool + " 工具只能在数字员工的对话轮次中调用，本轮对话已结束或令牌已失效");
        return run;
    }

    /** 写操作另要求运行中、未请求取消、租约未过期。 */
    private void requireActive(AgentRunEntity run) {
        check("RUNNING".equals(run.status()) && !run.cancelRequested(), "当前轮次已结束或正在停止，不能操作委派");
        check(run.leaseUntil() != null && run.leaseUntil().isAfter(cmd.now()), "当前轮次的租约已过期，不能操作委派");
    }

    private AgentConversationEntity conversationOf(AgentRunEntity run) {
        return run.conversationId() == null ? null : agents.findConversation(run.conversationId());
    }

    /** 会话来源须为 USER，或不带来源引用的 SCHEDULE（未纳管的定时轮次）。系统来源与 A2A 回报会话都不能发起。 */
    private static boolean delegatable(AgentConversationEntity conversation) {
        return conversation != null && (AgentConversationEntity.USER.equals(conversation.source())
                || AgentConversationEntity.SCHEDULE.equals(conversation.source())
                && (conversation.sourceRef() == null || conversation.sourceRef().isBlank()));
    }

    /** 当前轮次能否发起委派：委派开关已开，且会话来源允许。供工具清单裁剪 delegate_a2a_task 的可见性。 */
    public boolean delegatable(String token) {
        if (token == null || token.isBlank() || !properties.a2aDelegationOpen(cmd.switches)) return false;
        var run = agents.findActiveRunByToolToken(token);
        return run != null && token.equals(run.toolToken()) && delegatable(conversationOf(run));
    }

    // ---- 内部工具（契约 §8） ----

    /**
     * delegate_a2a_task：把任务交给已授权的对端。校验不过时给出原因，且不发出任何 HTTP 请求。
     * 发送意图先落库；发送后拿不到合格回执时委派记为 UNKNOWN，返回“结果未知，已转人工核对”，不重发。
     */
    public Map<String, Object> delegate(String arguments) {
        var run = requireTurn(DELEGATE);
        var prepared = prepare(args(DELEGATE, arguments));
        var created = cmd.transaction(() -> admit(run, prepared));
        var destination = destination(created.peerId());
        if (destination == null) return unknown(created.id(), "对端连接不可用，" + NOTE_UNKNOWN);
        try {
            var protocol = destination.protocol();
            var task = protocol.dispatch(outbound(created.messageId(), created.mode(), created.skillId(), created.inputText(), null, null),
                    destination.binding().token());
            var receipt = EvidenceProtocol.receipt(task, null, null);
            // 拿到任务号即登记回查；对端已给出其余状态时立刻到期，由回查路径统一处理。
            cmd.transaction(() -> {
                var row = lock(created.id());
                check(row != null && SENDING.equals(row.status()), NOTE_UNKNOWN);
                LocalDateTime at = cmd.now();
                changed(store.db.update("""
                        update pm_a2a_delegation set status='SENT',remote_task_id=?,remote_context_id=?,remote_status=?,next_check_at=?,updated_at=?
                        where id=? and status='SENDING'
                        """, receipt.taskId(), receipt.contextId(), receipt.state(),
                        at.plusSeconds(WORKING.contains(receipt.state()) ? FIRST_CHECK_SECONDS : 0), at, row.id()));
                event(row.id(), "SENT", "system", "remoteTask=" + receipt.taskId() + " state=" + receipt.state());
                return null;
            });
            if (!WORKING.contains(receipt.state())) absorb(created.id(), task, false);
            var result = toolView(store.delegation(created.id(), false), false);
            result.put("note", "任务已交给对端，对端任务号 " + receipt.taskId() + "。结果会作为回报回到你的会话，也可用 get_a2a_task 查询进度。");
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unknown(created.id(), NOTE_UNKNOWN);
        } catch (IOException | RuntimeException e) {
            log.warn("A2A delegation send was not confirmed. delegationId={}, errorType={}", created.id(), e.getClass().getSimpleName());
            return unknown(created.id(), NOTE_UNKNOWN);
        }
    }

    /** list_a2a_tasks：当前员工发起的委派，最近创建的在前。status 可选；limit 缺省 10，最大 50。 */
    public Map<String, Object> list(String arguments) {
        var run = requireTurn(LIST);
        var args = args(LIST, arguments);
        String status = optional(args, "status");
        if (status != null) {
            status = status.toUpperCase(Locale.ROOT);
            check(STATUSES.contains(status), "status 只能是 " + String.join("、", STATUSES.stream().sorted().toList()));
        }
        var items = store.delegations(run.agentId(), status, limit(args)).stream().map(item -> toolView(item, true)).toList();
        return fields("count", items.size(), "items", items);
    }

    /** get_a2a_task：状态与脱敏后的结果或原因。只能看本员工发起的委派。 */
    public Map<String, Object> get(String arguments) {
        var run = requireTurn(GET);
        return toolView(own(run, required(args(GET, arguments), "taskId")), false);
    }

    /** supply_a2a_input：对端要求补充输入时补交。补交的文本同样脱敏；结果未知时记为 UNKNOWN，不重发。 */
    public Map<String, Object> supply(String arguments) {
        var run = requireTurn(SUPPLY);
        requireActive(run);
        var args = args(SUPPLY, arguments);
        var delegation = own(run, required(args, "taskId"));
        check(INPUT_REQUIRED.equals(delegation.status()), "只在委派状态为 INPUT_REQUIRED（对端需要补充输入）时才能补交");
        check(delegation.remoteTaskId() != null, "委派缺少对端任务号，请联系管理员核对");
        var destination = destination(delegation.peerId());
        check(destination != null, "对端连接不可用，未补交");
        var message = outbound(id(), delegation.mode(), delegation.skillId(), content(args), delegation.remoteTaskId(),
                delegation.remoteContextId());
        String digest = hash(A2aSupport.compact(cmd.json, message));
        // 发送意图先落库：同一委派同时只接受一次补交；补交后可以再回报一次最终结果。
        var claimed = cmd.transaction(() -> {
            auditAgent(run, "A2A_SUPPLY", fields("delegationId", delegation.id(), "peerId", delegation.peerId(),
                    "sourceRunId", delegation.sourceRunId(), "remoteTaskId", delegation.remoteTaskId(),
                    "messageId", message.get("messageId"), "contentHash", digest));
            changed(store.db.update("""
                    update pm_a2a_delegation set status='SENDING',reported_at=null,updated_at=? where id=? and status='INPUT_REQUIRED'
                    """, cmd.now(), delegation.id()));
            return store.delegation(delegation.id(), false);
        });
        boolean notify;
        try {
            var task = destination.protocol().dispatch(message, destination.binding().token());
            EvidenceProtocol.receipt(task, delegation.remoteTaskId(), delegation.remoteContextId());
            notify = settle(claimed.id(), task, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unknown(claimed.id(), "补交输入的结果未知，需人工核对；核对后可用候选任务号找回");
        } catch (IOException | RuntimeException e) {
            log.warn("A2A input supply was not confirmed. delegationId={}, errorType={}", claimed.id(), e.getClass().getSimpleName());
            return unknown(claimed.id(), "补交输入的结果未知，需人工核对；核对后可用候选任务号找回");
        }
        if (notify) report(claimed.id());
        return toolView(store.delegation(claimed.id(), false), false);
    }

    /** cancel_a2a_task：只对未结束的委派。取消未获对端确认时不改状态，很快回查一次，以对端的实际状态为准。 */
    public Map<String, Object> cancel(String arguments) {
        var run = requireTurn(CANCEL);
        requireActive(run);
        var args = args(CANCEL, arguments);
        var delegation = own(run, required(args, "taskId"));
        check(!SENDING.equals(delegation.status()), "委派正在发送，请稍后再取消");
        check(delegation.open(), "委派已结束，不能取消");
        var destination = destination(delegation.peerId());
        check(destination != null, "对端连接不可用，未取消");
        cmd.transaction(() -> {
            auditAgent(run, "A2A_CANCEL", fields("delegationId", delegation.id(), "peerId", delegation.peerId(),
                    "sourceRunId", delegation.sourceRunId(), "remoteTaskId", delegation.remoteTaskId()));
            return null;
        });
        JsonNode task;
        try {
            task = destination.protocol().cancel(delegation.remoteTaskId(), destination.binding().token());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("取消请求被中断，结果未知，将回查对端的实际状态");
        } catch (IOException | RuntimeException e) {
            log.warn("A2A cancellation was not confirmed. delegationId={}, errorType={}", delegation.id(), e.getClass().getSimpleName());
            store.db.update("update pm_a2a_delegation set next_check_at=? where id=? and status in " + TRACKED_SQL,
                    cmd.now(), delegation.id());
            var result = toolView(store.delegation(delegation.id(), false), false);
            result.put("note", "取消请求未获对端确认，将回查对端的实际状态");
            return result;
        }
        absorb(delegation.id(), task, false);
        var result = toolView(store.delegation(delegation.id(), false), false);
        result.put("note", CANCELED.equals(result.get("status")) ? "已按你的请求取消。"
                : "已向对端发出取消请求，结束后结果会作为回报回到你的会话。");
        return result;
    }

    // ---- 管理接口（契约 §7） ----

    /** 委派记录，最近创建的在前。持 agent:view 的登录用户可读；status 可选。列表里的结果只取前 500 字。 */
    public Page<DelegationView> page(Subject who, int page, int size, String status) {
        human(who, false);
        offset(page, size);
        List<Object> parameters = new ArrayList<>();
        String where = "";
        if (status != null && !status.isBlank()) {
            String filter = status.strip().toUpperCase(Locale.ROOT);
            if (!STATUSES.contains(filter)) throw invalid("status 只能是 " + String.join("、", STATUSES.stream().sorted().toList()));
            where = " where status=?";
            parameters.add(filter);
        }
        Object[] args = parameters.toArray();
        long total = store.count("select count(*) from pm_a2a_delegation" + where, args);
        var items = store.list(Delegation.class, "select * from pm_a2a_delegation" + where
                + " order by created_at desc,id desc limit " + size + " offset " + (page - 1) * size, args).stream()
                .map(item -> view(item, true)).toList();
        return new Page<>(items, total, page, size);
    }

    /** 管理请求里只有 requestKey 的，补上收据所需的形式。 */
    private record Key(String requestKey) implements Command {
        @Override public Long expectedVersion() { return null; }
    }

    /**
     * 未知发送的找回：管理员给出候选任务号，平台读取对端该任务最近 100 条消息，
     * 消息号与完整内容摘要都相符才建立关联并继续跟踪（事件 RECOVERED），匹配不上保持人工核对。两种结果都写操作日志。
     */
    public DelegationView recover(Subject who, String id, RecoverInput in) {
        human(who, true);
        var delegation = store.delegation(text(id, 36), false);
        if (delegation == null) throw hidden();
        if (!UNKNOWN.equals(delegation.status()) && !MANUAL.equals(delegation.status())) throw conflict("只有结果未知或已转人工的委派需要核对");
        String candidate = text(in.taskId(), 100).strip();
        if (!TASK_KEY.matcher(candidate).matches()) throw invalid("候选任务号无效");
        var destination = destination(delegation.peerId());
        if (destination == null) throw unavailable("对端连接不可用，未读取到任务历史");
        JsonNode history;
        try {
            history = destination.protocol().task(candidate, destination.binding().token(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("读取对端任务历史被中断，请稍后重试");
        } catch (IOException | RuntimeException e) {
            throw unavailable("对端不可用，未读取到任务历史");
        }
        var outcome = new AtomicReference<String>();
        cmd.run(who, "A2A_DELEGATION_RECOVER", id, new Key(in.requestKey()), () -> {
            human(who, true);
            var peer = peers.peer(delegation.peerId());
            return new Target(peer == null ? null : peer.teamId(), null);
        }, trace -> {
            var row = lock(id);
            if (row == null || !UNKNOWN.equals(row.status()) && !MANUAL.equals(row.status()))
                throw conflict("委派状态已变化，请刷新后重新核对");
            boolean matched = candidate.equals(history.path("id").asText("")) && matches(row, history);
            if (matched) {
                var receipt = EvidenceProtocol.receipt(history, candidate, null);
                changed(store.db.update("""
                        update pm_a2a_delegation set remote_task_id=?,remote_context_id=?,status='SENT',remote_status=?,failures=0,
                            next_check_at=?,finished_at=null,error_text=null,reported_at=null,updated_at=? where id=? and status in ('UNKNOWN','MANUAL')
                        """, receipt.taskId(), receipt.contextId(), receipt.state(), cmd.now(), cmd.now(), row.id()));
                event(row.id(), "RECOVERED", who.ref(), "remoteTask=" + receipt.taskId() + " state=" + receipt.state());
            }
            outcome.set(matched ? "RECOVERED" : "UNMATCHED");
            operation(who, "RECOVER", "A2A_DELEGATION", id, matched ? "RECOVERED" : "UNMATCHED",
                    matched ? "已关联对端任务 " + candidate : "候选任务 " + candidate + " 的历史里没有相符的消息");
            return new Result(id, 0, matched ? "RECOVERED" : "UNMATCHED", trace);
        });
        if (!"RECOVERED".equals(outcome.get()))
            throw conflict("候选任务 " + candidate + " 的历史里没有消息号与内容摘要都相符的消息，保持人工核对");
        // 已建立关联：对端的当前状态立即落库，之后按常规回查。
        absorb(id, history, false);
        return view(store.delegation(id, false), false);
    }

    // ---- 跟踪：由 A2aDelegationWatch 定时调用 ----

    /** 每个 sweep 周期调用：发送途中失联的记为未知；到期的委派逐个回查；到达终态而尚未回报的回报员工。 */
    public void sweep() {
        if (!properties.a2aDelegationOpen(cmd.switches)) return;
        LocalDateTime now = cmd.now();
        for (var stuck : store.list(Delegation.class, "select * from pm_a2a_delegation where status='SENDING' and updated_at<? order by updated_at limit "
                + SWEEP_LIMIT, now.minusSeconds(STUCK_SECONDS))) guard("stuck", stuck.id(), () -> unknown(stuck.id(), NOTE_UNKNOWN));
        for (var due : store.list(Delegation.class, "select * from pm_a2a_delegation where status in " + TRACKED_SQL
                + " and next_check_at<=? order by next_check_at limit " + SWEEP_LIMIT, now)) {
            // 先认领再回查：多实例下同一委派同一时刻只有一个实例在查。
            if (store.db.update("update pm_a2a_delegation set next_check_at=? where id=? and status in " + TRACKED_SQL
                    + " and next_check_at<=?", now.plusSeconds(CLAIM_SECONDS), due.id(), now) != 1) continue;
            guard("poll", due.id(), () -> poll(due));
        }
        for (var pending : store.list(Delegation.class, "select * from pm_a2a_delegation where reported_at is null and next_check_at<=? and status in "
                + FINAL_SQL + " order by next_check_at limit " + SWEEP_LIMIT, now)) guard("report", pending.id(), () -> report(pending.id()));
    }

    private void guard(String step, String id, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            log.warn("A2A delegation {} failed. delegationId={}, errorType={}", step, id, ex.getClass().getSimpleName());
        }
    }

    /** 回查一次：对端仍在进行就约 30 秒后再查；连续 5 次失败记为 MANUAL 并回报；回执不符契约记为 MANUAL 并保留原数据。 */
    private void poll(Delegation due) {
        var destination = destination(due.peerId());
        if (destination == null) {
            failed(due, "对端连接不可用");
            return;
        }
        JsonNode task;
        try {
            task = destination.protocol().task(due.remoteTaskId(), destination.binding().token(), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed(due, "回查被中断");
            return;
        } catch (Rejected throttled) {
            if (throttled.status == 429) store.db.update("update pm_a2a_delegation set next_check_at=? where id=? and status in " + TRACKED_SQL,
                    cmd.now().plusSeconds(THROTTLED_SECONDS), due.id());
            else failed(due, "连接不可用");
            return;
        } catch (IOException | RuntimeException e) {
            failed(due, e.getClass().getSimpleName());
            return;
        }
        absorb(due.id(), task, false);
    }

    private void failed(Delegation due, String why) {
        var manual = new AtomicBoolean();
        cmd.transaction(() -> {
            var row = lock(due.id());
            if (row == null || !row.open() || SENDING.equals(row.status())) return null;
            LocalDateTime at = cmd.now();
            int failures = row.failures() + 1;
            if (failures >= FAILURE_LIMIT) {
                changed(store.db.update("""
                        update pm_a2a_delegation set status='MANUAL',failures=?,error_text=?,next_check_at=?,finished_at=?,updated_at=?
                        where id=? and status in
                        """ + TRACKED_SQL, failures, A2aSupport.cut("连续 " + FAILURE_LIMIT + " 次回查失败（" + why + "），已转人工核对", ERROR_MAX),
                        at, at, at, row.id()));
                event(row.id(), "MANUAL", "system", "reason=POLL_FAILED");
                manual.set(true);
            } else changed(store.db.update("update pm_a2a_delegation set failures=?,next_check_at=?,updated_at=? where id=? and status in " + TRACKED_SQL,
                    failures, at.plusSeconds(CHECK_SECONDS), at, row.id()));
            return null;
        });
        if (manual.get()) report(due.id());
    }

    /** 回执不符契约或对端要求授权：记为 MANUAL，保留脱敏后的原数据。只对回查中的委派生效。 */
    private void manual(String id, String note, JsonNode task) {
        cmd.transaction(() -> {
            var row = lock(id);
            if (row == null || !row.open()) return null;
            LocalDateTime at = cmd.now();
            changed(store.db.update("""
                    update pm_a2a_delegation set status='MANUAL',remote_status=coalesce(?,remote_status),error_text=?,result=coalesce(?,result),
                        failures=0,next_check_at=?,finished_at=?,updated_at=? where id=? and status in
                    """ + TRACKED_SQL, state(task), A2aSupport.cut(note, ERROR_MAX), raw(task), at, at, at, row.id()));
            event(row.id(), "MANUAL", "system", "reason=" + note);
            return null;
        });
        report(id);
    }

    /** 发送（含补交）没有得到合格确认：委派记为 UNKNOWN 并回报，永不重发。行已不是 SENDING 时不动。 */
    private Map<String, Object> unknown(String id, String note) {
        var row = cmd.transaction(() -> {
            var current = lock(id);
            if (current == null || !SENDING.equals(current.status())) return current;
            LocalDateTime at = cmd.now();
            changed(store.db.update("""
                    update pm_a2a_delegation set status='UNKNOWN',error_text=?,next_check_at=?,finished_at=?,updated_at=? where id=? and status='SENDING'
                    """, A2aSupport.cut(note, ERROR_MAX), at, at, at, id));
            event(id, "UNKNOWN", "system", "reason=SEND_UNCONFIRMED");
            return store.delegation(id, false);
        });
        if (row != null && UNKNOWN.equals(row.status())) report(id);
        return toolView(row, false);
    }

    /** 处理一份对端回执并按需回报。回执不符契约时记为 MANUAL（保留原数据）并回报。 */
    private void absorb(String id, JsonNode task, boolean continuation) {
        boolean notify;
        try {
            notify = settle(id, task, continuation);
        } catch (Rejected invalid) {
            manual(id, "对端回执不符合契约，已转人工核对", task);
            return;
        }
        if (notify) report(id);
    }

    /**
     * 用对端的 Task 回执更新委派：发送后的首个回执、补交、取消与回查共用。返回是否需要回报。
     * 行已不在跟踪中时不做事；回执不符契约时抛出 400，由调用方决定记为 MANUAL 还是 UNKNOWN。
     */
    private boolean settle(String id, JsonNode task, boolean continuation) {
        var notify = new AtomicBoolean();
        cmd.transaction(() -> {
            var row = lock(id);
            if (row == null || !row.open()) return null;
            var receipt = EvidenceProtocol.receipt(task, row.remoteTaskId(), row.remoteContextId());
            LocalDateTime at = cmd.now();
            String link = ",remote_task_id=coalesce(remote_task_id,?),remote_context_id=coalesce(remote_context_id,?)";
            switch (receipt.state()) {
                case "SUBMITTED", "WORKING" -> changed(store.db.update("""
                        update pm_a2a_delegation set status='SENT',remote_status=?,error_text=null,failures=0,next_check_at=?,updated_at=?
                        """ + link + " where id=? and status in " + OPEN_SQL,
                        receipt.state(), at.plusSeconds(CHECK_SECONDS), at, receipt.taskId(), receipt.contextId(), row.id()));
                case "INPUT_REQUIRED" -> {
                    // 需要输入只通知一次：状态刚变成 INPUT_REQUIRED，或上一次通知没有发出。补交后的回执由工具结果告知，不再通知。
                    boolean transition = !INPUT_REQUIRED.equals(row.status());
                    String hint = hint(task);
                    changed(store.db.update("""
                            update pm_a2a_delegation set status='INPUT_REQUIRED',remote_status='INPUT_REQUIRED',result=coalesce(?,result),failures=0,
                                next_check_at=?,updated_at=?
                            """ + link + " where id=? and status in " + OPEN_SQL,
                            hint, at.plusSeconds(CHECK_SECONDS), at, receipt.taskId(), receipt.contextId(), row.id()));
                    if (transition) event(row.id(), "INPUT_REQUIRED", "system", "remoteTask=" + receipt.taskId());
                    notify.set(row.reportedAt() == null && !continuation && (transition || row.reportRunId() == null));
                }
                case "COMPLETED" -> {
                    String result = masked(EvidenceProtocol.artifact(cmd.json, row.mode(), row.skillId(), task, inputRef(row)),
                            !TEXT.equals(row.mode()));
                    changed(store.db.update("""
                            update pm_a2a_delegation set status='COMPLETED',remote_status='COMPLETED',result=?,error_text=null,failures=0,
                                next_check_at=?,finished_at=?,updated_at=?
                            """ + link + " where id=? and status in " + OPEN_SQL,
                            result, at, at, at, receipt.taskId(), receipt.contextId(), row.id()));
                    event(row.id(), "COMPLETED", "system", "remoteTask=" + receipt.taskId());
                    notify.set(row.reportedAt() == null);
                }
                case "FAILED", "REJECTED", "CANCELED" -> {
                    changed(store.db.update("""
                            update pm_a2a_delegation set status=?,remote_status=?,error_text=?,result=coalesce(?,result),failures=0,next_check_at=?,
                                finished_at=?,updated_at=?
                            """ + link + " where id=? and status in " + OPEN_SQL,
                            receipt.state(), receipt.state(), reason(receipt.state(), task), hint(task), at, at, at,
                            receipt.taskId(), receipt.contextId(), row.id()));
                    // 被拒绝按失败记事件，原因代码写 REJECTED。
                    event(row.id(), "CANCELED".equals(receipt.state()) ? "CANCELED" : "FAILED", "system",
                            "remoteTask=" + receipt.taskId() + ("REJECTED".equals(receipt.state()) ? " reason=REJECTED" : ""));
                    notify.set(row.reportedAt() == null);
                }
                default -> {
                    changed(store.db.update("""
                            update pm_a2a_delegation set status='MANUAL',remote_status='AUTH_REQUIRED',error_text=?,result=coalesce(?,result),failures=0,
                                next_check_at=?,finished_at=?,updated_at=?
                            """ + link + " where id=? and status in " + TRACKED_SQL,
                            "对端要求补充授权，需人工核实授权", raw(task), at, at, at, receipt.taskId(), receipt.contextId(), row.id()));
                    event(row.id(), "MANUAL", "system", "reason=AUTH_REQUIRED");
                    notify.set(row.reportedAt() == null);
                }
            }
            return null;
        });
        return notify.get();
    }

    // ---- 回报 ----

    /**
     * 给员工新开来源 A2A_REPORT 的一轮，发起人取原轮次的发起人，消息里是脱敏后的结果或原因。
     * 行锁加条件更新（reported_at is null）保证同一委派只回报一次，服务重启后到期的委派由 sweep 补报；
     * 新开轮次与登记回报在同一事务里。员工已停用或发起人已失效时记下原因并视为已处理，不再循环。
     */
    void report(String id) {
        var delegation = store.delegation(id, false);
        if (delegation == null || delegation.reportedAt() != null || !(delegation.terminal() || INPUT_REQUIRED.equals(delegation.status()))) return;
        String blocker = blocker(delegation);
        if (blocker != null) {
            undelivered(delegation, blocker);
            return;
        }
        try {
            cmd.transaction(() -> {
                var row = lock(id);
                if (row == null || row.reportedAt() != null || !(row.terminal() || INPUT_REQUIRED.equals(row.status()))) return null;
                var peer = peers.peer(row.peerId());
                var turn = conversations.startPatrolTurn(row.agentId(), AgentConversationEntity.A2A_REPORT, row.id(),
                        title(row, peer), message(row, peer), row.requestedBy(), null);
                LocalDateTime at = cmd.now();
                changed(store.db.update("""
                        update pm_a2a_delegation set report_run_id=?,reported_at=?,updated_at=? where id=? and reported_at is null
                        """, turn.run().id(), at, at, row.id()));
                event(row.id(), "REPORTED", "system", "runId=" + turn.run().id() + " state=" + row.status());
                return null;
            });
        } catch (RuntimeException ex) {
            log.warn("A2A report-back was not sent. delegationId={}, errorType={}", id, ex.getClass().getSimpleName());
            later(delegation);
        }
    }

    /** 回报确定发不出的原因：员工已停用或删除，或发起人不再是可用用户、无权访问该员工。 */
    private String blocker(Delegation delegation) {
        var agent = agents.findAgent(delegation.agentId());
        if (agent == null || !agent.enabled()) return "AGENT_DISABLED";
        try {
            var actor = access.actor(delegation.requestedBy());
            actor.require("agent:task:operate");
            access.requireAgentManage(actor, agent);
        } catch (RuntimeException ex) {
            return "REQUESTER_INVALID";
        }
        return null;
    }

    private void undelivered(Delegation delegation, String reason) {
        cmd.transaction(() -> {
            var row = lock(delegation.id());
            if (row == null || row.reportedAt() != null) return null;
            LocalDateTime at = cmd.now();
            store.db.update("update pm_a2a_delegation set reported_at=?,updated_at=?,error_text=? where id=? and reported_at is null",
                    at, at, join(row.errorText(), "回报未送达：" + reason), row.id());
            return null;
        });
        agents.insertAudit(id(), "AGENT", delegation.agentId(), "A2A_REPORT_SKIPPED", "system",
                cmd.encode(fields("delegationId", delegation.id(), "reason", reason)), cmd.now());
    }

    /** 回报暂时发不出（例如待执行轮次已满）：约 30 秒后再试，连续 5 次后记为未送达。 */
    private void later(Delegation delegation) {
        cmd.transaction(() -> {
            var row = lock(delegation.id());
            if (row == null || row.reportedAt() != null) return null;
            LocalDateTime at = cmd.now();
            int failures = row.failures() + 1;
            if (failures >= FAILURE_LIMIT) store.db.update("""
                    update pm_a2a_delegation set reported_at=?,failures=?,error_text=?,updated_at=? where id=? and reported_at is null
                    """, at, failures, join(row.errorText(), "回报未送达：多次尝试失败"), at, row.id());
            else changed(store.db.update("""
                    update pm_a2a_delegation set failures=?,next_check_at=?,updated_at=? where id=? and reported_at is null
                    """, failures, at.plusSeconds(CHECK_SECONDS), at, row.id()));
            return null;
        });
    }

    // ---- 发起 ----

    private record Prepared(String alias, String mode, String skill, String input) {}

    /** 入参形状与内容：peer 加 text，或 peer 加 skill 与 input；文本先脱敏，记录与发送都用脱敏后的文本。 */
    private Prepared prepare(JsonNode args) {
        String alias = required(args, "peer");
        check(alias.length() <= 100, "peer 不能超过 100 字符");
        boolean text = args.hasNonNull("text"), structured = args.hasNonNull("skill") || args.hasNonNull("input");
        check(text != structured, text ? "text 与 skill、input 只能提供其一" : "须提供 text，或 skill 与 input");
        if (text) return new Prepared(alias, TEXT, null, masked(required(args, "text")));
        String skill = required(args, "skill");
        check(skill.matches("[a-z0-9_-]{1,64}") && !TASK_SKILL.equals(skill),
                "skill 须是对端卡片里的技能标识（1 至 64 位的小写字母、数字、下划线或连字符）；文本任务请用 text");
        String input = structuredInput(args.get("input"));
        // 回环对端上的隔离试点技能沿用扁平输入，结构在发送前就说清楚，不等到落库后才由序列化报错。
        if (EVIDENCE_SKILL.equals(skill)) {
            try {
                cmd.json.treeToValue(args.get("input"), EvidenceProtocol.Input.class);
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException("check-evidence 的输入须是隔离试点的结构：skill、inputRef（demo-加数字）、checkKeys 与 observedKeys");
            }
        }
        return new Prepared(alias, DATA, skill, input);
    }

    /**
     * 事务内的校验，按顺序：当前轮次、会话来源、开关、对端、授权、数量、文本权限。任一步不通过即抛出原因，不发出 HTTP。
     * 通过后写入状态为 SENDING 的委派并记审计。锁定轮次行与授权行，同一轮次、同一授权上的并发发起在此排队，数量上限因此准确。
     */
    private Delegation admit(AgentRunEntity turn, Prepared prepared) {
        // 1. 当前轮次：令牌有效、运行中、未请求取消、租约未过期。
        var run = agents.lockRun(turn.id());
        check(run != null && turnToken().equals(run.toolToken()) && "RUNNING".equals(run.status()) && !run.cancelRequested(),
                DELEGATE + " 工具只能在数字员工的对话轮次中调用，本轮对话已结束或令牌已失效");
        requireActive(run);
        // 2. 会话来源：USER，或不带来源引用的 SCHEDULE。
        check(delegatable(conversationOf(run)), "当前会话不能发起委派");
        // 3. 开关。
        check(cmd.switches.enabled(), "协作能力尚未启用");
        check(cmd.switches.a2a(), "A2A 连接未启用");
        check(properties.a2aDelegationOpen(cmd.switches), "数字员工委派未启用");
        // 4. 对端。
        var peer = peer(prepared.alias());
        check(peer.enabled(), "对端不存在或未启用");
        check(!"IN".equals(peer.flowMode()), "对端仅接收，不能向它发起委派");
        check(peer.delegationEnabled(), "对端未允许数字员工委派");
        String problem = peers.outboundProblem(peer);
        check(problem == null, "对端连接不可用：" + problem);
        // 5. 授权：存在、启用、在有效期内；模式与技能在授权范围内。
        var grant = store.grant(peer.id(), run.agentId(), true);
        check(grant != null, "没有授权：该对端没有授权给当前员工");
        check(grant.enabled(), "没有授权：授权已停用");
        check(grant.validUntil().isAfter(cmd.now()), "没有授权：授权已过期");
        if (TEXT.equals(prepared.mode())) check(grant.allowText(), "模式或技能未授权：该授权不允许文本任务");
        else {
            check(grant.allowData(), "模式或技能未授权：该授权不允许结构化任务");
            check(A2aSupport.strings(cmd.json, grant.skillsJson()).contains(prepared.skill()),
                    "模式或技能未授权：技能 " + prepared.skill() + " 不在授权范围内");
        }
        // 6. 数量：本轮、该员工同时未结束、当日该授权。
        check(store.count("select count(*) from pm_a2a_delegation where source_run_id=?", run.id()) < RUN_LIMIT,
                "数量已达上限：本轮已发起 " + RUN_LIMIT + " 个委派");
        check(store.count("select count(*) from pm_a2a_delegation where agent_id=? and status in " + OPEN_SQL, run.agentId()) < OPEN_LIMIT,
                "数量已达上限：同时未结束的委派已达 " + OPEN_LIMIT + " 个");
        check(store.count("select count(*) from pm_a2a_delegation where grant_id=? and created_at>=?", grant.id(),
                cmd.now().toLocalDate().atStartOfDay()) < grant.dailyLimit(),
                "数量已达上限：今日该授权的委派数已达每日上限 " + grant.dailyLimit());
        // 7. 文本：治理开启时授权的文本权限须经另一名管理员确认。
        if (TEXT.equals(prepared.mode()) && cmd.switches.governance()) check(grant.textConfirmedAt() != null, "文本权限待确认");
        // 回环对端上的隔离试点技能沿用扁平输入；它只用于回环。
        check(!EVIDENCE_SKILL.equals(prepared.skill()) || loopback(peer.endpoint()), "技能 check-evidence 只用于回环上的隔离试点对端");
        String delegationId = id();
        var message = outbound(id(), prepared.mode(), prepared.skill(), prepared.input(), null, null);
        String digest = hash(A2aSupport.compact(cmd.json, message));
        LocalDateTime at = cmd.now();
        store.db.update("""
                insert into pm_a2a_delegation(id,peer_id,grant_id,agent_id,source_run_id,source_conversation_id,requested_by,message_id,mode,skill_id,
                    input_text,content_hash,status,failures,created_at,updated_at)
                values(?,?,?,?,?,?,?,?,?,?,?,?,'SENDING',0,?,?)
                """, delegationId, peer.id(), grant.id(), run.agentId(), run.id(), run.conversationId(), run.requestedBy(),
                message.get("messageId"), prepared.mode(), prepared.skill(), prepared.input(), digest, at, at);
        auditAgent(run, "A2A_DELEGATE", fields("delegationId", delegationId, "peerId", peer.id(), "peer", peer.credentialRef(),
                "grantId", grant.id(), "sourceRunId", run.id(), "mode", prepared.mode(), "skill", prepared.skill(),
                "messageId", message.get("messageId"), "contentHash", digest));
        event(delegationId, "CREATED", actor(run), "peer=" + peer.id() + " grant=" + grant.id() + " mode=" + prepared.mode()
                + " skill=" + prepared.skill());
        return store.delegation(delegationId, false);
    }

    // ---- 内部 ----

    private static void check(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }

    private static String cut(String value, int max) { return A2aSupport.cut(value, max); }

    private static String join(String existing, String note) {
        return cut(existing == null || existing.isBlank() ? note : existing + "；" + note, ERROR_MAX);
    }

    private Delegation lock(String id) { return store.delegation(id, true); }

    private void event(String id, String type, String actor, String detail) {
        A2aSupport.event(store.db, A2aSupport.EVENT_DELEGATION, id, type, actor, detail, cmd.now());
    }

    private void human(Subject who, boolean writes) {
        if (who.delegated()) throw denied();
        if (writes) acl.admin(who);
        else acl.login(who, false);
    }

    /** 员工发起的动作写员工审计：操作者记成 agent/<员工>/by/<发起人>，载荷记真实的对端与原轮次，不含正文。 */
    private void auditAgent(AgentRunEntity run, String action, Map<String, Object> payload) {
        agents.insertAudit(id(), "AGENT", run.agentId(), action, actor(run), cmd.encode(payload), cmd.now());
    }

    private static String actor(AgentRunEntity run) { return "agent/" + run.agentId() + "/by/" + run.requestedBy(); }

    /** 协作管理员的操作日志（AC-12）：只有标识、结果与候选任务号。 */
    private void operation(Subject who, String action, String type, String target, String result, String after) {
        if (audit != null) audit.operation(who.user(), "agent:manage", action, type, target, null, after, result, null, null);
    }

    private PeerRegistry.Peer peer(String alias) {
        var found = peers.peers(alias);
        check(!found.isEmpty(), "对端不存在或未启用");
        check(found.size() == 1, "对端别名不唯一，请联系管理员");
        return found.getFirst();
    }

    private PeerRegistry.Destination destination(String peerId) { return peers.destination(peers.peer(peerId)); }

    /** 只能操作本员工发起的委派。 */
    private Delegation own(AgentRunEntity run, String taskId) {
        check(TASK_KEY.matcher(taskId).matches(), "taskId 无效");
        var delegation = store.delegation(taskId, false);
        check(delegation != null && run.agentId().equals(delegation.agentId()), "委派不存在或不属于当前员工");
        return delegation;
    }

    private static boolean loopback(String endpoint) {
        byte[] raw = A2aProperties.literalOrNull(URI.create(endpoint).getHost());
        return raw != null && A2aProperties.loopback(raw);
    }

    /**
     * 发往对端的 A2A Message：文本任务是 text Part；结构化技能是 {data:{skill,input}}；
     * 回环对端上的 check-evidence 沿用隔离试点的扁平输入。补交输入时带 contextId 与 taskId。
     */
    private Map<String, Object> outbound(String messageId, String mode, String skill, String input, String taskId, String contextId) {
        Object part;
        if (TEXT.equals(mode)) part = fields("text", input);
        else if (EVIDENCE_SKILL.equals(skill))
            part = fields("data", cmd.json.treeToValue(cmd.json.readTree(input), EvidenceProtocol.Input.class));
        else part = fields("data", fields("skill", skill, "input", cmd.json.readTree(input)));
        var message = fields("messageId", messageId, "role", "ROLE_USER", "parts", List.of(part));
        if (taskId != null) {
            message.put("contextId", contextId);
            message.put("taskId", taskId);
        }
        return message;
    }

    /** 对端任务历史里是否有本委派发出的消息：消息号相同，且内容摘要相同。对端回显时键序不同的，按规范化后的内容比对。 */
    private boolean matches(Delegation row, JsonNode history) {
        var outbound = cmd.json.readTree(A2aSupport.compact(cmd.json,
                outbound(row.messageId(), row.mode(), row.skillId(), row.inputText(), null, null)));
        for (var message : history.path("history")) {
            if (!row.messageId().equals(message.path("messageId").asText(""))) continue;
            if (hash(A2aSupport.compact(cmd.json, message)).equals(row.contentHash()) || canonical(message).equals(canonical(outbound))) return true;
        }
        return false;
    }

    /** 规范化 JSON：对象的键按字典序，数组与标量原样。 */
    private String canonical(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "null";
        if (node.isObject()) {
            var keys = new ArrayList<String>();
            for (var entry : node.properties()) keys.add(entry.getKey());
            Collections.sort(keys);
            var out = new StringBuilder("{");
            for (String key : keys) out.append(out.length() == 1 ? "" : ",").append(cmd.encode(key)).append(':').append(canonical(node.get(key)));
            return out.append('}').toString();
        }
        if (node.isArray()) {
            var out = new StringBuilder("[");
            for (var item : node) out.append(out.length() == 1 ? "" : ",").append(canonical(item));
            return out.append(']').toString();
        }
        return node.toString();
    }

    /** check-evidence 委派的成果引用须与发出去的输入一致；其余技能没有引用。 */
    private String inputRef(Delegation row) {
        return EVIDENCE_SKILL.equals(row.skillId()) ? cmd.json.readTree(row.inputText()).path("inputRef").asText(null) : null;
    }

    private static String state(JsonNode task) {
        return task == null ? null : task.path("status").path("state").asText("").replaceFirst("^TASK_STATE_", "");
    }

    /** 不符合契约的回执原样保留（脱敏、截断），供人工核对。 */
    private String raw(JsonNode task) {
        return task == null ? null : masked(A2aSupport.compact(cmd.json, task), true);
    }

    /** 成果脱敏后保存：文本直接脱敏；JSON 脱敏后重新压成紧凑格式。超过上限时截断。 */
    private String masked(String artifact, boolean json) {
        if (artifact == null) return null;
        String masked = masker.maskExternalResult(artifact);
        if (json) {
            try {
                masked = A2aSupport.compact(cmd.json, cmd.json.readTree(masked));
            } catch (RuntimeException ignored) {
                // 脱敏后不再是合法 JSON 时保留脱敏文本。
            }
        }
        return cut(masked, A2aSupport.RESULT_MAX);
    }

    /** 出站文本：先脱敏再限长，记录与发送都用脱敏后的文本。 */
    private String masked(String text) {
        check(text.length() <= A2aSupport.TEXT_MAX, "文本超过 " + A2aSupport.TEXT_MAX + " 字符");
        String masked = masker.maskExternalResult(text);
        check(masked != null && !masked.isBlank(), "text 不能为空");
        check(masked.length() <= A2aSupport.TEXT_MAX, "脱敏后的文本超过 " + A2aSupport.TEXT_MAX + " 字符");
        return masked;
    }

    /** 结构化输入：须是 JSON 对象，序列化后不超过 64 KiB。返回紧凑 JSON。 */
    private String structuredInput(JsonNode input) {
        check(input != null && input.isObject(), "input 须是 JSON 对象");
        String encoded = A2aSupport.compact(cmd.json, input);
        check(encoded.getBytes(StandardCharsets.UTF_8).length <= INPUT_MAX, "结构化输入超过 " + INPUT_MAX + " 字节");
        return encoded;
    }

    /** 补交内容：text 或 input 二选一，文本同样脱敏。 */
    private String content(JsonNode args) {
        boolean text = args.hasNonNull("text"), input = args.hasNonNull("input");
        check(text != input, "text 与 input 须提供其一");
        return text ? masked(required(args, "text")) : structuredInput(args.get("input"));
    }

    /** 对端在要求输入或失败时给出的说明：状态消息或第一个成果里的文本，脱敏并截断。 */
    private String hint(JsonNode task) {
        for (var text : List.of(task.path("status").path("message").path("parts").path(0).path("text"),
                task.path("artifacts").path(0).path("parts").path(0).path("text"))) {
            if (text.isTextual() && !text.asText().isBlank()) return cut(masker.maskExternalResult(text.asText()), HINT_MAX);
        }
        return null;
    }

    /** 对端终态的原因：一句结论，加对端给出的原因代码与说明（脱敏）。 */
    private String reason(String state, JsonNode task) {
        String head = switch (state) {
            case "REJECTED" -> "对端拒绝了任务";
            case "CANCELED" -> "任务已取消";
            default -> "对端执行失败";
        };
        String code = task.path("metadata").path("reason").asText("");
        String text = head + (code.matches("[A-Za-z0-9_]{1,64}") ? "（原因代码：" + code + "）" : "");
        String description = hint(task);
        return cut(description == null ? text : text + "：" + description, ERROR_MAX);
    }

    private static String title(Delegation row, PeerRegistry.Peer peer) {
        String outcome = switch (row.status()) {
            case COMPLETED -> "已完成";
            case INPUT_REQUIRED -> "需要补充输入";
            case FAILED -> "执行失败";
            case REJECTED -> "被拒绝";
            case CANCELED -> "已取消";
            case UNKNOWN -> "结果未知";
            default -> "待人工核对";
        };
        return cut("A2A 委派" + outcome + "：" + (peer == null ? row.peerId() : peer.credentialRef()), 100);
    }

    /** 回报给员工的消息：对端的结果（脱敏后的前一段）或原因，并说明这是只读的回报会话。 */
    private String message(Delegation row, PeerRegistry.Peer peer) {
        var text = new StringBuilder("【A2A 委派结果】\n你交给对端「").append(peer == null ? row.peerId() : peer.credentialRef()).append("」的任务");
        if (INPUT_REQUIRED.equals(row.status())) text.append("：对端需要补充输入。");
        else text.append(switch (row.status()) {
            case COMPLETED -> "已完成。";
            case FAILED -> "执行失败。";
            case REJECTED -> "被对端拒绝。";
            case CANCELED -> "已取消。";
            case UNKNOWN -> "结果未知，已转人工核对；平台不会重发。";
            default -> "已转人工核对。";
        });
        text.append("\n任务号：").append(row.id());
        if (row.remoteTaskId() != null) text.append("（对端任务号：").append(row.remoteTaskId()).append("）");
        text.append("\n模式：").append(TEXT.equals(row.mode()) ? "文本" : "结构化，技能 " + row.skillId());
        if (INPUT_REQUIRED.equals(row.status())) {
            if (row.result() != null) text.append("\n对端的说明：").append(row.result());
            text.append("\n请用 supply_a2a_input 补交输入，taskId 填上面的任务号。");
        } else if (row.errorText() != null) text.append("\n原因：").append(row.errorText());
        if (COMPLETED.equals(row.status()) && row.result() != null) {
            text.append("\n结果：\n").append(cut(row.result(), REPORT_RESULT_CHARS));
            if (row.result().length() > REPORT_RESULT_CHARS)
                text.append("\n（结果较长，这里只带前 ").append(REPORT_RESULT_CHARS).append(" 字，完整内容用 get_a2a_task 读取）");
        }
        return text.append("\n").append(READ_ONLY_NOTE).toString();
    }

    private Map<String, Object> toolView(Delegation delegation, boolean summary) {
        var peer = peers.peer(delegation.peerId());
        return fields("taskId", delegation.id(), "status", delegation.status(), "peer", peer == null ? null : peer.credentialRef(),
                "mode", delegation.mode(), "skill", delegation.skillId(), "remoteTaskId", delegation.remoteTaskId(),
                "remoteStatus", delegation.remoteStatus(), "errorText", delegation.errorText(),
                "result", summary ? A2aSupport.preview(delegation.result()) : delegation.result(),
                "createdAt", delegation.createdAt(), "updatedAt", delegation.updatedAt(), "finishedAt", delegation.finishedAt(),
                "reported", delegation.reportedAt() != null);
    }

    private DelegationView view(Delegation delegation, boolean summary) {
        var peer = peers.peer(delegation.peerId());
        var agent = agents.findAgent(delegation.agentId());
        return new DelegationView(delegation.id(), delegation.peerId(), peerName(peer), delegation.agentId(), agent == null ? null : agent.name(),
                delegation.messageId(), delegation.mode(), delegation.skillId(), delegation.remoteTaskId(), delegation.remoteStatus(),
                delegation.status(), delegation.errorText(), summary ? A2aSupport.preview(delegation.result()) : delegation.result(),
                delegation.failures(), delegation.nextCheckAt(), delegation.sourceRunId(), delegation.sourceConversationId(),
                delegation.createdAt(), delegation.updatedAt(), delegation.finishedAt(), delegation.reportedAt() != null);
    }

    /** 对端名称：登记的身份，没有身份时用别名。 */
    private static String peerName(PeerRegistry.Peer peer) {
        return peer == null ? null : peer.principal() == null || peer.principal().isBlank() ? peer.credentialRef() : peer.principal();
    }

    /** 解析工具参数：须是 JSON 对象，只接受该工具列出的参数。 */
    private JsonNode args(String tool, String arguments) {
        JsonNode node;
        try {
            node = cmd.json.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException(tool + " 的参数不是合法的 JSON");
        }
        check(node != null && node.isObject(), tool + " 的参数须是 JSON 对象");
        for (var entry : node.properties()) {
            String key = entry.getKey();
            check(PARAMS.get(tool).contains(key), tool + " 不接受参数 " + key
                    + (IDENTITY_KEY.matcher(key).find() ? "：员工与操作者由当前轮次确定" : ""));
        }
        return node;
    }

    private static String required(JsonNode args, String name) {
        String value = optional(args, name);
        check(value != null, name + " 不能为空");
        return value;
    }

    private static String optional(JsonNode args, String name) {
        var node = args.get(name);
        if (node == null || node.isNull()) return null;
        check(node.isTextual(), name + " 须是字符串");
        return node.asText().isBlank() ? null : node.asText().strip();
    }

    private static int limit(JsonNode args) {
        var node = args.get("limit");
        if (node == null || node.isNull()) return LIST_DEFAULT;
        int value;
        if (node.isIntegralNumber()) value = node.intValue();
        else if (node.isTextual() && node.asText().strip().matches("[0-9]{1,9}")) value = Integer.parseInt(node.asText().strip());
        else throw new IllegalArgumentException("limit 须是 1 至 " + LIST_MAX + " 的整数");
        return Math.max(1, Math.min(LIST_MAX, value));
    }
}
