package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.collaboration.PatrolEvidence;
import cn.aslight.workhub.service.ops.signal.SignalBinding;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static cn.aslight.workhub.service.ops.grading.PatrolGradingSettings.Mode;

/** 保留报告原建议。只使用执行快照中的完整授权对，信号还须通过本批事件绑定。 */
@Service
public class PatrolReportIntake {
    private final PatrolGradingSettings settings;
    private final PatrolAssessmentMapper store;
    private final PatrolDecisionService decisions;
    private final PatrolEvaluation evaluation;
    private final BusinessLineMapper lines;
    private final SignalBinding binding;
    private final AgentMapper agents;
    private final PatrolEvidence evidence;
    private final ObjectMapper json;

    public PatrolReportIntake(PatrolGradingSettings settings, PatrolAssessmentMapper store, PatrolDecisionService decisions,
                              PatrolEvaluation evaluation, BusinessLineMapper lines, SignalBinding binding, AgentMapper agents,
                              PatrolEvidence evidence, ObjectMapper json) {
        this.settings = settings;
        this.store = store;
        this.decisions = decisions;
        this.evaluation = evaluation;
        this.lines = lines;
        this.binding = binding;
        this.agents = agents;
        this.evidence = evidence;
        this.json = json;
    }

    public boolean live(String line, String env) { return settings.live(line, env); }

    public boolean managed(String line, String env) { return settings.managed(line, env); }

    public boolean usesV3(AgentRunEntity run) {
        return settings.mode() == Mode.LIVE && settings.useV3(json.readValue(run.specificationJson(), AgentRunSpec.class).scopes());
    }

    /** 只在新报告入库事务登记。历史抽样和读取绝不创建补偿任务。 */
    public void submitted(AgentRunEntity run, String type, LocalDateTime createdAt) {
        if (!"INSPECTION".equals(type) || settings.mode() != Mode.LIVE) return;
        var conversation = agents.findConversation(run.conversationId());
        if (conversation == null || AgentConversationEntity.TICKET_RECHECK.equals(conversation.source())) return;
        var scopes = json.readValue(run.specificationJson(), AgentRunSpec.class).scopes();
        if (scopes.stream().anyMatch(s -> settings.live(s.businessLineCode(), s.environmentCode()))) {
            store.enqueue(run.id(), createdAt);
        }
    }

    public boolean route(AgentRunEntity run, AgentConversationEntity conversation, JsonNode report,
                         List<AgentScope> authorized, LocalDateTime submitted, LocalDateTime now) {
        int schema = report.path("schemaVersion").asInt(2);
        if (settings.mode() == Mode.OFF) return schema == 3;
        var scopes = authorized.stream().distinct().toList();
        boolean selected = scopes.stream().anyMatch(s -> settings.mode(s.businessLineCode(), s.environmentCode()) != Mode.OFF);
        if (!selected) return schema == 3;
        // 同一批发现按同一版核对。下一批重新读库，不复用前一批的版本。
        var standard = evaluation.currentStandard();
        boolean shadow = settings.mode() == Mode.SHADOW;
        boolean paused = settings.mode() == Mode.PAUSED;
        boolean signal = AgentConversationEntity.SIGNAL.equals(conversation.source());
        var targets = signal ? binding.targets(run) : Map.<String, SignalBinding.Target>of();
        Instant at = now.toInstant(ZoneOffset.UTC);
        for (var finding : report.path("findings")) {
            String key = finding.path("key").asText("");
            String domain = finding.path("domain").asText("");
            if (!Set.of("SYSTEM_ALERT", "BUSINESS_MONITOR", "ACCOUNTING").contains(domain)) continue;
            var target = targets.get(key);
            var scope = signal ? target == null ? null : target.scope() : resolve(scopes, finding);
            if (scope != null && (!scopes.contains(scope) || !enabled(scope))) {
                if (!shadow) deny(run, key, now, "SCOPE");
                continue;
            }
            if (scope != null && settings.mode(scope.businessLineCode(), scope.environmentCode()) == Mode.OFF) continue;
            boolean ticket = evidence.permits(run.id(), key, "TICKET");
            boolean alert = evidence.permits(run.id(), key, "ALERT");
            if (!ticket || !alert) {
                if (!shadow) deny(run, key, now, !ticket ? "TICKET" : "ALERT");
                if (!ticket && !alert) continue;
            }
            var checked = check(report, finding, scope, target, now, json);
            if (checked == null) {
                if (!shadow) deny(run, key, now, "BINDING");
                continue;
            }
            scope = checked.scope();
            String signature = checked.signature();
            var decision = checked.decision();
            var input = checked.input();
            if (shadow) {
                // 影子判级不写受理、工单或投递表。v2 的业务处理继续走唯一的旧链路。
                var result = evaluation.grade(input, at, standard);
                org.slf4j.LoggerFactory.getLogger(PatrolReportIntake.class).info(
                        "Patrol shadow. run={}, key={}, proposed={}, computed={}, rule={}",
                        run.id(), PatrolJournal.digest(key), input.suggestedSeverity(), result.currentSeverity(), result.ruleVersion());
                continue;
            }
            if (paused) {
                decision = FindingDecision.pending("自动处置暂停，等待值班核实");
                input = new PatrolGradingService.Input(schema, input.suggestedSeverity(), false, null,
                        input.evidenceRefs(), Set.of(), decision.reason());
            }
            var detected = checked.detected(target, submitted, now);
            var latest = decision.lastObservation() == null ? submitted : decision.lastObservation();
            String reportId = report.path("reportId").asText(run.id());
            var source = new PatrolDecisionService.Finding("report:" + PatrolJournal.digest(reportId + "/" + key),
                    run, reportId, key, finding.path("title").asText("待核实巡检发现"), domain, scope, signature,
                    target == null ? null : target.incidentId(), detected.toInstant(ZoneOffset.UTC), latest.toInstant(ZoneOffset.UTC),
                    decision.outcome(), finding.path("verificationStatus").asText("UNVERIFIED"), input, ticket, alert);
            var result = decisions.accept(source, at, standard);
            if (result == null) {
                deny(run, key, now, "STALE_INCIDENT");
                continue;
            }
            if (!paused && ticket && result.ticketId != null && run.id().equals(result.runId)) evidence.receipt(run.id(), key, "TICKET", "LINKED", result.ticketId);
        }
        if (!shadow) store.finish(run.id());
        return !shadow || schema == 3;
    }

