package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolEvent;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.ops.signal.SignalBinding;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 已提交的处置是信号核实、主管例外回报与报告旁注的共同依据。未匹配时保持待核实。 */
@Service
public class PatrolReportDecisions {
    private final PatrolAssessmentMapper store;
    private final PatrolJournal journal;
    private final PatrolGradingSettings settings;
    private final PatrolAccess access;

    public PatrolReportDecisions(PatrolAssessmentMapper store, PatrolJournal journal,
                                 PatrolGradingSettings settings, PatrolAccess access) {
        this.store = store;
        this.journal = journal;
        this.settings = settings;
        this.access = access;
    }

    public boolean managed(String line, String env) {
        return settings.managed(line, env);
    }

    public record Committed(PatrolEvent event, PatrolAssessment state) {
        public boolean matches(AgentScope scope, String signature) {
            return !state.restricted() && Objects.equals(state.businessLineCode, scope.businessLineCode())
                    && Objects.equals(state.environmentCode, scope.environmentCode()) && state.signature.equals(signature);
        }

        public boolean urgent(AgentScope scope, JsonNode finding) {
            return "REPORT".equals(event.action()) && state.alertAllowed && "P0".equals(state.currentSeverity)
                    && "VERIFIED".equals(state.verificationStatus) && !state.needsVerification
                    && matches(scope, finding.path("signature").asText("").strip());
        }

        public FindingDecision confirm(SignalBinding.Target target, FindingDecision raw) {
            boolean covered = matches(target.scope(), target.signature()) && target.key().equals(event.findingKey())
                    && Objects.equals(target.incidentId(), event.incidentId()) && !state.needsVerification
                    && "VERIFIED".equals(state.verificationStatus);
            boolean accepted = switch (raw.outcome()) {
                case OPEN -> "REPORT".equals(event.action()) && (state.currentSeverity != null
                        || state.handlingStatus == PatrolAssessment.Status.OBSERVED);
                case RESOLVED -> "RESTORE_SIGNAL".equals(event.action()) && state.resolvedAt != null;
                case UNVERIFIED -> false;
            };
            return covered && accepted ? raw : FindingDecision.pending("处置仍需补证或报告未覆盖当前事件");
        }
    }

    public Map<String, Committed> read(String runId) {
        if (runId == null) return Map.of();
        Map<String, Committed> result = new LinkedHashMap<>();
        for (var event : store.forReport(runId)) {
            result.put(event.findingKey(), new Committed(event, journal.read(event.stateJson())));
        }
        return result;
    }

    public record Note(String findingKey, long assessmentId, long version, String currentSeverity, String alertSeverity,
                       String handlingStatus, String action, Instant assessedAt, String reason, String ruleVersion,
                       List<String> matchedRules) {}

    /** 调用方已经验证员工和报告权限。仅展示当次受理时本人可见的处置决定，不改写正式报告。 */
    public List<Note> notes(String runId, String actor) {
        var records = read(runId);
        if (records.isEmpty()) return List.of();
        var viewer = access.viewer(actor);
        return records.values().stream().filter(c -> viewer.visible(c.state())).map(c -> {
            var e = c.event();
            var a = c.state();
            return new Note(e.findingKey(), e.assessmentId(), e.version(), a.currentSeverity, a.alertSeverity,
                    e.handlingStatus(), e.action(), e.createdAt().toInstant(ZoneOffset.UTC), e.reason(), e.ruleVersion(),
                    a.grade == null ? List.of() : a.grade.matchedRules().stream().map(hit -> hit.rule()).toList());
        }).toList();
    }
}
