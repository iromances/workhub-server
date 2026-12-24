package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.model.ops.SystemAlertScopeResponse;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceResponse;
import cn.aslight.workhub.service.agent.AgentGitLabClient;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.ops.SystemAlertScopeService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 业务线排查上下文（REQ-a365eca5）：仓库清单、各仓库的读取分支与远端提交、日志范围。
 * 各子项互不拖累：清单取不到时整段标为不可用，单个仓库失败或超时只标在该项上。
 */
@Service
public class TroubleshootingContextService {
    /** 审计里最长的成功工具调用是 22.5 秒；等待上限取 20 秒，给其余子项留出余量。 */
    static final Duration REPOSITORY_WAIT_LIMIT = Duration.ofSeconds(20);
    static final int REPOSITORY_CONCURRENCY = 8;
    private static final Pattern SHA_PATTERN = Pattern.compile("[a-f0-9]{40}([a-f0-9]{24})?");

    private final McpRepositoryReader reader;
    private final RepositoryBranchResolver branches;
    private final AgentGitLabClient gitlab;
    private final GitlabSettingsService settings;
    private final SystemAlertScopeService scopeService;
    private final Clock clock;
    private final Duration waitLimit;

    @Autowired
    public TroubleshootingContextService(McpRepositoryReader reader, RepositoryBranchResolver branches,
                                         AgentGitLabClient gitlab, GitlabSettingsService settings,
                                         SystemAlertScopeService scopeService) {
        this(reader, branches, gitlab, settings, scopeService, Clock.systemUTC(), REPOSITORY_WAIT_LIMIT);
    }

    TroubleshootingContextService(McpRepositoryReader reader, RepositoryBranchResolver branches,
                                  AgentGitLabClient gitlab, GitlabSettingsService settings,
                                  SystemAlertScopeService scopeService, Clock clock, Duration waitLimit) {
        this.reader = reader;
        this.branches = branches;
        this.gitlab = gitlab;
        this.settings = settings;
        this.scopeService = scopeService;
        this.clock = clock;
        this.waitLimit = waitLimit;
    }

    /**
     * 仓库段。调用方已确认有仓库读取授权。
     * 业务线没有可读仓库或 GitLab 不可达时整段不可用；环境不在这条业务线配置的支持范围里时整体失败，并写明支持的环境。
     * 所有仓库因同一个原因没解析出分支时整段也不可用，原因只写一次。
     */
    public Map<String, Object> repositories(McpResourceCatalog catalog, String businessLineCode,
                                            String environmentCode, Long intakeId) {
        long startedAt = System.nanoTime();
        List<String> paths;
        try {
            paths = reader.projectPaths(businessLineCode);
        } catch (AccessDeniedException ex) {
            return unavailable("业务线未启用或未登记 GitLab 组，没有可读取的仓库");
        } catch (RuntimeException ex) {
            return unavailable("REMOTE_UNAVAILABLE 无法核实 GitLab 仓库清单，请检查系统集成。");
        }
        boolean production;
        try {
            production = reader.productionRead(catalog, businessLineCode, environmentCode);
        } catch (AccessDeniedException ex) {
            // 仓库清单已经取到，这里被拒只会是环境不在这条业务线配置的支持范围里；仓库读取的原文不说原因，容易让人去怀疑编码写错。
            String supported = reader.supportedEnvironments(businessLineCode)
                    .map(value -> "，支持的环境：" + value).orElse("");
            throw new IllegalArgumentException("环境 " + environmentCode + " 不能读取业务线 " + catalog.businessLineLabel(businessLineCode)
                    + " 的代码仓库" + supported + "。请核对环境编码，其余信息可用 get_business_line_context 取。", ex);
        }
        Map<String, Object> section = new LinkedHashMap<>();
        List<Map<String, Object>> items = resolveAll(paths, businessLineCode, environmentCode, production, intakeId, startedAt);
        String commonFailure = commonFailure(items);
        if (commonFailure != null) {
            // 所有仓库因同一个原因没解析出分支（测试环境不指定需求时就是这样）：原因只写一次，各项只留仓库路径，
            // 不逐个重复几十条一样的报错。
            section.put("available", false);
            section.put("reason", commonFailure + (items.size() > 1 ? "（" + items.size() + " 个仓库都是这个原因）" : ""));
            section.put("items", items.stream().map(item -> Map.of("projectPath", item.get("projectPath"))).toList());
            return section;
        }
        section.put("available", true);
        section.put("items", items);
        return section;
    }

