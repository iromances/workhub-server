package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolDeliveryMapper;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolDelivery;
import cn.aslight.workhub.model.ops.grading.PatrolEvent;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.urgent;

/** 在调用方的事务中提交处置、事件和投递意图。本类不访问任何外部渠道。 */
@Service
public class PatrolJournal {
    private final PatrolAssessmentMapper store;
    private final PatrolDeliveryMapper deliveries;
    private final ObjectMapper json;
    private final ClosedLoopSwitches switches;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher publisher;

    public record Enqueued(long eventId) {}

    public PatrolJournal(PatrolAssessmentMapper store, PatrolDeliveryMapper deliveries, ObjectMapper json, ClosedLoopSwitches switches) {
        this.switches = switches;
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
        PatrolDeadline.schedule(a, a.updatedAt);
        var state = snapshot(a);
        if (store.update(a, new PatrolAssessmentMapper.Times(a), state, version) != 1) {
            throw PatrolException.conflict("处置已被更新，请刷新重试");
        }
        var now = utc(a.updatedAt);
        var event = new PatrolEvent(null, entry.key(), a.id, a.version, entry.action(), entry.actor(),
                entry.requestId(), entry.hash(), limit(entry.reason(), 1000), PatrolGradingService.VERSION,
                a.route == null ? "UNBOUND" : a.route.policyVersion(), entry.runId(), entry.findingKey(),
                entry.incidentId(), a.ticketId, a.currentSeverity, a.handlingStatus.name(), previous, state, now);
        store.append(event);
        // 连续恢复或随后结案不能取消已经生成、尚未送达的恢复通知。再次出现异常则作废旧恢复。
        boolean recovery = "RECOVERY".equals(notice) || "RESTORE_SIGNAL".equals(entry.action());
        if (!a.active() && !"POSTMORTEM_DUE".equals(notice) || "UPGRADE".equals(notice) || recovery) {
            deliveries.cancelPending(a.id, now, recovery || a.handlingStatus == PatrolAssessment.Status.CLOSED);
        } else if (a.resolvedAt == null && ("SIGNAL".equals(entry.action()) || "REPORT".equals(entry.action())
                || "REOPEN".equals(entry.action()) || "RESTORE_ROUND".equals(entry.action()))) {
            deliveries.cancelRecovery(a.id, now);
        }
        if (notice == null || !a.alertAllowed) return;
        boolean restricted = a.restricted() && "SCOPE_REVIEW".equals(notice);
        if (!restricted && (a.route == null || a.restricted())) return;
        var committed = store.event(entry.key());
        if (publisher != null) publisher.publishEvent(new Enqueued(committed.id()));
        if (restricted) {
            // 歧义项不经过任一业务线策略，不携带预警等级。发送前再次检查平台核对权限。
            String owner = switches.platformOwner();
            if (owner != null && !owner.isBlank()) {
                deliveries.insert(new PatrolDelivery(null, committed.id(), a.id, "INBOX", owner, notice, null,
                        "PENDING", 0, now, null, null, null, null, now, now));
            }
            return;
        }
        if ("POSTMORTEM_DUE".equals(notice)) {
            if (!a.route.channels().contains("INBOX")) return;
            if (a.owner != null) intent(a, committed, "INBOX", a.owner, notice);
            else for (String target : a.route.recipients()) intent(a, committed, "INBOX", target, notice);
            return;
        }
        if ("RECOVERY".equals(notice)) {
            for (var recipient : deliveries.notified(a.id)) {
                if (a.route.channels().contains(recipient.channel())) {
                    // 待核实预警解除时 currentSeverity 可能为空，仍按原已送达的级别核对渠道。
                    deliveries.insert(new PatrolDelivery(null, committed.id(), a.id, recipient.channel(), recipient.target(),
                            notice, recipient.severity(), "PENDING", 0, now, null, null, null, null, now, now));
                }
            }
            return;
        }
        var inbox = new LinkedHashSet<>(a.route.recipients());
        if (List.of("REMINDER", "EXPIRED", "BACKUP").contains(notice)) inbox.addAll(a.route.backups());
        if (a.owner != null && (urgent(a.priority()) || "REMINDER".equals(notice))) inbox.add(a.owner);
        if (a.route.channels().contains("INBOX")) {
            for (String recipient : inbox) intent(a, committed, "INBOX", recipient, notice);
        }
        if (a.route.channels().contains("WECOM") && !"BACKUP".equals(notice)) {
            intent(a, committed, "WECOM", "PATROL_ROBOT", notice);
        }
    }

    private void intent(PatrolAssessment a, PatrolEvent event, String channel, String target, String kind) {
        var now = event.createdAt();
        if (("ALERT".equals(kind) || "WARNING".equals(kind)) && a.priority() != null
                && deliveries.recent(a.id, channel, target, a.priority(), now.minusHours(a.route.suppressHours())) > 0) return;
        deliveries.insert(new PatrolDelivery(null, event.id(), a.id, channel, target, kind, a.priority(),
                "PENDING", 0, now, null, null, null, null, now, now));
    }

    public static String limit(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
