package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 工具 submit_delivery（REQ-c051a911，改自原任务模式的交付核验）：模型声明一个仓库的交付，
 * 平台独立回读 GitLab——分支头提交与声明一致才算核验通过；声明本身不构成完成凭据。平台不推送、不创建 MR。
 */
@Service
public class AgentDeliveryVerificationService {
    public static final String EVENT_KIND = "DELIVERY_VERIFIED";
    private final AgentMapper mapper;
    private final AgentRunStore store;
    private final AgentAccessService access;
    private final BusinessLineMapper businessLines;
    private final GitlabSettingsService settings;
    private final AgentGitLabClient gitlab;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public AgentDeliveryVerificationService(AgentMapper mapper, AgentRunStore store, AgentAccessService access,
                                            BusinessLineMapper businessLines, SysConfigService configs,
                                            AgentGitLabClient gitlab, ObjectMapper json, TransactionTemplate transactionTemplate) {
        this(mapper, store, access, businessLines, gitlab, json, transactionTemplate, new GitlabSettingsService(configs));
    }

    @Autowired
    AgentDeliveryVerificationService(AgentMapper mapper, AgentRunStore store, AgentAccessService access,
                                     BusinessLineMapper businessLines, AgentGitLabClient gitlab, ObjectMapper json,
                                     TransactionTemplate transactionTemplate, GitlabSettingsService settings) {
        this.mapper = mapper;
        this.store = store;
        this.access = access;
        this.businessLines = businessLines;
        this.settings = settings;
        this.gitlab = gitlab;
        this.json = json;
        this.transaction = transactionTemplate;
    }

    /**
     * 一个仓库一次有效声明：已核验通过的仓库不能重复声明；上次未核验通过（提交有变化等）时可以重新声明。
     *
     * @return 含 projectPath、branch、declaredCommit、headCommit、status（VERIFIED/MISMATCH/BRANCH_NOT_FOUND/UNAVAILABLE）、message
     */
    public Map<String, Object> submitForChatTurn(String projectPath, String branch, String commit, String mrUrl) {
        var run = AgentChatRunLocator.requireRun(mapper, "submit_delivery");
        var context = store.toolContext(run.id());
        if (projectPath == null || !projectPath.trim().matches("[A-Za-z0-9_.][A-Za-z0-9_./-]{0,199}")) {
            throw new IllegalArgumentException("projectPath 必须是 GitLab 项目路径（组/项目）");
        }
        String path = projectPath.trim();
        AgentCodePolicy.branch(branch == null ? null : branch.trim());
        AgentCodePolicy.sha(commit == null ? null : commit.trim());
        String normalizedMr = mrUrl == null || mrUrl.isBlank() ? null : mrUrl.trim();
        if (normalizedMr != null && !(normalizedMr.startsWith("https://") || normalizedMr.startsWith("http://"))) {
            throw new IllegalArgumentException("mrUrl 必须是 http(s) 地址");
        }
        // 仓库必须属于本轮授权业务线的 GitLab 组，且发起人在该范围内。
        requireRepositoryScope(context, path);
        var previous = finalDeclarations(run.id()).get(path);
        if (previous != null && "VERIFIED".equals(previous.path("status").asText())) {
            throw new IllegalArgumentException("该仓库本轮已核验通过，不需要重复声明");
        }
        var outcome = verify(path, branch.trim(), commit.trim());
        outcome.put("mrUrl", normalizedMr == null ? "" : normalizedMr);
        transaction.executeWithoutResult(status -> {
            long index = mapper.listEvents(run.id()).stream().filter(event -> EVENT_KIND.equals(event.kind())).count() + 1;
            store.recordToolEvent(run.id(), "delivery:" + index, EVENT_KIND, outcome);
        });
        Map<String, Object> result = new LinkedHashMap<>(outcome);
        result.put("runId", run.id());
        boolean verified = "VERIFIED".equals(outcome.get("status"));
        result.put("note", verified
                ? "平台已回读 GitLab，分支头提交与声明一致。全部仓库都核验通过后本次交付才算完成；需要评审时请同时给出 mrUrl。"
                : "未核验通过：请确认已推送到远端分支、提交号为分支头提交的完整 40 位 SHA，然后重新声明。");
        return result;
    }

    /** 仓库组须是本轮某个授权业务线的 GitLab 组，且该范围在本轮授权内。 */
    private void requireRepositoryScope(cn.aslight.workhub.service.agent.AgentToolContext context, String projectPath) {
        for (var scope : context.spec().scopes()) {
            BusinessLineEntity line = businessLines.findByCode(scope.businessLineCode());
            String group = line == null ? null : line.getGitlabGroupName();
            if (group != null && !group.isBlank() && (projectPath.startsWith(group + "/"))) {
                access.requireScope(context, new AgentScope(scope.businessLineCode(), scope.environmentCode()));
                return;
            }
        }
        throw new IllegalArgumentException("交付仓库不属于本轮授权业务线的 GitLab 组: " + projectPath);
    }

    /** 回读 GitLab：只记录事实，不把 HTTP 或配置异常中的凭据、响应正文带入结果。 */
    private Map<String, Object> verify(String projectPath, String branch, String commit) {
        var outcome = new LinkedHashMap<String, Object>();
        outcome.put("projectPath", projectPath);
        outcome.put("branch", branch);
        outcome.put("declaredCommit", commit);
        outcome.put("headCommit", "");
        String status;
        String message;
        try {
            var connection = settings.connection();
            var target = gitlab.resolve(URI.create(connection.webApiUrl()), projectPath, connection.accessToken());
            var head = gitlab.branch(target, branch);
            if (head == null) {
                status = "BRANCH_NOT_FOUND";
                message = "远端没有分支 " + branch + "：请先推送后再声明";
            } else {
                outcome.put("headCommit", head.sha());
                status = head.sha().equals(commit) ? "VERIFIED" : "MISMATCH";
                message = "VERIFIED".equals(status) ? "分支头提交与声明一致" : "分支头提交与声明不一致，请按远端最新提交重新声明";
            }
        } catch (RuntimeException ex) {
            status = "UNAVAILABLE";
            message = "GitLab 回读失败，未核验（" + ex.getClass().getSimpleName() + "）；请确认 projectPath 与 GitLab 可用性后重新声明";
        }
        outcome.put("status", status);
        outcome.put("message", message);
        return outcome;
    }

    /** 本轮各仓库的最终声明（同一仓库取最后一次）；没有声明返回空表。 */
    public Map<String, JsonNode> finalDeclarations(String runId) {
        var result = new LinkedHashMap<String, JsonNode>();
        for (var event : mapper.listEvents(runId)) {
            if (!EVENT_KIND.equals(event.kind())) continue;
            var payload = json.readTree(event.payloadJson());
            result.put(payload.path("projectPath").asText(), payload);
        }
        return result;
    }

    /** 全部仓库都核验通过且至少声明了一个仓库。 */
    public static boolean allVerified(Collection<JsonNode> declarations) {
        return !declarations.isEmpty() && declarations.stream().allMatch(item -> "VERIFIED".equals(item.path("status").asText()));
    }

    /** 核验通过的交付里给出的第一个 MR 地址；没有则 null。 */
    public static String firstMergeRequestUrl(Collection<JsonNode> declarations) {
        List<String> urls = new ArrayList<>();
        for (var item : declarations) {
            String url = item.path("mrUrl").asText("");
            if (!url.isBlank()) urls.add(url);
        }
        return urls.isEmpty() ? null : urls.getFirst();
    }
}
