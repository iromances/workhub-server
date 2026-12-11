package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentIssueMapper;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * REQ-4d361388 问题修复，REQ-c051a911 改接到对话：勾选工单 → 平台给出 fix 分支名与涉及仓库，新开（或续用）来源为 ISSUE_FIX 的会话，
 * 由数字员工在对话里完成修复并经 submit_delivery 声明交付；平台回读 GitLab 核验，全部通过且带 MR 地址后工单转 PENDING_REVIEW。
 * 审核与测试确认沿用 {@link AgentIssueReviewService} 的人工流程。
 */
@Service
public class AgentFixService {
    private static final String HEAD = "你是企业的代码修复工程师。依据下列问题的代码位置、根因与修复方向，在涉及仓库中完成代码修复。"
            + "只做修复所需的最小修改，不重构无关代码；不改公共接口签名，不改配置文件密钥；改完后自检语法与依赖一致性。";
    private static final String DELIVERY = "交付要求：\n"
            + "1. 在每个涉及仓库中从研发主分支切出上述 fix 分支，提交并推送到远端；\n"
            + "2. 对每个仓库调用 submit_delivery（projectPath 为 GitLab 项目路径“组/项目”，branch 为 fix 分支名，"
            + "commit 为远端分支头提交的完整 40 位 SHA，mrUrl 为合并请求地址）；\n"
            + "3. 平台会回读 GitLab 核验：全部仓库核验通过且带 MR 地址后，工单转入待审核；未核验通过时工单停留在修复中。\n"
            + "最后用一句话说明：修改了哪些文件、每处修改与根因的对应关系、建议的验证步骤；不得虚构未做的修改。";

    private final AgentIssueMapper issues;
    private final AgentMapper mapper;
    private final AgentWorkbenchService workbench;
    private final AgentConversationService conversations;
    private final AgentDeliveryVerificationService deliveries;
    private final BusinessLineMapper businessLines;
    private final AgentNotifier notifier;
    private final ObjectMapper json;

    public AgentFixService(AgentIssueMapper issues, AgentMapper mapper, AgentWorkbenchService workbench,
                           AgentConversationService conversations, AgentDeliveryVerificationService deliveries,
                           BusinessLineMapper businessLines, AgentNotifier notifier, ObjectMapper json) {
        this.issues = issues;
        this.mapper = mapper;
        this.workbench = workbench;
        this.conversations = conversations;
        this.deliveries = deliveries;
        this.businessLines = businessLines;
        this.notifier = notifier;
        this.json = json;
    }

    /** 勾选工单触发修复：前置校验 → 状态推进到 FIXING → 新开（或续用）修复会话并排队一轮。 */
    @Transactional
    public List<AgentIssueResponse> fix(AgentIssueFixRequest request, String user) {
        var targets = new ArrayList<AgentIssueEntity>();
        for (String id : request.issueIds()) {
            var issue = issues.lock(id);
            if (issue == null) throw new IllegalArgumentException("工单不存在: " + id);
            if (!Set.of("OPEN", "ANALYZED", "REJECTED").contains(issue.status()))
                throw new IllegalArgumentException("工单当前状态不能发起修复: " + issue.status());
            var analysis = json.readValue(issue.analysisJson(), AgentIssueResponse.Analysis.class);
            if (analysis == null || analysis.repos() == null || analysis.repos().isEmpty())
                throw new IllegalArgumentException("工单缺少仓库定位，不能自动修复: " + issue.title());
            targets.add(issue);
        }
        var agentIds = new TreeSet<String>();
        targets.forEach(issue -> agentIds.add(issue.agentId()));
        if (agentIds.size() != 1) throw new IllegalArgumentException("一次只能修复同一数字员工的工单");
        var agent = mapper.findAgent(agentIds.getFirst());
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        var scopes = targets.stream().map(issue -> new AgentScope(issue.businessLineCode(), issue.environmentCode())).distinct().toList();
        workbench.requireAssignable(agent.id(), scopes, user);
        String branch = "fix/" + targets.getFirst().id().substring(0, 8) + "-" + targets.size() + "-" + System.currentTimeMillis() % 100000;
        // 同一批工单的修复在同一会话里进行；再次发起即追加一轮。
        String sourceRef = targets.stream().map(AgentIssueEntity::id).sorted().reduce((a, b) -> a + "," + b).orElse("");
        for (var issue : targets) {
            transition(issue, "FIXING", null);
        }
        var turn = conversations.startSystemTurn(agent.id(), AgentConversationEntity.ISSUE_FIX, sourceRef,
                "问题修复 " + targets.getFirst().title(), message(targets, branch), user);
        var fix = new AgentIssueResponse.Fix(branch, List.of(), null, null, null, null, turn.conversationId());
        for (var issue : targets) {
            issues.updateWorkflow(issue.id(), issue.version() + 1, "FIXING",
                    json.writeValueAsString(fix), issue.reviewJson(), issue.deployJson(), LocalDateTime.now(ZoneOffset.UTC));
        }
        notifier.notifyIssues(targets, "FIXING", user);
        return targets.stream().map(this::toResponse).toList();
    }

