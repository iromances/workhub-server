package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 主事务因越权回滚时，拒绝记录仍须保留。 */
@Service
public class PatrolSecurityAudit {
    private final SystemAuditService audit;

    public PatrolSecurityAudit(SystemAuditService audit) {
        this.audit = audit;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void denied(String actor, String action, Long id, String permission) {
        audit.operation(actor, permission, "PATROL_DENIED", "PATROL_ASSESSMENT", String.valueOf(id),
                null, null, "FAILED", PatrolJournal.limit(action, 100), null);
    }
}