    record Checked(AgentScope scope, String signature, FindingDecision decision, PatrolGradingService.Input input) {
        LocalDateTime detected(SignalBinding.Target target, LocalDateTime submitted, LocalDateTime now) {
            var first = target != null && target.firstSeenAt() != null ? target.firstSeenAt() : decision.firstObservation();
            return first == null || first.isAfter(now) ? submitted : first;
        }
    }

    /** 试算和正式受理使用同一份证据、签名、归属与时间校验。跨范围风险返回空，由调用方拒绝。 */
    static Checked check(JsonNode report, JsonNode finding, AgentScope scope, SignalBinding.Target target,
                         LocalDateTime now, ObjectMapper json) {
        int schema = report.path("schemaVersion").asInt(2);
        var at = now.toInstant(ZoneOffset.UTC);
        String key = finding.path("key").asText("");
        String signature = finding.path("signature").asText("").strip();
        if (signature.length() > 200) signature = "";
        var decision = target != null ? target.classify(report, finding, now)
                : FindingDecision.classify(report, finding, scope, signature, null, now);
        if (target != null && !target.signature().equals(signature)) {
            scope = null;
            decision = FindingDecision.pending("报告与本批监测目标不一致");
        }
        if (scope == null || signature.isBlank()) {
            decision = FindingDecision.pending("范围或签名缺失，等待负责人核对");
        }
        List<String> refs = references(report, key);
        PatrolRisk risk = null;
        try {
            if (finding.has("risk")) {
                risk = json.treeToValue(finding.get("risk"), PatrolRisk.class);
                if (risk != null && scope != null && risk.businessLineCode() != null
                        && (!scope.businessLineCode().equalsIgnoreCase(risk.businessLineCode())
                        || !scope.environmentCode().equalsIgnoreCase(risk.environmentCode()))) {
                    return null;
                }
                if (risk != null) {
                    risk.checkAt(at);
                    if (schema != 3 || !refs.containsAll(risk.evidenceKeys())) {
                        decision = FindingDecision.pending("本项风险证据不完整，请重新核实");
                        risk = null;
                    }
                }
            }
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException ex) {
            decision = FindingDecision.pending("风险事实或观察时间须重新核对");
            risk = null;
        }
        String suggested = finding.path("severity").asText("UNASSESSED");
        boolean verified = decision.outcome() != FindingDecision.Outcome.UNVERIFIED;
        var input = new PatrolGradingService.Input(schema, suggested, verified, risk, refs, Set.of(), decision.reason());
        return new Checked(scope, signature, decision, input);
    }

    private void deny(AgentRunEntity run, String key, LocalDateTime now, String reason) {
        agents.insertAudit(UUID.randomUUID().toString(), "RUN", run.id(), "PATROL_ACTION_DENIED", "agent-runtime",
                json.writeValueAsString(Map.of("key", key, "denied", reason)), now);
    }

    static List<String> references(JsonNode report, String key) {
        var refs = new ArrayList<String>();
        for (var proof : report.path("evidence")) {
            if (key.equals(proof.path("targetKey").asText("")) && "FINDING".equals(proof.path("targetType").asText())
                    && !proof.path("source").asText("").isBlank() && !proof.path("result").asText("").isBlank()) {
                String ref = proof.path("key").asText("");
                if (!ref.isBlank()) refs.add(ref);
            }
        }
        return List.copyOf(refs);
    }

    static AgentScope resolve(List<AgentScope> scopes, JsonNode finding) {
        var risk = finding.path("risk");
        if (!risk.has("businessLineCode") || !risk.has("environmentCode")) return scopes.size() == 1 ? scopes.getFirst() : null;
        String line = risk.path("businessLineCode").asText();
        String env = risk.path("environmentCode").asText();
        return scopes.stream().filter(s -> line.equalsIgnoreCase(s.businessLineCode())
                && env.equalsIgnoreCase(s.environmentCode())).findFirst().orElse(new AgentScope(line, env));
    }

    private boolean enabled(AgentScope scope) {
        var line = lines.findByCode(scope.businessLineCode());
        return line != null && Boolean.TRUE.equals(line.getEnabled()) && line.getSupportedEnvironments() != null
                && Arrays.stream(line.getSupportedEnvironments().split(",")).map(String::strip)
                .anyMatch(s -> s.equalsIgnoreCase(scope.environmentCode()));
    }
}