    /**
     * 轮次结束钩子（Design §3.5）：修复会话的一轮完成后，本轮交付全部核验通过且带 MR 地址时，关联工单转 PENDING_REVIEW，
     * fix_json 记录会话与 MR。同一轮次只处理一次；不满足条件时工单停留在修复中，可在会话里追问或重新发起。
     */
    @Transactional
    public void settleTurn(String runId) {
        var run = mapper.findRun(runId);
        if (run == null || !"COMPLETED".equals(run.status())) return;
        var conversation = mapper.findConversation(run.conversationId());
        if (conversation == null || !AgentConversationEntity.ISSUE_FIX.equals(conversation.source())) return;
        if (mapper.findEventByKey(runId, "issues:fix-settled") != null) return;
        var declarations = deliveries.finalDeclarations(runId).values();
        String mrUrl = AgentDeliveryVerificationService.firstMergeRequestUrl(declarations);
        boolean verified = AgentDeliveryVerificationService.allVerified(declarations) && mrUrl != null;
        mapper.insertEvent(new AgentEventEntity(UUID.randomUUID().toString(), runId, "issues:fix-settled", mapper.nextEventOrdinal(runId),
                "ISSUE_FIX_SETTLED", json.writeValueAsString(Map.of("verified", verified, "repositories", declarations.size())), "agent-runtime",
                LocalDateTime.now(ZoneOffset.UTC)));
        if (!verified) return;
        String branch = declarations.iterator().next().path("branch").asText("");
        var repos = declarations.stream().map(item -> (cn.aslight.workhub.model.agent.AgentIssueResponse.RepoRef)
                new AgentIssueResponse.RepoRef("", item.path("projectPath").asText(), "")).toList();
        String commit = declarations.iterator().next().path("declaredCommit").asText("");
        var fix = new AgentIssueResponse.Fix(branch, repos, commit, mrUrl,
                declarations.size() + " 个仓库经平台回读 GitLab 核验通过", run.id(), conversation.id());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        for (String id : conversation.sourceRef() == null ? new String[0] : conversation.sourceRef().split(",")) {
            var issue = issues.lock(id);
            if (issue == null || !"FIXING".equals(issue.status())) continue;
            if (issues.updateWorkflow(issue.id(), issue.version(), "PENDING_REVIEW",
                    json.writeValueAsString(fix), issue.reviewJson(), issue.deployJson(), now) != 1) {
                throw new IllegalStateException("工单状态已变化，请刷新: " + issue.id());
            }
            mapper.insertAudit(UUID.randomUUID().toString(), "ISSUE", issue.id(), "FIX_VERIFIED", "agent-runtime",
                    json.writeValueAsString(Map.of("runId", runId, "branch", branch, "mrUrl", mrUrl)), now);
        }
    }

