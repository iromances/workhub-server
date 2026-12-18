package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.agent.AgentGitLabClient;
import cn.aslight.workhub.service.intake.GitlabSnapshotService.Snapshot;
import cn.aslight.workhub.service.intake.GitlabSnapshotService.SnapshotException;
import cn.aslight.workhub.service.mcp.McpAuthorizationService;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import cn.aslight.workhub.service.mcp.McpGovernanceConfigService;
import cn.aslight.workhub.service.mcp.McpRepositoryReader;
import cn.aslight.workhub.service.mcp.McpResourceService;
import cn.aslight.workhub.service.mcp.McpRolePolicyService;
import cn.aslight.workhub.service.mcp.McpRuntimeService;
import cn.aslight.workhub.service.mcp.RepositoryBranchResolver;
import cn.aslight.workhub.service.mcp.RepositoryFileService;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import cn.aslight.workhub.service.system.SysConfigService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GitlabSnapshotServiceTest {
    private static final String PROJECT = "group/sub/project";
    private static final String TOKEN = "private-test-token";
    private static final String MASTER = "master";
    private static final String FEATURE = "feature/pay";
    private final ObjectMapper json = new ObjectMapper();
    private final AgentGitLabClient gitlab = new AgentGitLabClient(json);
    private final AtomicInteger checks = new AtomicInteger();
    private final AtomicInteger downloads = new AtomicInteger();
    private final AtomicReference<String> staleOnce = new AtomicReference<>();
    private final Map<String, String> branchShas = new ConcurrentHashMap<>();
    @TempDir Path temp;
    private Path origin;
    private Path development;
    private String first;
    private HttpServer http;
    private String base;
    private GitlabSnapshotService service;
    private volatile boolean rejectProject;

    @BeforeEach
    void setup() throws Exception {
        origin = temp.resolve("origin.git");
        development = Files.createDirectories(temp.resolve("repos").resolve(PROJECT));
        git(temp, "init", "--bare", "-b", MASTER, origin.toString());
        git(development, "init", "-b", MASTER);
        first = push("first");
        git(development, "push", origin.toString(), "HEAD:refs/heads/" + FEATURE);
        branchShas.put(FEATURE, first);
        http = GitlabRepositoryServiceTest.gitlabOverHttp(origin, TOKEN, downloads::incrementAndGet);
        base = "http://127.0.0.1:" + http.getAddress().getPort();
        http.createContext("/api/v4/projects/", exchange -> {
            try (exchange) {
                if (rejectProject || !TOKEN.equals(exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                String path = exchange.getRequestURI().getPath().substring("/api/v4/projects/".length());
                String prefix = "17/repository/branches/";
                byte[] bytes;
                if (path.equals(PROJECT)) {
                    bytes = json.writeValueAsBytes(Map.of("id", 17, "path_with_namespace", PROJECT,
                            "http_url_to_repo", base + "/" + PROJECT + ".git", "web_url", base + "/" + PROJECT, "archived", false));
                } else if (path.startsWith(prefix)) {
                    String branch = path.substring(prefix.length());
                    checks.incrementAndGet();
                    String sha = staleOnce.getAndSet(null);
                    if (sha == null) sha = branchShas.get(branch);
                    if (sha == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    bytes = json.writeValueAsBytes(Map.of("name", branch, "protected", false, "default", MASTER.equals(branch),
                            "commit", Map.of("id", sha)));
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        http.start();
        service = newService();
    }

    private GitlabSnapshotService newService() {
        var configs = mock(SysConfigService.class);
        when(configs.findPlainValues("gitlab.global")).thenReturn(Map.of("webApiUrl", base, "accessToken", TOKEN));
        var dirs = new InstanceDirectories(temp.resolve("repos").toString(), "standards", "docs", "", "test/playbook", "");
        return new GitlabSnapshotService(new GitlabSettingsService(configs, dirs), gitlab, dirs);
    }

    @AfterEach
    void close() {
        if (http != null) http.stop(0);
        gitlab.close();
    }

    @Test
    void employeeToolReadsRemoteMasterAndRejectsMixedRevisionsAfterPush() throws Exception {
        var configs = mock(SysConfigService.class);
        var dirs = new InstanceDirectories(temp.resolve("repos").toString(), "standards", "docs", "", "test/playbook", "");
        var files = new RepositoryFileService("@repositories", dirs, null);
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL1");
        line.setSupportedEnvironments("PROD");
        line.setGitlabGroupName("group");
        line.setEnabled(true);
        when(lines.findAll(null)).thenReturn(List.of(line));
        var resources = mock(McpResourceService.class);
        when(resources.catalog()).thenReturn(new McpCatalogResponse(
                List.of(Map.of("code", "BL1", "name", "测试业务线", "enabled", true, "gitlabGroupName", "group")),
                List.of(Map.of("code", "PROD", "production", true, "enabled", true)), List.of(), List.of(), Map.of(), Map.of()));
        var governance = mock(McpGovernanceConfigService.class);
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(true);
        when(governance.getEntity()).thenReturn(config);
        var tier = McpCallerContext.ClientTier.INTERNAL_CLIENT;
        var roles = mock(McpRolePolicyService.class);
        String tool = "read_repository_text_file";
        when(roles.evaluateForUser(7L, "employee", tier)).thenReturn(new McpRolePolicyService.EffectiveRoleGrant(
                true, List.of(), List.of(), Set.of(tool), false, Set.of("BL1"), true));
        var branches = new RepositoryBranchResolver(new GitlabSettingsService(configs, dirs), null, null, lines,
                null, configs, null, null, json);
        var runtime = new McpRuntimeService(resources, null, null);
        runtime.setRepositoryFileService(files);
        runtime.setRepositoryReader(new McpRepositoryReader(lines, branches, service, files, null));
        runtime.setMcpAuthorizationService(new McpAuthorizationService(governance, roles, new McpCapabilityCatalog()));
        runtime.setMcpExternalOutputMasker(new McpExternalOutputMasker(governance));
        var auth = UsernamePasswordAuthenticationToken.authenticated("employee", null, List.of());
        auth.setDetails(new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT, tier, 7L, "employee",
                "employee", List.of(), List.of(), "test", "test", 1L));
        var request = json.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
        var args = request.putObject("params").put("name", tool).putObject("arguments");
        args.put("businessLineCode", "BL1").put("environmentCode", "PROD").put("projectPath", PROJECT).put("path", "data.txt");
        SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            Files.writeString(development.resolve("data.txt"), "uncommitted");
            var initial = json.readTree(runtime.handle(request.toString())).at("/result/content/0/text").asText();
            assertEquals("first", json.readTree(initial).path("content").asText());
            assertEquals(first, json.readTree(initial).at("/revision/commitSha").asText());
            String next = push("second");
            args.put("expectedSha", first);
            var changed = json.readTree(runtime.handle(request.toString())).path("result");
            assertTrue(changed.path("isError").asBoolean());
            assertTrue(changed.toString().contains("REVISION_CHANGED"));
            assertFalse(changed.toString().contains("second"));
            args.put("expectedSha", next);
            var current = json.readTree(runtime.handle(request.toString())).at("/result/content/0/text").asText();
            assertEquals("second", json.readTree(current).path("content").asText());
            assertEquals(next, json.readTree(current).at("/revision/commitSha").asText());
            assertEquals(3, checks.get());
            assertEquals(2, downloads.get());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void productionBranchMustStillMatchPolicyOnConnectionLookup() {
        var failure = assertThrows(SnapshotException.class, () -> service.withSnapshot(PROJECT, FEATURE, true,
                ignored -> fail("不得用旧生产策略访问新连接")));
        assertEquals("BRANCH_UNRESOLVED", failure.code());
        assertEquals(0, checks.get());
        assertEquals(0, downloads.get());
    }

    @Test
    void checksEachRequestReusesSharesAndTracksForwardAndBackwardRevisions() throws Exception {
        Snapshot initial = read(MASTER, "first");
        assertEquals("CLONED", initial.syncAction());
        assertEquals(first, initial.commitSha());
        assertFalse(Files.exists(initial.root().resolve(".git")));
        Snapshot same = newService().withSnapshot(PROJECT, MASTER, true, snapshot -> snapshot);
        assertEquals("REUSED", same.syncAction());
        assertEquals(initial.root(), same.root());
        assertEquals(initial.syncedAt(), same.syncedAt());
        assertFalse(same.checkedAt().isBefore(initial.checkedAt()));
        assertEquals(initial.root(), read(FEATURE, "first").root());
        assertEquals(3, checks.get());
        assertEquals(1, downloads.get());

        String next = push("second");
        Snapshot second = read(MASTER, "second");
        assertEquals("FETCHED", second.syncAction());
        assertEquals(next, second.commitSha());
        assertNotEquals(initial.root(), second.root());
        assertTrue(Files.exists(initial.root()), "另一个分支仍引用首个提交");
        git(development, "push", "--force", origin.toString(), first + ":refs/heads/master");
        branchShas.put(MASTER, first);
        assertEquals("REUSED", read(MASTER, "first").syncAction());
        assertFalse(Files.exists(second.root()));
        git(development, "push", origin.toString(), "HEAD:refs/heads/master");
        branchShas.put(MASTER, next);
        assertEquals("BUILT", read(MASTER, "second").syncAction());
        assertEquals(6, checks.get());
        assertEquals(2, downloads.get());
    }

    @Test
    void preservesDevelopmentBranchIndexAndLocalChanges() throws Exception {
        git(development, "switch", "-c", "unrelated");
        Files.writeString(development.resolve("data.txt"), "staged");
        git(development, "add", "data.txt");
        Files.writeString(development.resolve("data.txt"), "unsaved");
        Files.writeString(development.resolve("untracked.txt"), "local");
        String status = git(development, "status", "--porcelain");
        String index = git(development, "write-tree");
        Snapshot snapshot = read(MASTER, "first");
        assertFalse(snapshot.root().startsWith(development));
        assertEquals("unrelated", git(development, "branch", "--show-current"));
        assertEquals(status, git(development, "status", "--porcelain"));
        assertEquals(index, git(development, "write-tree"));
        assertEquals("unsaved", Files.readString(development.resolve("data.txt")));
    }

    @Test
    void readersShareOneBuildAndKeepTheirVersionUntilReturning() throws Exception {
        var other = newService();
        var start = new CountDownLatch(1);
        var reading = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            GitlabSnapshotService.Reader<Snapshot> hold = snapshot -> {
                reading.countDown();
                try {
                    if (!release.await(30, TimeUnit.SECONDS)) throw new IOException("读取等待超时");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
                assertEquals("first", Files.readString(snapshot.root().resolve("data.txt")));
                return snapshot;
            };
            var a = pool.submit(() -> { start.await(); return service.withSnapshot(PROJECT, MASTER, true, hold); });
            var b = pool.submit(() -> { start.await(); return other.withSnapshot(PROJECT, MASTER, true, hold); });
            start.countDown();
            try {
                assertTrue(reading.await(15, TimeUnit.SECONDS));
                assertEquals(1, downloads.get());
                push("next");
                assertEquals("FETCHED", read(MASTER, "next").syncAction());
            } finally {
                release.countDown();
            }
            Snapshot firstRead = a.get();
            Snapshot secondRead = b.get();
            assertEquals(firstRead.root(), secondRead.root());
            assertNotEquals(firstRead.syncAction(), secondRead.syncAction());
            assertEquals("REUSED", read(MASTER, "next").syncAction());
            assertFalse(Files.exists(firstRead.root()), "不再引用且已无读者的旧提交可以回收");
        }
    }

    @Test
    void rechecksAfterRaceButNeverAcceptsAnUnverifiedFetch() throws Exception {
        String second = push("next");
        staleOnce.set(first);
        assertEquals(second, read(MASTER, "next").commitSha());
        assertEquals(2, checks.get());
        assertEquals(1, downloads.get(), "再次核验后对象已经存在，不重复下载");

        branchShas.put(MASTER, "a".repeat(40));
        assertFailure("SYNC_FAILED", MASTER);
        assertEquals(4, checks.get(), "最多再核验一次");
        assertEquals(3, downloads.get());
        branchShas.put(MASTER, second);
        assertEquals("REUSED", read(MASTER, "next").syncAction());
    }

    @Test
    void neverFallsBackToCachedCodeOnMissingBranchAuthFailureOrUnavailableRemote() throws Exception {
        read(MASTER, "first");
        branchShas.remove(MASTER);
        assertFailure("BRANCH_NOT_FOUND", MASTER);
        rejectProject = true;
        assertFailure("REMOTE_UNAVAILABLE", FEATURE);
        http.stop(0);
        http = null;
        assertFailure("REMOTE_UNAVAILABLE", FEATURE);
        assertEquals(1, downloads.get());
    }

    @Test
    void rejectsTamperedSnapshotWithoutCallingReader() throws Exception {
        Snapshot original = read(MASTER, "first");
        Files.writeString(original.root().resolve("extra.txt"), "injected");
        assertFailure("SYNC_FAILED", MASTER);
        Files.delete(original.root().resolve("extra.txt"));
        Files.writeString(original.root().resolve("data.txt"), "altered");
        assertFailure("SYNC_FAILED", MASTER);
        assertEquals(1, downloads.get());
    }

    @Test
    void interruptedCleanupDoesNotBlockNewContentAndIsRetried() throws Exception {
        Snapshot old = read(MASTER, "first");
        Path version = old.root().getParent();
        Path lease = version.resolve("lease");
        Files.delete(lease);
        Files.createDirectory(lease); // 模拟无法打开过期版本的锁文件
        push("new");
        assertEquals("FETCHED", read(MASTER, "new").syncAction());
        assertEquals("first", Files.readString(old.root().resolve("data.txt")));
        Files.delete(lease);
        Path retired = Files.createDirectory(version.getParent().getParent().resolve(".retired-test"));
        Files.writeString(retired.resolve("unfinished"), "old");
        read(MASTER, "new");
        assertFalse(Files.exists(retired));
        assertFalse(Files.exists(version));
    }

    @Test
    void refusesInvalidBareDirectoryWithoutDiscoveringAnAncestorRepository() throws Exception {
        git(temp, "init", "-b", "unrelated");
        Snapshot old = read(MASTER, "first");
        Path project = old.root().getParent().getParent().getParent();
        Files.delete(project.resolve("objects.git/HEAD"));
        push("new");
        assertFailure("SYNC_FAILED", MASTER);
        assertEquals(1, downloads.get());
        assertFalse(Files.exists(temp.resolve(".git/FETCH_HEAD")));
    }

    @Test
    void cannotPublishWhenStorageIsUnavailable() throws Exception {
        Files.createFile(temp.resolve(GitlabSnapshotService.CACHE_DIRECTORY));
        assertFailure("SYNC_FAILED", MASTER);
        assertEquals(0, downloads.get());
    }

    @Test
    void interruptedWriterDoesNotEnterCriticalSectionOrPoisonFutureQueries() throws Exception {
        Path root = temp.resolve("store");
        var firstStore = new GitlabSnapshotStore(root, "instance", 17);
        var secondStore = new GitlabSnapshotStore(root, "instance", 17);
        firstStore.write(() -> {
            var error = new AtomicReference<Throwable>();
            var waiter = Thread.ofVirtual().start(() -> {
                try {
                    secondStore.write(() -> fail("锁竞争时不能进入写操作"));
                } catch (Throwable ex) {
                    error.set(ex);
                }
            });
            waiter.interrupt();
            waiter.join(5000);
            assertFalse(waiter.isAlive());
            assertInstanceOf(InterruptedException.class, error.get());
            return null;
        });
        assertEquals("available", secondStore.write(() -> "available"));
    }

    private void assertFailure(String code, String branch) {
        var failure = assertThrows(SnapshotException.class,
                () -> service.withSnapshot(PROJECT, branch, false, snapshot -> fail("失败后禁止访问旧内容")));
        assertEquals(code, failure.code());
        assertFalse(failure.getMessage().contains(TOKEN));
        assertFalse(failure.getMessage().contains(temp.toString()));
    }

    private Snapshot read(String branch, String expected) throws IOException {
        return service.withSnapshot(PROJECT, branch, MASTER.equals(branch), snapshot -> {
            assertEquals(expected, Files.readString(snapshot.root().resolve("data.txt")));
            return snapshot;
        });
    }

    private String push(String content) throws Exception {
        Files.writeString(development.resolve("data.txt"), content);
        git(development, "add", "data.txt");
        git(development, "commit", "-m", content);
        git(development, "push", origin.toString(), MASTER);
        String sha = git(development, "rev-parse", "HEAD");
        branchShas.put(MASTER, sha);
        return sha;
    }

    private String git(Path path, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid"));
        cmd.addAll(List.of(args));
        var process = new ProcessBuilder(cmd).directory(path.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), UTF_8).strip();
        assertEquals(0, process.waitFor(), output);
        return output;
    }
}
