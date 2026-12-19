package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * REQ-8537152e 值班表与通报策略的修改审计：与信号配置、应检清单一样，每次新增、修改、删除都记下修改人、时间、旧值与新值。
 * 这两张表决定通报发给谁、工单按什么时限升级，改错了会影响通报，所以要留痕。审计写不进去时本次修改一并失败。
 */
@Service
public class PatrolConfigAudit {
    private final SystemAuditService audit;
    private final ObjectMapper json;

    public PatrolConfigAudit(SystemAuditService audit, ObjectMapper json) {
        this.audit = audit;
        this.json = json;
    }

    /** 修改前先取一份快照，实体随后还会被改写。 */
    public String snapshot(Object entity) {
        return entity == null ? null : serialize(entity);
    }

    public void record(String operator, String action, String targetType, Object targetId, String before, String after) {
        audit.operation(operator, "ops:system-alert:manage", action, targetType, String.valueOf(targetId),
                before, after, "SUCCESS", null, null);
    }

    private String serialize(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("配置审计序列化失败", ex);
        }
    }
}