    /** 每个仓库都带着同一条错误时返回这条错误；有仓库解析成功、错误不全相同或一个仓库都没有时返回 null，错误仍逐个写在各项里。 */
    private static String commonFailure(List<Map<String, Object>> items) {
        if (items.isEmpty()) return null;
        Object error = items.getFirst().get("error");
        for (Map<String, Object> item : items) {
            if (error == null || !error.equals(item.get("error"))) return null;
        }
        return error.toString();
    }

    /** 日志范围段。多个或没有启用范围时 search_business_logs 会拒绝查询，先在这里说清楚。 */
    public LogScopes logScopes(String businessLineCode, String environmentCode) {
        List<SystemAlertScopeResponse> scopes = scopeService.list(businessLineCode, environmentCode, true);
        List<Map<String, Object>> items = scopes.stream().map(scope -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", scope.id());
            item.put("watchMode", scope.watchMode());
            item.put("sourceType", scope.sourceType());
            item.put("indexPatterns", scope.indexPatterns());
            item.put("logStreams", scope.logStreams() == null ? List.of() : scope.logStreams());
            item.put("services", (scope.services() == null ? List.<SystemAlertScopeServiceResponse>of() : scope.services())
                    .stream().map(service -> {
                        Map<String, Object> summary = new LinkedHashMap<>();
                        summary.put("subsystemName", service.subsystemName());
                        summary.put("serviceName", service.serviceName());
                        summary.put("enabled", service.enabled());
                        return summary;
                    }).toList());
            return item;
        }).toList();
        String note = null;
        if (scopes.size() > 1) {
            note = "当前业务线环境启用了 " + scopes.size() + " 个日志范围，search_business_logs 会拒绝查询；请先只保留一个启用的范围。";
        } else if (scopes.isEmpty()) {
            note = "当前业务线环境没有启用的日志范围，search_business_logs 会拒绝查询。";
        }
        return new LogScopes(items, note);
    }

    public record LogScopes(List<Map<String, Object>> items, String note) {
    }

    private static Map<String, Object> unavailable(String reason) {
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("available", false);
        section.put("reason", reason);
        section.put("items", List.of());
        return section;
    }

    /** 逐个解析仓库，最多 {@link #REPOSITORY_CONCURRENCY} 个同时进行，整体等待不超过等待上限。 */
    private List<Map<String, Object>> resolveAll(List<String> paths, String businessLineCode, String environmentCode,
                                                 boolean production, Long intakeId, long startedAt) {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Semaphore slots = new Semaphore(REPOSITORY_CONCURRENCY);
        List<Future<Map<String, Object>>> futures = new ArrayList<>(paths.size());
        try {
            for (String path : paths) {
                futures.add(executor.submit(() -> {
                    slots.acquire();
                    try {
                        return resolveRepository(path, businessLineCode, environmentCode, production, intakeId);
                    } finally {
                        slots.release();
                    }
                }));
            }
            long deadline = startedAt + waitLimit.toNanos();
            List<Map<String, Object>> items = new ArrayList<>(paths.size());
            for (int index = 0; index < paths.size(); index++) {
                Future<Map<String, Object>> future = futures.get(index);
                long remaining = deadline - System.nanoTime();
                // 等待额度被前面的仓库用完时，后面已经完成的仓库照常取结果，只把确实没完成的标成超时。
                if (remaining <= 0 && !future.isDone()) {
                    future.cancel(true);
                    items.add(failed(paths.get(index), timeoutMessage()));
                    continue;
                }
                try {
                    items.add(future.get(remaining, TimeUnit.NANOSECONDS));
                } catch (TimeoutException ex) {
                    future.cancel(true);
                    items.add(failed(paths.get(index), timeoutMessage()));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("仓库分支核验已中断，请重试");
                } catch (ExecutionException ex) {
                    items.add(failed(paths.get(index), null));
                }
            }
            return items;
        } finally {
            // 不等待仍在进行的任务：超过等待上限的调用由各客户端自己的超时结束。
            executor.shutdownNow();
        }
    }

    private String timeoutMessage() {
        String limit = waitLimit.toMillis() >= 1000 ? waitLimit.toSeconds() + " 秒" : waitLimit.toMillis() + " 毫秒";
        return "TIMEOUT 等待超过 " + limit + " 仍未核验完成，请单独读取该仓库";
    }

    /**
     * 三步与仓库读取同源：先选分支，再核验 GitLab 项目，最后取远端分支的提交。
     * 只查远端提交，不做本地快照，所以这里不占仓库的写锁。
     */
    private Map<String, Object> resolveRepository(String project, String businessLineCode, String environmentCode,
                                                  boolean production, Long intakeId) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("projectPath", project);
        try {
            var connection = settings.connection();
            RepositoryBranchResolver.Selection selection;
            try {
                selection = branches.resolve(businessLineCode, environmentCode, production, project, intakeId, null);
            } catch (IllegalArgumentException ex) {
                // 分支策略给出的业务原因可以转发；其余异常可能带连接信息，只给固定说明。
                throw new Unresolved("BRANCH_UNRESOLVED " + ex.getMessage());
            } catch (RuntimeException ex) {
                throw new Unresolved("BRANCH_UNRESOLVED 请核对分支策略和发布记录。");
            }
            item.put("branch", selection.branch());
            item.put("branchSource", selection.source());
            if (production && !selection.branch().equals(connection.productionBranch())) {
                throw new Unresolved("BRANCH_UNRESOLVED GitLab 生产分支策略已变更，请重新读取");
            }
            String sha;
            try {
                AgentGitLabClient.Target target = gitlab.resolve(
                        URI.create(connection.webApiUrl()), project, connection.accessToken());
                AgentGitLabClient.Branch head = gitlab.branch(target, selection.branch());
                if (head == null) {
                    throw new Unresolved("BRANCH_NOT_FOUND 仓库 " + project + " 未找到远端分支 "
                            + selection.branch() + "，请核对分支来源");
                }
                // 分支身份或提交格式不对时视作核验失败，不把不可信的提交返回给调用方。
                if (!selection.branch().equals(head.name()) || head.sha() == null || !SHA_PATTERN.matcher(head.sha()).matches()) {
                    throw new IllegalStateException();
                }
                sha = head.sha();
            } catch (Unresolved ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new Unresolved("REMOTE_UNAVAILABLE 无法核验 GitLab 远端提交，请检查连接和权限后重试");
            }
            item.put("commitSha", sha);
            item.put("checkedAt", Instant.now(clock).toString());
            item.put("deploymentSha", selection.deploymentSha());
            item.put("matchesDeployment", selection.deploymentSha() == null ? null : selection.deploymentSha().equals(sha));
        } catch (Unresolved ex) {
            item.put("error", ex.getMessage());
        } catch (RuntimeException ex) {
            item.put("error", "UNRESOLVED 无法核验该仓库的分支与提交，请稍后重试");
        }
        return item;
    }

    private static Map<String, Object> failed(String project, String error) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("projectPath", project);
        item.put("error", error == null ? "UNRESOLVED 无法核验该仓库的分支与提交，请稍后重试" : error);
        return item;
    }

    /** 单个仓库的失败原因，文字可以直接返回给调用方。 */
    private static final class Unresolved extends RuntimeException {
        Unresolved(String message) {
            super(message);
        }
    }
}
