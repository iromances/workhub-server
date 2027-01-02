package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolDeliveryMapper;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolDelivery;
import cn.aslight.workhub.model.ops.grading.PatrolEvent;
import cn.aslight.workhub.service.ops.PatrolNotifications;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Set;

/** 在调用方的事务中提交处置、事件和投递意图。本类不访问任何外部渠道。 */
@Service
public class PatrolJournal {
    private final PatrolAssessmentMapper store;
    private final PatrolDeliveryMapper deliveries;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher publisher;

    public record Enqueued(long eventId) {}

    public PatrolJournal(PatrolAssessmentMapper store, PatrolDeliveryMapper deliveries, ObjectMapper json) {
        this.store = store;
        this.deliveries = deliveries;
        this.json = json;
    }

    public record Entry(String key, String action, String actor, String requestId, String hash, String reason,
                        String runId, String findingKey, Long incidentId) {
        public static Entry system(String key, String action, String reason) {
            return new Entry(key, action, "system", null, null, reason, null, null, null);
        }
    }

    public PatrolAssessment read(PatrolAssessmentMapper.Row row) {
        if (row == null) throw PatrolException.missing();
        return read(row.stateJson());
    }
    public PatrolAssessment read(String value) {
        return json.readValue(value, PatrolAssessment.class);
    }
    public String snapshot(PatrolAssessment a) { return json.writeValueAsString(a); }

    public static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
    public static LocalDateTime utc(Instant at) { return LocalDateTime.ofInstant(at, ZoneOffset.UTC); }

    public void save(PatrolAssessment a, String previous, Entry entry, String notice) {
        long version = a.version++;
        // 在同一个处置锁和版本中登记一次，多个目标或多实例不能各自生成提醒。
        String kind = prepareNotice(a, notice, previous);
        PatrolDeadline.schedule(a, a.updatedAt);
        var state = snapshot(a);
        if (store.update(a, new PatrolAssessmentMapper.Times(a), state, version) != 1) {
            throw PatrolException.conflict("处置已被更新，请刷新重试");
        }
        var now = utc(a.updatedAt);
        var event = new PatrolEvent(null, entry.key(), a.id, a.version, entry.action(), entry.actor(),
                entry.requestId(), entry.hash(), limit(entry.reason(), 1000),
                a.grade == null ? "UNASSESSED" : a.grade.ruleVersion(),
                a.route == null ? "UNBOUND" : a.route.policyVersion(), entry.runId(), entry.findingKey(),
                entry.incidentId(), a.ticketId, a.currentSeverity, a.handlingStatus.name(), previous, state, now);
        store.append(event);
        if (version > 0 && (kind != null || !eligible(a))) deliveries.cancelPending(a.id, now);
        if (kind == null) return;
        var committed = store.event(entry.key());
        if (a.route.channels().contains("INBOX")) {
            for (String recipient : a.route.recipients()) intent(a, committed, "INBOX", recipient, kind);
        }
        if (a.route.channels().contains("WECOM")) intent(a, committed, "WECOM", "PATROL_ROBOT", kind);
        if (publisher != null) publisher.publishEvent(new Enqueued(committed.id()));
    }

    static boolean eligible(PatrolAssessment a) {
        return a.active() && !a.restricted() && a.alertAllowed && a.resolvedAt == null
                && a.handlingStatus != PatrolAssessment.Status.RECURRENCE
                && a.handlingStatus != PatrolAssessment.Status.UNVERIFIED
                && PatrolNotifications.confirmedP0(a.currentSeverity, a.verificationStatus);
    }

    static int interval(PatrolAssessment a) {
        return a.route.overdueReminderMinutes() == null
                ? PatrolNotifications.DEFAULT_MINUTES : a.route.overdueReminderMinutes();
    }

    private String prepareNotice(PatrolAssessment a, String notice, String previous) {
        if (a.p0NoticeVersion == null) {
            a.p0NoticeVersion = 0L;
            if (previous != null && "P0".equals(a.currentSeverity)) {
                var before = read(previous);
                if ("P0".equals(before.currentSeverity) && before.resolvedAt == null && before.active()) {
                    var sent = deliveries.previousP0(a.id);
                    if (sent != null) {
                        a.lastP0NoticeAt = sent.noticeAt().toInstant(ZoneOffset.UTC);
                        a.p0NoticeVersion = sent.version();
                    }
                }
            }
        }
        if (!a.active() || a.resolvedAt != null || !"P0".equals(a.currentSeverity)) {
            a.lastP0NoticeAt = null;
            a.p0NoticeVersion = 0L;
            return null;
        }
        if (!eligible(a) || a.route == null || notice == null
                || !(a.route.channels().contains("WECOM")
                || a.route.channels().contains("INBOX") && !a.route.recipients().isEmpty())) return null;
        if (Set.of("ALERT", "UPGRADE").contains(notice)) {
            if (a.lastP0NoticeAt != null) return null;
        } else if ("REMINDER".equals(notice) && a.lastP0NoticeAt != null
                && PatrolDeadline.overdueForNotice(a, a.updatedAt)) {
            a.reminderAt = PatrolNotifications.nextReminder(a.lastP0NoticeAt, interval(a));
            if (a.reminderAt.isAfter(a.updatedAt)) return null;
            if (a.p0NoticeVersion > 0) {
                if (deliveries.inFlight(a.id, a.p0NoticeVersion) > 0) {
                    a.reminderAt = PatrolNotifications.nextReminder(a.updatedAt, interval(a));
                    return null;
                }
                var sent = deliveries.lastSent(a.id, a.p0NoticeVersion);
                if (sent != null && sent.isAfter(utc(a.lastP0NoticeAt))) {
                    a.lastP0NoticeAt = sent.toInstant(ZoneOffset.UTC);
                    a.reminderAt = PatrolNotifications.nextReminder(a.lastP0NoticeAt, interval(a));
                    if (a.reminderAt.isAfter(a.updatedAt)) return null;
                }
            }
        } else {
            return null;
        }
        a.p0NoticeVersion = a.version;
        a.lastP0NoticeAt = a.updatedAt;
        // 首报时已经逾期的目标先记账，再安排下一次提醒。
        PatrolDeadline.recordOverdue(a, a.updatedAt);
        a.reminderAt = PatrolNotifications.nextReminder(a.updatedAt, interval(a));
        return notice;
    }

    private void intent(PatrolAssessment a, PatrolEvent event, String channel, String target, String kind) {
        var now = event.createdAt();
        deliveries.insert(new PatrolDelivery(null, event.id(), a.id, channel, target, kind, a.currentSeverity,
                "PENDING", 0, now, null, null, null, null, now, now));
    }

    public static String limit(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
