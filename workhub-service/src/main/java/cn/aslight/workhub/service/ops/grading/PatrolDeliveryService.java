package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolDeliveryMapper;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolDelivery;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.PatrolNotifications;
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
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 先以独立短事务认领，外部调用不持锁。超时或发送后失联的租约一律进入待人工核对。 */
@Service
public class PatrolDeliveryService {
    private static final Logger log = LoggerFactory.getLogger(PatrolDeliveryService.class);
    private static final int[] RETRY_MINUTES = {1, 5, 15};
    private final PatrolDeliveryMapper deliveries;
    private final PatrolAssessmentMapper store;
    private final PatrolEvaluation evaluation;
    private final NotificationService notifications;
    private final WecomRobotMessageSender wecom;
    private final PatrolGradingSettings settings;
    private final ClosedLoopSwitches switches;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private Clock clock = Clock.systemUTC();

    public PatrolDeliveryService(PatrolDeliveryMapper deliveries, PatrolAssessmentMapper store, NotificationService notifications,
                                 WecomRobotMessageSender wecom, PatrolGradingSettings settings, ClosedLoopSwitches switches,
                                 PatrolEvaluation evaluation, PlatformTransactionManager manager,
                                 ObjectMapper json) {
        this.evaluation = evaluation;
        this.deliveries = deliveries;
        this.store = store;
        this.notifications = notifications;
        this.wecom = wecom;
        this.settings = settings;
        this.switches = switches;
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
        } catch (RuntimeException ex) {
            log.warn("Patrol delivery interrupted. id={}, type={}", id, ex.getClass().getSimpleName());
        }
    }

    private Work claim(long id, LocalDateTime now) {
        if (deliveries.lockAssessment(id) == null) return null;
        var row = deliveries.lock(id);
        if (row == null || !Set.of("PENDING", "RETRY", "SENDING").contains(row.status())) return null;
        var current = json.readValue(store.find(row.assessmentId()).stateJson(), PatrolAssessment.class);
        if ("SENDING".equals(row.status())) {
            if (!row.leaseUntil().isAfter(now)) finish(new Work(row, current), Result.UNKNOWN, now);
            return null;
        }
        if (row.nextAttemptAt().isAfter(now)) return null;
        if (!current.restricted() && !settings.live(current.businessLineCode, current.environmentCode)) return null;
        boolean allowed = allowed(row, current, now);
        // 某一渠道上笔回执不明时，只静默该目标，不能留一条永久待发阻塞其他渠道。
        if (allowed && "REMINDER".equals(row.kind()) && deliveries.unsettled(row) != 0) allowed = false;
        String token = UUID.randomUUID().toString();
        if (deliveries.claim(id, now, token, now.plusMinutes(2)) != 1) return null;
        var work = new Work(deliveries.lock(id), current);
        if (allowed) return work;
        finish(work, Result.CANCELLED, now);
        return null;
    }

    /** 首次消费、重试与人工重发都重新检查当前状态和当前渠道，只能缩小原事件的接收范围。 */
    private boolean allowed(PatrolDelivery row, PatrolAssessment a, LocalDateTime now) {
        if (!"P0".equals(row.severity()) || !Set.of("ALERT", "UPGRADE", "REMINDER").contains(row.kind())
                || !PatrolJournal.eligible(a)) return false;
        var event = store.eventById(row.eventId());
        if (event == null) return false;
        if (a.p0NoticeVersion == null) {
            var prior = deliveries.previousP0(a.id);
            if (prior == null || prior.version() != event.version() || "REMINDER".equals(row.kind())
                    || !PatrolJournal.eligible(json.readValue(event.stateJson(), PatrolAssessment.class))) return false;
        } else if (!Objects.equals(a.p0NoticeVersion, event.version())) return false;
        evaluation.refresh(a);
        if (!a.route.channels().contains(row.channel())) return false;
        if ("INBOX".equals(row.channel()) && !a.route.recipients().contains(row.target())) return false;
        if ("REMINDER".equals(row.kind())) {
            var at = now.toInstant(ZoneOffset.UTC);
            if (!switches.ticketSla() || event.beforeJson() == null || !PatrolDeadline.overdueForNotice(a, at)) return false;
            var previous = json.readValue(event.beforeJson(), PatrolAssessment.class);
            if (previous.lastP0NoticeAt != null && at.isBefore(
                    PatrolNotifications.nextReminder(previous.lastP0NoticeAt, PatrolJournal.interval(a)))) return false;
        }
        return true;
    }

    private Result send(Work work) {
        var row = work.row;
        var a = work.state;
        String kind = switch (row.kind()) {
            case "REMINDER" -> "处置超时";
            case "UPGRADE" -> "风险升级";
            default -> "巡检处置";
        };
        String title = "[" + kind + "] P0 " + a.businessLineCode + "/" + a.environmentCode + " #" + a.id;
        String content = "处置 " + a.id + "，" + PatrolJournal.limit(a.title, 160)
                + (a.grade != null && a.grade.immediate() && a.startedAt == null ? "。立即行动，最晚启动 " + a.grade.latestStartAt() : "")
                + (a.owner == null ? "。待认领" : "。责任人 " + a.owner)
                + (a.verifyDueAt == null ? "" : "。请于 " + a.verifyDueAt + " 前核实")
                + (a.nextAction == null ? "" : "。下一步 " + PatrolJournal.limit(a.nextAction, 200));
        if ("INBOX".equals(row.channel())) {
            try {
                tx.executeWithoutResult(status -> notifications.createSystemNotification(row.target(), "PATROL_NOTICE",
                        title, content, a.businessLineCode, a.environmentCode, "PATROL_DELIVERY:" + row.id()));
                return Result.SENT;
            } catch (RuntimeException failure) {
                // 本地通知按 delivery ID 唯一，即使提交结果丢失，重试仍不会重复插入。
                return Result.FAILED;
            }
        }
        if (!"WECOM".equals(row.channel())) return Result.CANCELLED;
        try {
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
        deliveries.complete(row.id(), row.leaseToken(), retry ? "RETRY" : result.name(), receipt,
                next, result == Result.SENT ? now : null, now);
    }
}
