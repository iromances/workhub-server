package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolDeliveryMapper;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolDelivery;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.NotifyPolicyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.urgent;

/** 先以独立短事务认领，外部调用不持锁。超时或发送后失联的租约一律进入待人工核对。 */
@Service
public class PatrolDeliveryService {
    private static final Logger log = LoggerFactory.getLogger(PatrolDeliveryService.class);
    private static final int[] RETRY_MINUTES = {1, 5, 15};
    private final PatrolDeliveryMapper deliveries;
    private final PatrolAssessmentMapper store;
    private final PatrolAccess access;
    private final NotificationService notifications;
    private final WecomRobotMessageSender wecom;
    private final PatrolGradingSettings settings;
    private final ClosedLoopSwitches switches;
    private final NotifyPolicyService policies;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private Clock clock = Clock.systemUTC();

    public PatrolDeliveryService(PatrolDeliveryMapper deliveries, PatrolAssessmentMapper store, NotificationService notifications,
                                 WecomRobotMessageSender wecom, PatrolGradingSettings settings, ClosedLoopSwitches switches,
                                 NotifyPolicyService policies, PatrolAccess access, PlatformTransactionManager manager,
                                 ObjectMapper json) {
        this.access = access;
        this.deliveries = deliveries;
        this.store = store;
        this.notifications = notifications;
        this.wecom = wecom;
        this.settings = settings;
        this.switches = switches;
        this.policies = policies;
        this.tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
    }

    private record Work(PatrolDelivery row, PatrolAssessment state) {}
    private enum Result { SENT, FAILED, UNKNOWN, CANCELLED }

    private boolean enabled() {
        return settings.mode() == PatrolGradingSettings.Mode.LIVE && switches.notifyRouting();
    }

    @TransactionalEventListener
    public void afterCommit(PatrolJournal.Enqueued event) {
        if (!enabled()) return;
        try {
            var ready = tx.execute(status -> deliveries.forEvent(event.eventId()));
            if (ready != null) ready.forEach(this::dispatch);
        } catch (RuntimeException ex) {
            log.warn("Patrol delivery queued for compensation. event={}, type={}", event.eventId(), ex.getClass().getSimpleName());
        }
    }

    public void scan() {
        if (!enabled()) return;
        var now = LocalDateTime.now(clock);
        scanDue(now, true);
        scanDue(now, false);
    }

    private void scanDue(LocalDateTime now, boolean expired) {
        // 按主键推进。已暂停的业务线、结果待人工核对的任务均可留在原位，不能阻塞下一页。
        long cursor = 0L;
        while (true) {
            var page = expired ? deliveries.expired(now, cursor, 200) : deliveries.ready(now, cursor, 200);
            for (long id : page) dispatch(id);
            if (page.size() < 200) return;
            cursor = page.getLast();
        }
    }

    void dispatch(long id) {
        if (!enabled()) return;
        try {
            Work work = tx.execute(status -> claim(id, LocalDateTime.now(clock)));
            if (work == null) return;
            var result = send(work);
            var now = LocalDateTime.now(clock);
            tx.executeWithoutResult(status -> finish(work, result, now));
            if (urgent(work.row.severity()) && work.row.attemptCount() == 1
                    && (result == Result.UNKNOWN || result == Result.FAILED) && !"BACKUP".equals(work.row.kind())) {
                var backups = tx.execute(status -> deliveries.forEvent(work.row.eventId()));
                if (backups != null) backups.forEach(this::dispatch);
            }
        } catch (RuntimeException ex) {
            log.warn("Patrol delivery interrupted. id={}, type={}", id, ex.getClass().getSimpleName());
        }
    }

    private Work claim(long id, LocalDateTime now) {
        if (deliveries.lockAssessment(id) == null) return null;
        var row = deliveries.lock(id);
        if (row == null || !Set.of("PENDING", "RETRY", "SENDING").contains(row.status())) return null;
        var event = store.eventById(row.eventId());
        var state = json.readValue(event.stateJson(), PatrolAssessment.class);
        if ("SENDING".equals(row.status())) {
            if (!row.leaseUntil().isAfter(now)) finish(new Work(row, state), Result.UNKNOWN, now);
            return null;
        }
        boolean restricted = state.restricted() && "SCOPE_REVIEW".equals(row.kind()) && "INBOX".equals(row.channel());
        if (row.nextAttemptAt().isAfter(now) || !restricted && !settings.live(state.businessLineCode, state.environmentCode)) return null;
        if (List.of("ALERT", "WARNING").contains(row.kind()) && deliveries.unsettled(row) != 0) return null;
        String token = UUID.randomUUID().toString();
        if (deliveries.claim(id, now, token, now.plusMinutes(2)) != 1) return null;
        var work = new Work(deliveries.lock(id), state);
        if (restricted) {
            var current = json.readValue(store.find(row.assessmentId()).stateJson(), PatrolAssessment.class);
            if (current.active() && current.restricted() && current.alertAllowed && access.canReviewScope(row.target())) return work;
            finish(work, Result.CANCELLED, now);
            return null;
        }
        if (!state.alertAllowed || state.restricted() || state.route == null
                || List.of("WARNING", "ALERT").contains(row.kind()) && row.severity() != null
                && deliveries.recent(row.assessmentId(), row.channel(), row.target(), row.severity(),
                        now.minusHours(state.route.suppressHours())) > 0) {
            finish(work, Result.CANCELLED, now);
            return null;
        }
        return work;
    }

