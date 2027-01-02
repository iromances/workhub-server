package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.model.project.BusinessLineLabels;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketLogEntity;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentDeliveryVerificationService;
import cn.aslight.workhub.service.agent.AgentJenkinsClient;
import cn.aslight.workhub.service.agent.AgentJenkinsPolicy;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayRequest;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.intake.IntakeAiDevelopmentService;
import cn.aslight.workhub.service.intake.ZentaoClient;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 迭代工单四阶段可选自动化编排（REQ-2c66af44）：
 * 所有自动开关默认关闭（手工）；仅当用户在对应环节勾选开启或手动点击触发时，复用平台数字员工、AI 审核、禅道与 Jenkins 能力。
 */
@Service
public class IterationTicketAutomationService {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.TicketBaselineGuard baselineGuard;
    private static final Logger log = LoggerFactory.getLogger(IterationTicketAutomationService.class);
    private static final DateTimeFormatter COMPACT_DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String SUBMIT_TEST_REVIEW_USE_CASE = "intake.submit-test.review";
    private static final String REVIEW_OUTPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "conclusion": { "type": "string", "enum": ["PASS", "PASS_WITH_NOTES", "FAIL"] },
                "summary": { "type": ["string", "null"] },
                "findings": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "properties": {
                      "title": { "type": "string" },
                      "severity": { "type": "string", "enum": ["HIGH", "MEDIUM", "LOW"] },
                      "description": { "type": ["string", "null"] },
                      "evidence": { "type": ["string", "null"] }
                    },
                    "required": ["title", "severity"],
                    "additionalProperties": false
                  }
                }
              },
              "required": ["conclusion", "findings"],
              "additionalProperties": false
            }
            """;

    private final IterationTicketMapper tickets;
    private final IterationTicketLogMapper logs;
    private final AgentMapper agentMapper;
    private final AgentWorkbenchService agentWorkbench;
    private final AgentConversationService conversations;
    private final AgentDeliveryVerificationService deliveries;
    private final BusinessLineMapper businessLines;
    private final SysConfigService configs;
    private final ZentaoClient zentao;
    private final AgentJenkinsPolicy jenkinsPolicy;
    private final AgentJenkinsClient jenkinsClient;
    private final AiGatewayClient aiGateway;
    private final NotificationService notifications;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public IterationTicketAutomationService(IterationTicketMapper tickets,
                                            IterationTicketLogMapper logs,
                                            AgentMapper agentMapper,
                                            AgentWorkbenchService agentWorkbench,
                                            AgentConversationService conversations,
                                            AgentDeliveryVerificationService deliveries,
                                            BusinessLineMapper businessLines,
                                            SysConfigService configs,
                                            ZentaoClient zentao,
                                            AgentJenkinsPolicy jenkinsPolicy,
                                            AgentJenkinsClient jenkinsClient,
                                            AiGatewayClient aiGateway,
                                            NotificationService notifications,
                                            ObjectMapper json) {
        this(tickets, logs, agentMapper, agentWorkbench, conversations, deliveries, businessLines, configs,
                zentao, jenkinsPolicy, jenkinsClient, aiGateway, notifications, json, Clock.systemUTC());
    }

    IterationTicketAutomationService(IterationTicketMapper tickets,
                                     IterationTicketLogMapper logs,
                                     AgentMapper agentMapper,
                                     AgentWorkbenchService agentWorkbench,
                                     AgentConversationService conversations,
                                     AgentDeliveryVerificationService deliveries,
                                     BusinessLineMapper businessLines,
                                     SysConfigService configs,
                                     ZentaoClient zentao,
                                     AgentJenkinsPolicy jenkinsPolicy,
                                     AgentJenkinsClient jenkinsClient,
                                     AiGatewayClient aiGateway,
                                     NotificationService notifications,
                                     ObjectMapper json,
                                     Clock clock) {
        this.tickets = tickets;
        this.logs = logs;
        this.agentMapper = agentMapper;
        this.agentWorkbench = agentWorkbench;
        this.conversations = conversations;
        this.deliveries = deliveries;
        this.businessLines = businessLines;
        this.configs = configs;
        this.zentao = zentao;
        this.jenkinsPolicy = jenkinsPolicy;
        this.jenkinsClient = jenkinsClient;
        this.aiGateway = aiGateway;
        this.notifications = notifications;
        this.json = json;
        this.clock = clock;
    }

    /** 阶段 ①：启动数字员工自动开发会话（TICKET_DEV）。 */
    public LaunchOutcome startAiDevelopment(IterationTicketEntity ticket, String requestedAgentId,
                                            String extraInstruction, String operator) {
        String agentId = resolveAgentId(requestedAgentId, ticket.getDevAgentId(), ticket.getSourceAgentId(), true);
        String env = resolveDevEnvironment(ticket);
        agentWorkbench.requireAssignable(agentId, List.of(new AgentScope(ticket.getBusinessLineCode(), env)), operator);
        String branch = firstNonBlank(ticket.getBranchName(),
                "fix/tk-" + ticket.getId() + "-" + LocalDate.now(clock).format(COMPACT_DATE));
        ticket.setBranchName(branch);
        String prompt = buildDevPrompt(ticket, branch, extraInstruction);
        var turn = conversations.startSystemTurn(agentId, AgentConversationEntity.TICKET_DEV,
                String.valueOf(ticket.getId()), "工单开发 " + ticket.getTicketNo() + " · " + abbreviate(ticket.getTitle(), 80),
                prompt, operator);
        return new LaunchOutcome(agentId, turn.conversationId(), branch);
    }

    /** 阶段 ③：启动数字员工只读验收核查会话（TICKET_ACCEPT）。 */
    public LaunchOutcome startAiAcceptanceCheck(IterationTicketEntity ticket, String requestedAgentId,
                                                String extraInstruction, String operator) {
        String agentId = resolveAgentId(requestedAgentId, ticket.getAcceptanceAgentId(), ticket.getSourceAgentId(), false);
        String env = firstNonBlank(ticket.getTestEnvCode(), ticket.getEnvironmentCode(), "TEST");
        agentWorkbench.requireAssignable(agentId, List.of(new AgentScope(ticket.getBusinessLineCode(), env)), operator);
        String prompt = buildAcceptancePrompt(ticket, env, extraInstruction);
        var turn = conversations.startSystemTurn(agentId, AgentConversationEntity.TICKET_ACCEPT,
                String.valueOf(ticket.getId()), "工单验收核查 " + ticket.getTicketNo() + " · " + abbreviate(ticket.getTitle(), 70),
                prompt, operator);
        return new LaunchOutcome(agentId, turn.conversationId(), ticket.getBranchName());
    }

    /** 阶段 ④：启动数字员工上线后生产复查会话（TICKET_VERIFY）。 */
    public LaunchOutcome startPostReleaseCheck(IterationTicketEntity ticket, String requestedAgentId,
                                               String extraInstruction, String operator) {
        String agentId = resolveAgentId(requestedAgentId, ticket.getReleaseCheckAgentId(), ticket.getSourceAgentId(), false);
        String env = firstNonBlank(ticket.getEnvironmentCode(), "PROD");
        agentWorkbench.requireAssignable(agentId, List.of(new AgentScope(ticket.getBusinessLineCode(), env)), operator);
        String prompt = buildPostReleasePrompt(ticket, env, extraInstruction);
        var turn = conversations.startSystemTurn(agentId, AgentConversationEntity.TICKET_VERIFY,
                String.valueOf(ticket.getId()), "上线复查 " + ticket.getTicketNo() + " · " + abbreviate(ticket.getTitle(), 70),
                prompt, operator);
        return new LaunchOutcome(agentId, turn.conversationId(), ticket.getBranchName());
    }

    /** 工单业务线写给人看的文字：名称（编码），主数据里查不到时是编码。 */
    private String businessLineLabel(String businessLineCode) {
        BusinessLineEntity line = businessLineCode == null ? null : businessLines.findByCode(businessLineCode);
        return BusinessLineLabels.format(businessLineCode, line == null ? null : line.getBusinessLineName());
    }

    /** 阶段 ② 可选项 1：执行提测 AI 审核（复用 intake.submit-test.review 场景）。 */
    public ReviewOutcome runSubmitTestAiReview(IterationTicketEntity ticket) {
        Map<String, Object> vars = buildReviewVariables(ticket, businessLineLabel(ticket.getBusinessLineCode()));
        AiGatewayRequest req = AiGatewayRequest.withVariables(
                SUBMIT_TEST_REVIEW_USE_CASE, vars, null, List.of(), List.of(), REVIEW_OUTPUT_SCHEMA);
        AiGatewayResult result = aiGateway.executeStructured(req);
        if (!result.succeeded()) {
            return new ReviewOutcome("FAILED", "AI 提测审核执行失败：" + firstNonBlank(result.failureSummary(), "未知原因"), "[]");
        }
        try {
            JsonNode root = json.readTree(result.output());
            String conclusion = root.path("conclusion").asText("FAIL");
            String summary = root.path("summary").asText("");
            String findingsJson = root.has("findings") ? json.writeValueAsString(root.get("findings")) : "[]";
            String status = "FAIL".equalsIgnoreCase(conclusion) ? "FAILED" : "PASSED";
            return new ReviewOutcome(status, summary.isBlank() ? ("审核结论：" + conclusion) : summary, findingsJson);
        } catch (RuntimeException ex) {
            return new ReviewOutcome("FAILED", "AI 审核结果解析失败：" + ex.getMessage(), "[]");
        }
    }

    /**
     * 提测审核模板（intake.submit-test.review）的占位必须全部给值，名字以场景白名单为准；缺任何一个，
     * 网关都会以「AI 场景提示词变量缺失」拒掉整次审核（2026-12-17 真实实例走查时变量名写错而暴露）。
     */
    static Map<String, Object> buildReviewVariables(IterationTicketEntity ticket, String businessLineName) {
        String branch = firstNonBlank(ticket.getBranchName(), "未设置研发分支");
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("developmentBranch", branch);
        vars.put("diffSummary", "（迭代工单暂未接入研发分支 diff 自动摘要，以下为工单登记的交付信息）\n"
                + "仓库：" + firstNonBlank(ticket.getRepoName(), "未填写")
                + "\n分支：" + branch
                + "\nCommit：" + firstNonBlank(ticket.getCommitSha(), "未填写")
                + "\nMR：" + firstNonBlank(ticket.getMrUrl(), "未填写"));
        vars.put("verificationEvidence", "（迭代工单登记的问题与修复信息，代替测试验证证据）\n"
                + "- 问题现象：" + firstNonBlank(ticket.getProblemSummary(), "未填写")
                + "\n- 关键证据：" + firstNonBlank(ticket.getEvidenceSummary(), "未填写")
                + "\n- 初步根因：" + firstNonBlank(ticket.getRootCause(), "未填写")
                + "\n- 开发说明：" + firstNonBlank(ticket.getDevSummary(), "未填写"));
        vars.put("intakeInfo", "- 工单号：" + ticket.getTicketNo()
                + "\n- 标题：" + ticket.getTitle()
                + "\n- 严重级别：" + ticket.getSeverity()
                + "\n- 业务线：" + businessLineName
                + "\n- 环境：" + ticket.getEnvironmentCode()
                + "\n- 研发分支：" + branch);
        vars.put("workItems", firstNonBlank(ticket.getFixSuggestion(), "未填写").lines()
                .map(item -> "- " + item)
                .collect(Collectors.joining("\n")));
        return vars;
    }

    /** 阶段 ② 可选项 2：自动创建禅道测试单（复用 ZentaoClient）。 */
    public ZentaoClient.ZentaoTestTask createZentaoTestTask(IterationTicketEntity ticket, String testOwner, String zentaoUrl) {
        if (ticket.getBranchName() == null || ticket.getBranchName().isBlank()) {
            throw new IllegalArgumentException("开启自动创建禅道测试单时必须填写研发分支名");
        }
        return zentao.createTestTask(
                "测试单：" + ticket.getTicketNo() + " " + ticket.getTitle(),
                testOwner,
                ticket.getBusinessLineCode(),
                ticket.getBranchName(),
                zentaoUrl);
    }

    /** 阶段 ② 可选项 3：自动触发 Jenkins 测试构建（复用 AgentJenkinsPolicy + AgentJenkinsClient）。 */
    public JenkinsOutcome triggerJenkinsTestBuild(IterationTicketEntity ticket, String bindingId, String testEnvCode) {
        if (bindingId == null || bindingId.isBlank()) {
            throw new IllegalArgumentException("开启自动触发 Jenkins 构建时请选择已配置的测试构建任务");
        }
        var snapshot = jenkinsPolicy.binding(bindingId.trim());
        var binding = snapshot.binding();
        if (!ticket.getBusinessLineCode().equals(binding.scope().businessLineCode())) {
            throw new IllegalArgumentException("所选 Jenkins 构建绑定不属于当前工单业务线");
        }
        if ("PROD".equalsIgnoreCase(binding.scope().environmentCode()) || "PROD_DEPLOY".equals(binding.stage())) {
            throw new IllegalArgumentException("提测阶段禁止触发生产发布 Jenkins Job");
        }
        if (testEnvCode != null && !testEnvCode.isBlank()
                && !testEnvCode.trim().equalsIgnoreCase(binding.scope().environmentCode())) {
            throw new IllegalArgumentException("所选测试环境与 Jenkins 构建绑定环境不一致");
        }
        String sha = ticket.getCommitSha();
        if (sha == null || !sha.trim().matches("[a-fA-F0-9]{40}")) {
            throw new IllegalArgumentException("开启自动触发 Jenkins 构建时请提供 40 位完整 Commit SHA");
        }
        Map<String, String> commits = new LinkedHashMap<>();
        for (String repoKey : binding.commitParameters().keySet()) {
            commits.put(repoKey, sha.trim().toLowerCase());
        }
        String requestId = "tk-" + ticket.getId() + "-" + System.currentTimeMillis() % 100000;
        String manifestHash = sha256(ticket.getTicketNo() + ":" + sha.trim().toLowerCase());
        Map<String, String> params = jenkinsPolicy.parameters(snapshot, requestId, manifestHash, commits);
        var target = jenkinsPolicy.target(snapshot);
        long queueId = jenkinsClient.submit(target, params);
        String buildUrl = target.baseUri().toString() + "queue/item/" + queueId + "/";
        return new JenkinsOutcome(binding.name(), buildUrl, "QUEUED");
    }

    /**
     * 轮次结束钩子（REQ-2c66af44）：当 TICKET_DEV 会话轮次完成后，若平台回读 GitLab 交付核验通过，
     * 自动回写分支/Commit/MR 并将工单从 DEVELOPING 推进到 DEVELOPMENT_COMPLETED。
     */
    @Transactional
    public void settleDevTurn(String runId) {
        var run = agentMapper.findRun(runId);
        if (run == null || !"COMPLETED".equals(run.status())) return;
        var conversation = agentMapper.findConversation(run.conversationId());
        if (conversation == null || !AgentConversationEntity.TICKET_DEV.equals(conversation.source())) return;
        if (agentMapper.findEventByKey(runId, "ticket:dev-settled") != null) return;

        var declarations = deliveries.finalDeclarations(runId).values();
        boolean verified = !declarations.isEmpty() && AgentDeliveryVerificationService.allVerified(declarations);
        LocalDateTime now = LocalDateTime.now(clock);
        agentMapper.insertEvent(new cn.aslight.workhub.model.agent.AgentEventEntity(
                UUID.randomUUID().toString(), runId, "ticket:dev-settled", agentMapper.nextEventOrdinal(runId),
                "TICKET_DEV_SETTLED", json.writeValueAsString(Map.of("verified", verified, "repositories", declarations.size())),
                "agent-runtime", now));

        Long ticketId = parseLong(conversation.sourceRef());
        if (ticketId == null) return;
        IterationTicketEntity ticket = tickets.lockById(ticketId);
        if (ticket == null) return;
        if (!verified) {
            ticket.setDevAiStatus("FINISHED_UNVERIFIED");
            ticket.setUpdatedAt(now);
            tickets.updateWithVersion(ticket);
            return;
        }
        var first = declarations.iterator().next();
        String branch = first.path("branch").asText("");
        String commit = first.path("declaredCommit").asText("");
        String mrUrl = AgentDeliveryVerificationService.firstMergeRequestUrl(declarations);
        if (!branch.isBlank()) ticket.setBranchName(branch);
        if (!commit.isBlank()) ticket.setCommitSha(commit);
        if (mrUrl != null && !mrUrl.isBlank()) ticket.setMrUrl(mrUrl);
        ticket.setDevAiStatus("COMPLETED");
        String fromStatus = ticket.getStatus();
        if (IterationTicketStateRules.DEVELOPING.equals(fromStatus)) {
            ticket.setStatus(IterationTicketStateRules.DEVELOPMENT_COMPLETED);
            ticket.setDevCompletedAt(now);
        }
        ticket.setUpdatedAt(now);
        if (tickets.updateWithVersion(ticket) == 1) {
            if (baselineGuard!=null) baselineGuard.invalidate(ticket);
            logs.insert(new IterationTicketLogEntity(null, ticket.getId(), "AI_DEV_COMPLETED",
                    fromStatus, ticket.getStatus(), "agent-runtime",
                    "数字员工已完成开发并通过交付核验（" + declarations.size() + " 个仓库，分支 " + firstNonBlank(branch, "-") + "）",
                    now));
            if (ticket.patrolOrigin()) return;
            notifyUserQuietly(firstNonBlank(ticket.getDevOwner(), ticket.getCreatedBy()),
                    "[迭代工单开发完成] " + ticket.getTicketNo() + " " + abbreviate(ticket.getTitle(), 40),
                    "数字员工已完成该工单的分支开发并通过核验，请及时评审并提测。",
                    ticket.getBusinessLineCode(), ticket.getEnvironmentCode(),
                    "TICKET_AI_DEV_DONE:" + ticket.getId() + ":" + runId);
        }
    }

    private String resolveAgentId(String requested, String current, String source, boolean allowDefaultConfig) {
        String id = firstNonBlank(requested, current, source);
        if (id == null && allowDefaultConfig) {
            id = configs.findPlainValue(IntakeAiDevelopmentService.CONFIG_GROUP, IntakeAiDevelopmentService.CONFIG_KEY_AGENT_ID);
        }
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("请选择执行该自动环节的数字员工");
        }
        return id.trim();
    }

    private String resolveDevEnvironment(IterationTicketEntity ticket) {
        String configured = configs.findPlainValue(IntakeAiDevelopmentService.CONFIG_GROUP, IntakeAiDevelopmentService.CONFIG_KEY_ENVIRONMENT_CODE);
        return firstNonBlank(ticket.getEnvironmentCode(), configured, "PROD");
    }

    String buildDevPrompt(IterationTicketEntity ticket, String branch, String extraInstruction) {
        BusinessLineEntity line = businessLines.findByCode(ticket.getBusinessLineCode());
        var sb = new StringBuilder();
        sb.append("请协助开发修复以下迭代工单，并严格遵循最小改动原则（不重构无关代码、不修改密钥、补齐单测并自测通过）：\n\n");
        sb.append("工单号：").append(ticket.getTicketNo()).append('\n');
        sb.append("标题：【").append(ticket.getSeverity()).append("】").append(ticket.getTitle()).append('\n');
        sb.append("业务线：").append(line == null ? ticket.getBusinessLineCode()
                : BusinessLineLabels.format(ticket.getBusinessLineCode(), line.getBusinessLineName()));
        sb.append(" / 环境：").append(ticket.getEnvironmentCode()).append('\n');
        if (line != null && line.getGitlabGroupName() != null) {
            sb.append("GitLab 组：").append(line.getGitlabGroupName()).append('\n');
        }
        if (ticket.getRepoName() != null && !ticket.getRepoName().isBlank()) {
            sb.append("涉及仓库：").append(ticket.getRepoName()).append('\n');
        }
        sb.append("建议研发分支：").append(branch).append('\n');
        if (ticket.getProblemSummary() != null && !ticket.getProblemSummary().isBlank()) {
            sb.append("\n问题现象：\n").append(ticket.getProblemSummary()).append('\n');
        }
        if (ticket.getEvidenceSummary() != null && !ticket.getEvidenceSummary().isBlank()) {
            sb.append("\n关键证据：\n").append(ticket.getEvidenceSummary()).append('\n');
        }
        if (ticket.getRootCause() != null && !ticket.getRootCause().isBlank()) {
            sb.append("\n初步根因：\n").append(ticket.getRootCause()).append('\n');
        }
        if (ticket.getFixSuggestion() != null && !ticket.getFixSuggestion().isBlank()) {
            sb.append("\n修复建议：\n").append(ticket.getFixSuggestion()).append('\n');
        }
        if (extraInstruction != null && !extraInstruction.isBlank()) {
            sb.append("\n补充要求：\n").append(extraInstruction.trim()).append('\n');
        }
        sb.append("\n交付要求：在独立工作区切出上述研发分支完成修改与单测；如已推送到远端 GitLab，请调用 submit_delivery 声明仓库路径、分支名、40位 Commit SHA 与 MR 链接，平台核验通过后会自动将工单推进到「开发完成」。");
        return sb.toString();
    }

    String buildAcceptancePrompt(IterationTicketEntity ticket, String env, String extraInstruction) {
        var sb = new StringBuilder();
        sb.append("请针对以下进入「待验收」阶段的迭代工单，在 ").append(env).append(" 环境执行只读验收核查，输出客观的验收参考结论（不得修改任何数据）：\n\n");
        sb.append("工单号：").append(ticket.getTicketNo()).append(" / 标题：").append(ticket.getTitle()).append('\n');
        sb.append("业务线：").append(businessLineLabel(ticket.getBusinessLineCode())).append(" / 测试环境：").append(env).append('\n');
        if (ticket.getProblemSummary() != null) sb.append("原问题：").append(ticket.getProblemSummary()).append('\n');
        if (ticket.getDevSummary() != null) sb.append("开发说明：").append(ticket.getDevSummary()).append('\n');
        if (ticket.getTestSummary() != null) sb.append("测试说明：").append(ticket.getTestSummary()).append('\n');
        if (extraInstruction != null && !extraInstruction.isBlank()) sb.append("补充核查要求：").append(extraInstruction.trim()).append('\n');
        sb.append("\n请检查相关日志、只读 SQL 或接口现象，给出：1) 原问题是否已消除；2) 是否发现新异常；3) 是否建议验收通过。");
        return sb.toString();
    }

    String buildPostReleasePrompt(IterationTicketEntity ticket, String env, String extraInstruction) {
        var sb = new StringBuilder();
        sb.append("以下迭代工单已确认上线，请在 ").append(env).append(" 环境做一轮只读上线后复查，确认线上错误是否已收敛（不得修改生产数据）：\n\n");
        sb.append("工单号：").append(ticket.getTicketNo()).append(" / 标题：").append(ticket.getTitle()).append('\n');
        sb.append("业务线：").append(businessLineLabel(ticket.getBusinessLineCode())).append(" / 上线版本：").append(firstNonBlank(ticket.getReleaseVersion(), "未填写")).append('\n');
        if (ticket.getProblemSummary() != null) sb.append("原问题：").append(ticket.getProblemSummary()).append('\n');
        if (ticket.getReleaseSummary() != null) sb.append("上线说明：").append(ticket.getReleaseSummary()).append('\n');
        if (extraInstruction != null && !extraInstruction.isBlank()) sb.append("补充观察要求：").append(extraInstruction.trim()).append('\n');
        sb.append("\n请核查上线后的最新日志与运行数据，明确回复原报错是否清零以及是否存在回滚风险。");
        return sb.toString();
    }

    private void notifyUserQuietly(String user, String title, String content, String bl, String env, String dedupeKey) {
        if (user == null || user.isBlank() || notifications == null) return;
        try {
            notifications.createSystemNotification(user, "ITERATION_TICKET", title, content, bl, env, dedupeKey);
        } catch (RuntimeException ex) {
            log.warn("Iteration ticket notification failed. user={}, reason={}", user, ex.getMessage());
        }
    }

    private static Long parseLong(String text) {
        if (text == null || text.isBlank()) return null;
        try { return Long.parseLong(text.trim()); } catch (NumberFormatException ex) { return null; }
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }

    private static String abbreviate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }

    public record LaunchOutcome(String agentId, String conversationId, String branchName) { }
    public record ReviewOutcome(String status, String summary, String findingsJson) { }
    public record JenkinsOutcome(String jobName, String buildUrl, String buildStatus) { }
}
