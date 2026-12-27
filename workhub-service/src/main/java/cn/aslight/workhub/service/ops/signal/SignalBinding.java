package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.signal.SignalBatchMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchItemEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.service.agent.FindingDecision;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** 核实任务绑定的目标由平台生成。报告里的序号和签名只用于核对，不用于选择其他事件。 */
@Service
public class SignalBinding {
    private final SignalBatchMapper batches;
    private final SignalIncidentMapper incidents;

    public SignalBinding(SignalBatchMapper batches, SignalIncidentMapper incidents) {
        this.batches = batches;
        this.incidents = incidents;
    }

    public record Target(AgentScope scope, long incidentId, String key, String signature, LocalDateTime firstSeenAt,
                         LocalDateTime lastSeenAt, Long relatedTicketId) {
        public FindingDecision classify(JsonNode report, JsonNode finding, LocalDateTime now) {
            if (finding == null || !key.equals(finding.path("key").asText())) {
                return FindingDecision.pending("报告没有覆盖这个事件");
            }
            return FindingDecision.classify(report, finding, scope, signature, lastSeenAt, now);
        }
    }

    public Map<String, Target> targets(AgentRunEntity run) {
        var batch = batches.findByRunId(run.id());
        if (batch == null || !run.agentId().equals(batch.getAgentId())
                || !run.conversationId().equals(batch.getConversationId())) return Map.of();
        var byId = new HashMap<Long, SignalIncidentEntity>();
        for (var incident : incidents.listByBatch(batch.getId())) byId.put(incident.getId(), incident);
        var targets = new HashMap<String, Target>();
        for (var item : batches.listItems(batch.getId())) {
            Target target = bind(batch, item, byId.get(item.getIncidentId()));
            if (target != null) targets.put(target.key(), target);
        }
        return targets;
    }

    /** 普通巡检受理报告时锁住目标，避免与自动恢复交错建出孤立工单。 */
    public boolean lockActive(Target target) {
        var row = incidents.lockById(target.incidentId());
        return row != null && SignalSupport.ACTIVE.equals(row.getStatus()) && Objects.equals(row.getActiveKey(), 0L)
                && Objects.equals(row.getLastSeenAt(), target.lastSeenAt()) && Objects.equals(row.getFingerprint(), target.signature())
                && Objects.equals(row.getBusinessLineCode(), target.scope().businessLineCode())
                && Objects.equals(row.getEnvironmentCode(), target.scope().environmentCode());
    }

    public void linkTicket(Target target, Long ticketId, LocalDateTime now) {
        incidents.updateTicket(target.incidentId(), ticketId, now);
    }

    static Target bind(SignalBatchEntity batch, SignalBatchItemEntity item, SignalIncidentEntity incident) {
        if (incident == null || !SignalSupport.ACTIVE.equals(incident.getStatus()) || !Objects.equals(item.getBatchId(), batch.getId())
                || !Objects.equals(item.getIncidentId(), incident.getId())
                || !Objects.equals(incident.getLastBatchId(), batch.getId())
                || !Objects.equals(incident.getActiveKey(), 0L)
                || !Objects.equals(batch.getBusinessLineCode(), incident.getBusinessLineCode())
                || !Objects.equals(batch.getEnvironmentCode(), incident.getEnvironmentCode())) return null;
        return new Target(new AgentScope(batch.getBusinessLineCode(), batch.getEnvironmentCode()), incident.getId(),
                "e" + item.getPosition(), incident.getFingerprint(), incident.getFirstSeenAt(), incident.getLastSeenAt(),
                incident.getRelatedTicketId());
    }
}
