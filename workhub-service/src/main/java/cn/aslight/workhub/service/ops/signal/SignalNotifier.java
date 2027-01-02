package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.system.SystemAuditService;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

/** 信号归并与分发只记审计，确认 P0 后由巡检处置统一通知。 */
@Service
public class SignalNotifier {
    private static final Logger log = LoggerFactory.getLogger(SignalNotifier.class);
    /** 后台任务写审计时用的权限码，取系统预警的查看权限，便于在操作审计里按它筛出这条链路的留痕。 */
    static final String AUDIT_PERMISSION = "ops:system-alert:view";

    private final SystemAuditService audit;
    private final ObjectMapper json;

    public SignalNotifier(SystemAuditService audit, ObjectMapper json) {
        this.audit = audit;
        this.json = json;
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
