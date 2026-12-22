package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 与巡检工单同事务写入轮次事件的路由依据。通报方只能消费已提交的决定，不能另选范围或级别。 */
public record PatrolReportAction(String key, AgentScope scope, String signature, FindingDecision.Outcome outcome,
                                 String severity, Long ticketId, Long incidentId, LocalDateTime observedAt) {
    public static final String EVENT_KEY = "report:tickets-ingested";

    /** 历史事件没有 actions 时不回放旧报告。 */
    public static List<PatrolReportAction> read(AgentEventEntity event, ObjectMapper json) {
        if (event == null || event.payloadJson() == null) return List.of();
        var actions = new ArrayList<PatrolReportAction>();
        for (var node : json.readTree(event.payloadJson()).path("actions")) {
            actions.add(json.treeToValue(node, PatrolReportAction.class));
        }
        return actions;
    }

    public boolean matches(JsonNode finding) {
        return finding != null && key.equals(finding.path("key").asText()) && outcome == FindingDecision.outcomeOf(finding)
                && signature.equals(finding.path("signature").asText("").strip())
                && severity.equals(finding.path("severity").asText());
    }
}