    private Result send(Work work) {
        var row = work.row;
        var a = work.state;
        String kind = switch (row.kind()) {
            case "WARNING" -> "待核实";
            case "RECOVERY" -> "已核实恢复";
            case "BACKUP" -> "紧急投递异常";
            case "REMINDER" -> "处置提醒";
            case "POSTMORTEM_DUE" -> "待补充复盘";
            case "EXPIRED" -> "措施失效";
            case "UPGRADE" -> "风险升级";
            case "RETURN" -> "复查退回";
            default -> "巡检处置";
        };
        String title = "[" + kind + "] " + (row.severity() == null ? "" : row.severity() + " ")
                + a.businessLineCode + "/" + a.environmentCode + " #" + a.id;
        String detail = "处置 " + a.id + "，" + PatrolJournal.limit(a.title, 160)
                + (a.grade != null && a.grade.immediate() && a.startedAt == null ? "。立即行动，最晚启动 " + a.grade.latestStartAt() : "")
                + (a.owner == null ? "。待认领" : "。责任人 " + a.owner)
                + (a.verifyDueAt == null ? "" : "。请于 " + a.verifyDueAt + " 前核实")
                + (a.nextAction == null ? "" : "。下一步 " + PatrolJournal.limit(a.nextAction, 200));
        String content = "POSTMORTEM_DUE".equals(row.kind())
                ? "处置 #" + a.id + " 已结案，请补充复盘记录和防复发措施。" : detail;
        if ("INBOX".equals(row.channel())) {
            boolean restricted = "SCOPE_REVIEW".equals(row.kind());
            try {
                tx.executeWithoutResult(status -> notifications.createSystemNotification(row.target(), "PATROL_NOTICE",
                        restricted ? "巡检归属待核对" : title,
                        restricted ? "请在巡检中心核对处置 #" + a.id + " 的业务线、环境和签名。" : content,
                        restricted ? null : a.businessLineCode, restricted ? null : a.environmentCode, "PATROL_DELIVERY:" + row.id()));
                return Result.SENT;
            } catch (RuntimeException failure) {
                // 本地通知按 delivery ID 唯一，即使提交结果丢失，重试仍不会重复插入。
                return Result.FAILED;
            }
        }
        if (!"WECOM".equals(row.channel()) || row.severity() == null || "P3".equals(row.severity())) return Result.CANCELLED;
        try {
            var policy = tx.execute(status -> policies.resolve(a.businessLineCode, a.environmentCode, row.severity()));
            if (policy == null || !NotifyPolicyService.channels(policy).contains("WECOM")) return Result.CANCELLED;
            var sent = wecom.send("## " + title + "\n" + content);
            return sent.sent() ? Result.SENT : sent.errcode() == -1 ? Result.UNKNOWN : Result.FAILED;
        } catch (IllegalArgumentException missingConfig) {
            return Result.FAILED;
        } catch (RuntimeException uncertain) {
            return Result.UNKNOWN;
        }
    }

    private void finish(Work work, Result result, LocalDateTime now) {
        var row = work.row;
        boolean retry = result == Result.FAILED && row.attemptCount() <= RETRY_MINUTES.length;
        var next = retry ? now.plusMinutes(RETRY_MINUTES[row.attemptCount() - 1]) : null;
        String receipt = switch (result) {
            case SENT -> "送达";
            case FAILED -> retry ? "明确失败，等待重试" : "重试耗尽，待人工处理";
            case UNKNOWN -> "发送结果未知，须人工核对";
            case CANCELLED -> "已静默或不再符合渠道授权";
        };
        if (deliveries.complete(row.id(), row.leaseToken(), retry ? "RETRY" : result.name(), receipt,
                next, result == Result.SENT ? now : null, now) != 1) return;
        if (!urgent(row.severity()) || row.attemptCount() != 1 || Set.of("BACKUP", "RECOVERY", "POSTMORTEM_DUE").contains(row.kind())
                || result != Result.UNKNOWN && result != Result.FAILED || !work.state.route.channels().contains("INBOX")) return;
        for (String name : work.state.route.backups()) {
            deliveries.backup(new PatrolDelivery(null, row.eventId(), row.assessmentId(), "INBOX", name, "BACKUP",
                    row.severity(), "PENDING", 0, now, null, null, null, null, now, now));
        }
    }
}
