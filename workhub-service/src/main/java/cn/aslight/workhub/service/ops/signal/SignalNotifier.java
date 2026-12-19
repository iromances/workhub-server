package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.PatrolAlertRouting;
import cn.aslight.workhub.service.system.SystemAuditService;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * REQ-8537152e 归并与分发链路里平台自己发的通报和审计：硬信号直通、兜底通报、巡检积压、状态恢复、
 * 基数超限提示，以及事件、批次、通报结果的留痕。通报经 {@link PatrolAlertRouting#notice} 按值班表与策略路由。
 */
@Service
public class SignalNotifier {
    private static final Logger log = LoggerFactory.getLogger(SignalNotifier.class);
    static final String NOTIFICATION_TYPE = "PATROL_NOTICE";
    /** 后台任务写审计时用的权限码，取系统预警的查看权限，便于在操作审计里按它筛出这条链路的留痕。 */
    static final String AUDIT_PERMISSION = "ops:system-alert:view";

    private final PatrolAlertRouting routing;
    private final NotificationService notifications;
    private final ClosedLoopSwitches switches;
    private final SystemAuditService audit;
    private final ObjectMapper json;

    public SignalNotifier(PatrolAlertRouting routing, NotificationService notifications, ClosedLoopSwitches switches,
                          SystemAuditService audit, ObjectMapper json) {
        this.routing = routing;
        this.notifications = notifications;
        this.switches = switches;
        this.audit = audit;
        this.json = json;
    }

    /** 发给值班人的平台通报；发送失败由发送器吞掉并只记结果，这里不抛出。 */
    public PatrolAlertRouting.Result notice(String title, String content, String businessLineCode, String environmentCode,
                                            String severity, String dedupeKey) {
        try {
            return routing.notice(title, content, businessLineCode, environmentCode, severity, dedupeKey);
        } catch (RuntimeException ex) {
            log.warn("Signal notice failed. line={}, env={}, reason={}", businessLineCode, environmentCode, ex.getMessage());
            return new PatrolAlertRouting.Result(false, 0, "FAILED", null);
        }
    }

    /** 只发站内信给平台负责人（归并基数超限这类需要人调规则的提示）。 */
    public boolean platformOwner(String title, String content, String dedupeKey) {
        try {
            notifications.createSystemNotification(switches.platformOwner(), NOTIFICATION_TYPE, title, content, null, null, dedupeKey);
            return true;
        } catch (RuntimeException ex) {
            log.warn("Signal platform-owner notice failed. reason={}", ex.getMessage());
            return false;
        }
    }

    /** 系统侧留痕：操作人为常量 system，before 留空，after 放本次的事实。 */
    public void audit(String action, String targetType, String targetId, Object payload) {
        try {
            audit.operation(SignalSupport.SYSTEM_ACTOR, AUDIT_PERMISSION, action, targetType, targetId, null,
                    json.writeValueAsString(payload == null ? Map.of() : payload), "SUCCESS", null, null);
        } catch (RuntimeException ex) {
            log.warn("Signal audit write failed. action={}, type={}, reason={}", action, targetType, ex.getMessage());
        }
    }

    /** 系统侧的失败留痕。 */
    public void auditFailure(String action, String targetType, String targetId, String reason) {
        try {
            audit.operation(SignalSupport.SYSTEM_ACTOR, AUDIT_PERMISSION, action, targetType, targetId, null, null, "FAILURE",
                    SignalSupport.abbreviate(reason, 1000), null);
        } catch (RuntimeException ex) {
            log.warn("Signal failure audit write failed. action={}, reason={}", action, ex.getMessage());
        }
    }
}