    /** 修复会话的首条消息：修复要求、各工单五要素、fix 分支与涉及仓库、交付方式。 */
    private String message(List<AgentIssueEntity> targets, String branch) {
        var text = new StringBuilder(HEAD).append("\n\n请修复下列 ").append(targets.size()).append(" 个问题，修复分支：")
                .append(branch).append("\n");
        for (var issue : targets) {
            var analysis = json.readValue(issue.analysisJson(), AgentIssueResponse.Analysis.class);
            var line = businessLines.findByCode(issue.businessLineCode());
            text.append("\n【").append(issue.severity()).append("】").append(issue.title()).append("（工单 ").append(issue.id()).append("）\n");
            text.append("代码位置：").append(analysis.codeLocation()).append('\n');
            text.append("根因：").append(analysis.rootCause()).append('\n');
            text.append("影响与验证：").append(analysis.impactVerification()).append('\n');
            text.append("修复方向：").append(analysis.fixDirection()).append('\n');
            text.append("涉及仓库：");
            for (var repo : analysis.repos()) {
                text.append("\n  - 系统 ").append(repo.system()).append(" / 仓库 ").append(repo.repository())
                        .append(" / 路径 ").append(repo.path());
            }
            text.append('\n');
            if (line != null && line.getGitlabGroupName() != null) {
                text.append("GitLab 组：").append(line.getGitlabGroupName()).append('\n');
            }
            text.append("证据：").append(issue.evidenceJson()).append('\n');
        }
        return text.append('\n').append(DELIVERY).toString();
    }

    AgentIssueResponse toResponse(AgentIssueEntity entity) {
        return new AgentIssueResponse(entity.id(), entity.agentId(), entity.businessLineCode(),
                entity.environmentCode(), entity.domain(), entity.signature(), entity.title(), entity.severity(),
                entity.status(), parse(entity.analysisJson(), AgentIssueResponse.Analysis.class),
                parse(entity.evidenceJson(), AgentIssueResponse.Evidence.class),
                parse(entity.fixJson(), AgentIssueResponse.Fix.class),
                parse(entity.reviewJson(), AgentIssueResponse.Review.class),
                parse(entity.deployJson(), AgentIssueResponse.Deploy.class),
                entity.firstRunId(), entity.lastRunId(), entity.firstSeenAt(), entity.lastSeenAt(),
                entity.occurrenceCount(), entity.unseenRounds(), entity.reopenCount(), entity.version(),
                entity.createdAt(), entity.updatedAt());
    }

    private <T> T parse(String value, Class<T> type) {
        if (value == null || value.isBlank()) return null;
        try { return json.readValue(value, type); } catch (RuntimeException ex) { return null; }
    }

    private void transition(AgentIssueEntity issue, String status, String fixJson) {
        int changed = issues.updateWorkflow(issue.id(), issue.version(), status,
                fixJson != null ? fixJson : issue.fixJson(), issue.reviewJson(), issue.deployJson(),
                LocalDateTime.now(ZoneOffset.UTC));
        if (changed != 1) throw new IllegalStateException("工单状态已变化，请刷新: " + issue.id());
    }

    /** 工单状态站内信（复用通知通道）。 */
    @Service
    static class AgentNotifier {
        private final cn.aslight.workhub.dao.system.UserMapper users;
        private final cn.aslight.workhub.service.notification.NotificationService notifications;
        AgentNotifier(cn.aslight.workhub.dao.system.UserMapper users,
                      cn.aslight.workhub.service.notification.NotificationService notifications) {
            this.users = users;
            this.notifications = notifications;
        }
        void notifyIssues(List<AgentIssueEntity> issues, String event, String actor) {
            for (var issue : issues) {
                var members = users.findBusinessLineMembers(issue.businessLineCode());
                for (var member : members) {
                    notifications.createSystemNotification(member.userName(), "AGENT_ISSUE",
                            "[工单" + event + "] " + issue.title(), "工单 " + issue.id() + " 状态：" + event,
                            issue.businessLineCode(), issue.environmentCode(), "AGENT_ISSUE:" + issue.id() + ":" + event + ":" + System.currentTimeMillis());
                }
            }
        }
    }
}
