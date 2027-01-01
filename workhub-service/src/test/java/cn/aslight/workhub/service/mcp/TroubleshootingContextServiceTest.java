package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import cn.aslight.workhub.mcp.config.McpResourceCatalog.BusinessLine;
import cn.aslight.workhub.model.ops.SystemAlertScopeResponse;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceResponse;
import cn.aslight.workhub.service.agent.AgentGitLabClient;
import cn.aslight.workhub.service.ops.SystemAlertScopeService;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 排查上下文的仓库解析与日志范围（REQ-a365eca5）：口径与仓库读取一致，子项失败互不拖累，等待有上限。 */
class TroubleshootingContextServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-20T08:00:00Z");
    private static final String SHA_A = "a1f3c9d2e4" + "b5a6978123" + "4567890123" + "cdef0ab129";
    private static final String SHA_B = "0f1e2d3c4b" + "5a69781230" + "456789abcd" + "ef01234567";
    private static final String SHA_C = "1234567890" + "1234567890" + "1234567890" + "1234567890";
    private static final URI BASE = URI.create("https://git.example.com/api/v4");

    private final McpRepositoryReader reader = mock(McpRepositoryReader.class);
    private final RepositoryBranchResolver branches = mock(RepositoryBranchResolver.class);
    private final AgentGitLabClient gitlab = mock(AgentGitLabClient.class);
    private final GitlabSettingsService settings = mock(GitlabSettingsService.class);
    private final SystemAlertScopeService scopes = mock(SystemAlertScopeService.class);
    private final McpResourceCatalog catalog = new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());

    private TroubleshootingContextService service(Duration waitLimit) {
        return new TroubleshootingContextService(reader, branches, gitlab, settings, scopes,
                Clock.fixed(NOW, ZoneOffset.UTC), waitLimit);
    }

    private void wired(String environmentCode, boolean production, List<String> paths) {
        when(reader.projectPaths("BL1")).thenReturn(paths);
        when(reader.productionRead(catalog, "BL1", environmentCode)).thenReturn(production);
        when(settings.connection()).thenReturn(new GitlabSettingsService.Connection(BASE.toString(), "unit-token", "main"));
    }

    private static AgentGitLabClient.Target target(String project, long projectId) {
        return new AgentGitLabClient.Target(BASE, projectId, project, "unit-token");
    }

    private void productionBranch(String project, long projectId, String sha, String deploymentSha) {
        when(branches.resolve("BL1", "PROD", true, project, null, null))
                .thenReturn(new RepositoryBranchResolver.Selection("main", "PRODUCTION_DEFAULT", deploymentSha));
        when(gitlab.resolve(BASE, project, "unit-token")).thenReturn(target(project, projectId));
        when(gitlab.branch(target(project, projectId), "main")).thenReturn(new AgentGitLabClient.Branch("main", sha, false, true));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> section) {
        return (List<Map<String, Object>>) section.get("items");
    }

    private static SystemAlertScopeResponse scope(long id, String watchMode, List<String> indexPatterns,
                                                  List<SystemAlertScopeServiceResponse> services) {
        return new SystemAlertScopeResponse(id, "BL1", "PROD", watchMode, services, indexPatterns, true, null, null, null);
    }

    @Test
    void resolvesEveryRepositoryInPathOrderWithTheRemoteCommitVerifiedAtTheSameMoment() {
        wired("PROD", true, List.of("team/a", "team/b", "team/c"));
        productionBranch("team/a", 11, SHA_A, null);
        productionBranch("team/b", 12, SHA_B, SHA_C);
        productionBranch("team/c", 13, SHA_A, SHA_A);

        Map<String, Object> section = service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "PROD", null);

        assertEquals(true, section.get("available"));
        assertEquals(new LinkedHashSet<>(List.of("available", "items")), section.keySet());
        List<Map<String, Object>> items = items(section);
        assertEquals(List.of("team/a", "team/b", "team/c"), items.stream().map(item -> item.get("projectPath")).toList());
        Map<String, Object> first = items.get(0);
        assertEquals(new LinkedHashSet<>(List.of("projectPath", "branch", "branchSource", "commitSha", "checkedAt",
                "deploymentSha", "matchesDeployment")), first.keySet());
        assertEquals("main", first.get("branch"));
        assertEquals("PRODUCTION_DEFAULT", first.get("branchSource"));
        assertEquals(SHA_A, first.get("commitSha"));
        assertEquals(NOW.toString(), first.get("checkedAt"));
        assertNull(first.get("deploymentSha"));
        assertNull(first.get("matchesDeployment"));
        assertEquals(SHA_B, items.get(1).get("commitSha"));
        assertEquals(SHA_C, items.get(1).get("deploymentSha"));
        assertEquals(false, items.get(1).get("matchesDeployment"));
        assertEquals(true, items.get(2).get("matchesDeployment"));
    }

    @Test
    void passesTheRequirementToBranchSelectionOutsideProduction() {
        wired("TEST", false, List.of("team/a"));
        when(branches.resolve("BL1", "TEST", false, "team/a", 77L, null))
                .thenReturn(new RepositoryBranchResolver.Selection("feature/77", "REQUIREMENT", null));
        when(gitlab.resolve(BASE, "team/a", "unit-token")).thenReturn(target("team/a", 11));
        when(gitlab.branch(target("team/a", 11), "feature/77"))
                .thenReturn(new AgentGitLabClient.Branch("feature/77", SHA_B, false, false));

        List<Map<String, Object>> items = items(service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "TEST", 77L));

        assertEquals("feature/77", items.getFirst().get("branch"));
        assertEquals("REQUIREMENT", items.getFirst().get("branchSource"));
        assertEquals(SHA_B, items.getFirst().get("commitSha"));
        verify(branches).resolve("BL1", "TEST", false, "team/a", 77L, null);
        verify(gitlab).resolve(BASE, "team/a", "unit-token");
        verify(gitlab).branch(target("team/a", 11), "feature/77");
    }

    @Test
    void marksOnlyTheRepositoryThatFailsAndNamesTheReason() {
        wired("PROD", true, List.of("team/a", "team/b", "team/c", "team/d", "team/e", "team/f"));
        when(branches.resolve("BL1", "PROD", true, "team/a", null, null))
                .thenReturn(new RepositoryBranchResolver.Selection("main", "PRODUCTION_DEFAULT", null));
        when(gitlab.resolve(BASE, "team/a", "unit-token")).thenReturn(target("team/a", 11));
        // 远端没有这个分支
        when(gitlab.branch(target("team/a", 11), "main")).thenReturn(null);
        when(branches.resolve("BL1", "PROD", true, "team/b", null, null))
                .thenReturn(new RepositoryBranchResolver.Selection("main", "PRODUCTION_DEFAULT", null));
        // GitLab 不可达，异常原文带连接信息
        when(gitlab.resolve(BASE, "team/b", "unit-token"))
                .thenThrow(new IllegalStateException("https://user:secret@git.example.com/team/b.git"));
        // 分支策略给出的业务原因
        when(branches.resolve("BL1", "PROD", true, "team/c", null, null))
                .thenThrow(new IllegalArgumentException("无法唯一定位测试发布目标，请核对业务线、环境、仓库和绑定编号，或指定需求。"));
        // 分支解析的其它异常，原文带连接串
        when(branches.resolve("BL1", "PROD", true, "team/d", null, null))
                .thenThrow(new IllegalStateException("jdbc:mysql://10.0.0.1:3306/db?user=root&password=plain"));
        // 远端返回的分支身份与请求不符
        when(branches.resolve("BL1", "PROD", true, "team/e", null, null))
                .thenReturn(new RepositoryBranchResolver.Selection("main", "PRODUCTION_DEFAULT", null));
        when(gitlab.resolve(BASE, "team/e", "unit-token")).thenReturn(target("team/e", 15));
        when(gitlab.branch(target("team/e", 15), "main"))
                .thenReturn(new AgentGitLabClient.Branch("release", SHA_A, false, true));
        productionBranch("team/f", 16, SHA_A, null);

        Map<String, Object> section = service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "PROD", null);

        // 有仓库解析成功、错误又不全相同：不合并，仍逐个写
        assertEquals(true, section.get("available"));
        assertEquals(new LinkedHashSet<>(List.of("available", "items")), section.keySet());
        List<Map<String, Object>> items = items(section);

        assertEquals(6, items.size());
        assertEquals("BRANCH_NOT_FOUND 仓库 team/a 未找到远端分支 main，请核对分支来源", items.get(0).get("error"));
        assertEquals("main", items.get(0).get("branch"));
        assertNull(items.get(0).get("commitSha"));
        assertEquals("REMOTE_UNAVAILABLE 无法核验 GitLab 远端提交，请检查连接和权限后重试", items.get(1).get("error"));
        assertEquals("BRANCH_UNRESOLVED 无法唯一定位测试发布目标，请核对业务线、环境、仓库和绑定编号，或指定需求。",
                items.get(2).get("error"));
        assertEquals("BRANCH_UNRESOLVED 请核对分支策略和发布记录。", items.get(3).get("error"));
        assertTrue(!items.get(3).toString().contains("plain") && !items.get(1).toString().contains("secret"),
                "异常原文可能带连接信息，不能回给调用方");
        assertEquals("REMOTE_UNAVAILABLE 无法核验 GitLab 远端提交，请检查连接和权限后重试", items.get(4).get("error"));
        assertEquals(SHA_A, items.get(5).get("commitSha"));
        assertFalse(items.get(5).containsKey("error"));
    }

    @Test
    void timesOutSlowRepositoriesWithoutWaitingForThemOrLosingFinishedOnes() {
        wired("PROD", true, List.of("team/slow", "team/fast"));
        when(branches.resolve("BL1", "PROD", true, "team/slow", null, null)).thenAnswer(inv -> {
            Thread.sleep(5_000);
            return null;
        });
        productionBranch("team/fast", 2, SHA_A, null);

        long started = System.nanoTime();
        List<Map<String, Object>> items = items(service(Duration.ofMillis(200)).repositories(catalog, "BL1", "PROD", null));
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertTrue(elapsed.compareTo(Duration.ofSeconds(2)) < 0, "不应等待超时的仓库：" + elapsed);
        assertEquals("TIMEOUT 等待超过 200 毫秒 仍未核验完成，请单独读取该仓库", items.get(0).get("error"));
        assertEquals(new LinkedHashSet<>(List.of("projectPath", "error")), items.get(0).keySet());
        assertEquals(SHA_A, items.get(1).get("commitSha"));
        assertFalse(items.get(1).containsKey("error"));
    }

    @Test
    void resolvesAtMostEightRepositoriesAtOnce() {
        List<String> paths = IntStream.range(0, 24).mapToObj(index -> "team/r" + index).toList();
        wired("PROD", true, paths);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        when(branches.resolve(eq("BL1"), eq("PROD"), eq(true), anyString(), isNull(), isNull())).thenAnswer(inv -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            Thread.sleep(40);
            active.decrementAndGet();
            return new RepositoryBranchResolver.Selection("main", "PRODUCTION_DEFAULT", null);
        });
        when(gitlab.resolve(any(), anyString(), anyString()))
                .thenAnswer(inv -> target(inv.getArgument(1), 1));
        when(gitlab.branch(any(), eq("main"))).thenReturn(new AgentGitLabClient.Branch("main", SHA_A, false, true));

        List<Map<String, Object>> items = items(service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "PROD", null));

        assertEquals(24, items.size());
        assertEquals(paths, items.stream().map(item -> item.get("projectPath")).toList());
        assertTrue(items.stream().allMatch(item -> SHA_A.equals(item.get("commitSha"))));
        assertTrue(peak.get() <= 8, "并发峰值 " + peak.get());
        assertTrue(peak.get() >= 2, "应当并行解析，并发峰值 " + peak.get());
    }

    @Test
    void keepsTheSectionUnavailableWhenTheRepositoryListCannotBeRead() {
        when(reader.projectPaths("BL1")).thenThrow(new IllegalStateException("REMOTE_UNAVAILABLE 无法核实 GitLab 仓库清单，请检查系统集成。"));

        Map<String, Object> unreachable = service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "PROD", null);

        assertEquals(false, unreachable.get("available"));
        assertEquals("REMOTE_UNAVAILABLE 无法核实 GitLab 仓库清单，请检查系统集成。", unreachable.get("reason"));
        assertEquals(List.of(), unreachable.get("items"));

        org.mockito.Mockito.doThrow(new AccessDeniedException("仓库或环境不存在或无权访问")).when(reader).projectPaths("BL1");

        Map<String, Object> noGroup = service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "PROD", null);

        assertEquals(false, noGroup.get("available"));
        assertEquals("业务线未启用或未登记 GitLab 组，没有可读取的仓库", noGroup.get("reason"));
        verify(branches, never()).resolve(any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
        verify(gitlab, never()).resolve(any(), any(), any());
    }

    @Test
    void namesTheSupportedEnvironmentsWhenTheEnvironmentCannotReadCode() {
        when(reader.projectPaths("BL1")).thenReturn(List.of("team/a"));
        when(reader.productionRead(catalog, "BL1", "UAT")).thenThrow(new AccessDeniedException("仓库或环境不存在或无权访问"));
        when(reader.supportedEnvironments("BL1")).thenReturn(java.util.Optional.of("SIT,PROD"));

        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "UAT", null));

        assertEquals("环境 UAT 不能读取业务线 BL1 的代码仓库，支持的环境：SIT,PROD。请核对环境编码，其余信息可用 get_business_line_context 取。",
                rejected.getMessage());
        verify(branches, never()).resolve(any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
    }

    @Test
    void omitsTheSupportedEnvironmentsWhenTheLineDoesNotConfigureThem() {
        when(reader.projectPaths("BL1")).thenReturn(List.of("team/a"));
        when(reader.productionRead(catalog, "BL1", "UAT")).thenThrow(new AccessDeniedException("仓库或环境不存在或无权访问"));

        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "UAT", null));

        assertEquals("环境 UAT 不能读取业务线 BL1 的代码仓库。请核对环境编码，其余信息可用 get_business_line_context 取。", rejected.getMessage());
    }

    @Test
    void rejectsAProductionBranchThatNoLongerMatchesTheConfiguredPolicy() {
        wired("PROD", true, List.of("team/a"));
        when(branches.resolve("BL1", "PROD", true, "team/a", null, null))
                .thenReturn(new RepositoryBranchResolver.Selection("master", "PRODUCTION_DEFAULT", null));

        Map<String, Object> section = service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "PROD", null);

        // 只有一个仓库且失败了，同样整段不可用；原因后面不加仓库数
        assertEquals(false, section.get("available"));
        assertEquals(new LinkedHashSet<>(List.of("available", "reason", "items")), section.keySet());
        assertEquals("BRANCH_UNRESOLVED GitLab 生产分支策略已变更，请重新读取", section.get("reason"));
        assertEquals(List.of(Map.of("projectPath", "team/a")), section.get("items"));
        verify(gitlab, never()).resolve(any(), any(), any());
    }

    @Test
    void reportsTheReasonOnceWhenEveryRepositoryFailsTheSameWay() {
        wired("TEST", false, List.of("team/a", "team/b", "team/c"));
        // 测试环境不指定需求时，没有测试绑定的仓库都定位不到发布目标
        when(branches.resolve(eq("BL1"), eq("TEST"), eq(false), anyString(), isNull(), isNull()))
                .thenThrow(new IllegalArgumentException("无法唯一定位测试发布目标，请核对业务线、环境、仓库和绑定编号，或指定需求。"));

        Map<String, Object> section = service(Duration.ofSeconds(20)).repositories(catalog, "BL1", "TEST", null);

        assertEquals(false, section.get("available"));
        assertEquals(new LinkedHashSet<>(List.of("available", "reason", "items")), section.keySet());
        assertEquals("BRANCH_UNRESOLVED 无法唯一定位测试发布目标，请核对业务线、环境、仓库和绑定编号，或指定需求。（3 个仓库都是这个原因）",
                section.get("reason"));
        assertEquals(List.of(Map.of("projectPath", "team/a"), Map.of("projectPath", "team/b"), Map.of("projectPath", "team/c")),
                section.get("items"));
        verify(gitlab, never()).resolve(any(), any(), any());
    }

    @Test
    void logScopesExplainWhenLogSearchWouldRefuse() {
        when(scopes.list("BL1", "PROD", true)).thenReturn(List.of(
                scope(1L, "SELECTED", List.of("scf-payment-*"), List.of(
                        new SystemAlertScopeServiceResponse(5L, "支付", "scf-payment", true),
                        new SystemAlertScopeServiceResponse(6L, "支付", "scf-payment-out", false))),
                scope(2L, "ALL", List.of("scf-saps-*"), null)));

        TroubleshootingContextService.LogScopes two = service(Duration.ofSeconds(20)).logScopes("BL1", "PROD");

        assertEquals(2, two.items().size());
        assertEquals(new ArrayList<>(List.of("id", "watchMode", "sourceType", "indexPatterns", "logStreams", "services")),
                new ArrayList<>(two.items().getFirst().keySet()));
        assertEquals(1L, two.items().getFirst().get("id"));
        assertEquals("SELECTED", two.items().getFirst().get("watchMode"));
        // 没传来源的范围就是 ELK（REQ-ac608c0d）。
        assertEquals("ELK", two.items().getFirst().get("sourceType"));
        assertEquals(List.of(), two.items().getFirst().get("logStreams"));
        assertEquals(List.of("scf-payment-*"), two.items().getFirst().get("indexPatterns"));
        assertEquals(List.of(Map.of("subsystemName", "支付", "serviceName", "scf-payment", "enabled", true),
                Map.of("subsystemName", "支付", "serviceName", "scf-payment-out", "enabled", false)),
                two.items().getFirst().get("services"));
        assertEquals(List.of(), two.items().get(1).get("services"));
        assertTrue(two.note().contains("2 个") && two.note().contains("search_business_logs 会拒绝查询"), two.note());

        when(scopes.list("BL1", "PROD", true)).thenReturn(List.of());
        TroubleshootingContextService.LogScopes none = service(Duration.ofSeconds(20)).logScopes("BL1", "PROD");
        assertEquals(List.of(), none.items());
        assertTrue(none.note().contains("search_business_logs 会拒绝查询"), none.note());

        when(scopes.list("BL1", "PROD", true)).thenReturn(List.of(scope(1L, "SELECTED", List.of("scf-payment-*"), List.of())));
        TroubleshootingContextService.LogScopes one = service(Duration.ofSeconds(20)).logScopes("BL1", "PROD");
        assertNull(one.note());
    }

    /** 名称（编码）（REQ-a4dda753）：目录里有名称时，拒绝原因里的业务线写名称加编码。 */
    @Test
    void namesTheBusinessLineAsNameAndCodeWhenTheCatalogKnowsIt() {
        McpResourceCatalog named = new McpResourceCatalog(
                List.of(new BusinessLine("BL1", "测试业务线", null, List.of(), List.of(), true)),
                List.of(), List.of(), List.of(), Map.of(), Map.of());
        when(reader.projectPaths("BL1")).thenReturn(List.of("team/a"));
        when(reader.productionRead(named, "BL1", "UAT")).thenThrow(new AccessDeniedException("仓库或环境不存在或无权访问"));

        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> service(Duration.ofSeconds(20)).repositories(named, "BL1", "UAT", null));

        assertEquals("环境 UAT 不能读取业务线 测试业务线（BL1） 的代码仓库。请核对环境编码，其余信息可用 get_business_line_context 取。",
                rejected.getMessage());
    }
}
