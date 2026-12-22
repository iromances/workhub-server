package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.collaboration.PatrolEvidence;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 重新解析原始来源。人工补证可以引用有权限的同签名新报告，不能借试算或其他处置的证据提交。 */
@Service
public class PatrolProof {
    private final PatrolAccess access;
    private final AgentMapper agents;
    private final AgentReportService reports;
    private final SignalIncidentMapper incidents;
    private final PatrolAssessmentMapper store;
    private final PatrolEvidence collaboration;
    private final PatrolGradingSettings settings;
    private final ObjectMapper json;

    public PatrolProof(PatrolAccess access, AgentMapper agents, AgentReportService reports, SignalIncidentMapper incidents,
                       PatrolAssessmentMapper store, PatrolEvidence collaboration, PatrolGradingSettings settings, ObjectMapper json) {
        this.access = access;
        this.agents = agents;
        this.reports = reports;
        this.incidents = incidents;
        this.store = store;
        this.collaboration = collaboration;
        this.settings = settings;
        this.json = json;
    }

    public PatrolGradingService.Input verify(PatrolAssessment a, PatrolAction command, PatrolAccess.Viewer viewer, Instant now) {
        Instant observed = command.time("observedAt");
        if (observed.isAfter(now) || observed.isBefore(a.detectedAt) || a.lastAnomalyAt != null && observed.isBefore(a.lastAnomalyAt)) {
            throw new IllegalArgumentException("请提供覆盖最近异常且不晚于当前时间的观测");
        }
        var risk = command.risk();
        risk.checkAt(now);
        List<String> refs = command.refs();
        if (risk.evidenceKeys().isEmpty() || !refs.containsAll(risk.evidenceKeys())) throw new IllegalArgumentException("风险事实须引用本次证据");
        if (a.restricted()) {
            String line = command.text("businessLineCode", 32);
            String env = command.text("environmentCode", 64);
            String signature = command.text("signature", 200);
            if (!viewer.allowed(line, env, true) || !settings.live(line, env)) throw new AccessDeniedException("无权绑定该处置范围");
            if (store.active(line, env, signature) != null) throw PatrolException.conflict("已有活动处置，请引用该处置补证");
            a.businessLineCode = line;
            a.environmentCode = env;
            a.signature = signature;
            a.restrictedKey = null;
        } else if (command.body().has("businessLineCode") || command.body().has("environmentCode") || command.body().has("signature")) {
            throw new IllegalArgumentException("已绑定的范围及签名不能通过补证变更");
        }
        if (risk.businessLineCode() != null && (!risk.businessLineCode().equals(a.businessLineCode)
                || !risk.environmentCode().equals(a.environmentCode))) throw new IllegalArgumentException("补证的范围不匹配");
        String run = command.optional("sourceRunId", 36);
        String key = command.optional("sourceFindingKey", 128);
        if (run != null || key != null) {
            if (run == null || key == null) throw new IllegalArgumentException("请同时指定报告轮次和发现编号");
            access.requireReport(viewer, run);
            a.runId = run;
            a.findingKey = key;
            a.ticketAllowed &= collaboration.permits(run, key, "TICKET");
            a.alertAllowed &= collaboration.permits(run, key, "ALERT");
            if (a.ticketId != null && !a.ticketAllowed || !a.ticketAllowed && !a.alertAllowed) {
                throw new AccessDeniedException("该报告来源未授权本项操作");
            }
        }
        validate(a, refs);
        Set<PatrolRisk.Fact> trusted = risk.forcedFacts().stream().map(PatrolRisk.ForcedFact::code).collect(Collectors.toSet());
        if (!trusted.isEmpty() && !viewer.role(a, OncallRole.DUTY_LEAD)) {
            throw new AccessDeniedException("强制事实须由当班负责人回查证据确认");
        }
        if (!a.trustedFacts.isEmpty() && !trusted.containsAll(a.trustedFacts) && !viewer.role(a, OncallRole.DUTY_LEAD)) {
            throw new AccessDeniedException("解除强制事实须由当班负责人确认");
        }
        a.lastObservedAt = observed;
        if (risk.normal() == null) a.lastAnomalyAt = observed;
        return new PatrolGradingService.Input(3, java.util.Objects.requireNonNullElse(a.suggestedSeverity, "UNASSESSED"),
                true, risk, refs, trusted, null);
    }

    public void validate(PatrolAssessment a, List<String> refs) {
        if (refs.isEmpty()) throw new IllegalArgumentException("请提供证据引用");
        if (a.incidentId != null && refs.equals(List.of("incident-" + a.incidentId))) {
            var incident = incidents.findById(a.incidentId);
            if (incident == null || !a.businessLineCode.equals(incident.getBusinessLineCode())
                    || !a.environmentCode.equals(incident.getEnvironmentCode()) || !a.signature.equals(incident.getFingerprint())) {
                throw PatrolException.conflict("信号引用已失效");
            }
            return;
        }
        if (a.runId == null || a.findingKey == null) throw new IllegalArgumentException("缺少可回查的证据来源");
        var run = agents.findRun(a.runId);
        var scope = new AgentScope(a.businessLineCode, a.environmentCode);
        if (run == null || !"COMPLETED".equals(run.status())
                || !json.readValue(run.specificationJson(), AgentRunSpec.class).scopes().contains(scope)) {
            throw PatrolException.conflict("报告轮次已失效或范围不匹配");
        }
        var report = reports.findings(a.runId);
        if (report == null || !"INSPECTION".equals(report.path("reportType").asText())
                || !PatrolReportIntake.references(report, a.findingKey).containsAll(refs)) {
            throw PatrolException.conflict("报告或对应证据已不可用");
        }
        for (var finding : report.path("findings")) {
            if (!a.findingKey.equals(finding.path("key").asText())) continue;
            var risk = finding.path("risk");
            if (!a.signature.equals(finding.path("signature").asText("").strip())
                    || !a.domain.equals(finding.path("domain").asText())
                    || risk.has("businessLineCode") && (!a.businessLineCode.equals(risk.path("businessLineCode").asText())
                    || !a.environmentCode.equals(risk.path("environmentCode").asText()))) break;
            for (var item : report.path("evidence")) {
                if (!refs.contains(item.path("key").asText(""))) continue;
                String env = item.path("environment").asText("");
                if (!env.isBlank() && !env.equalsIgnoreCase(a.environmentCode)) throw new IllegalArgumentException("证据的环境不匹配");
            }
            a.reportId = report.path("reportId").asText(a.runId);
            return;
        }
        throw new IllegalArgumentException("证据的签名或范围不匹配");
    }
}
