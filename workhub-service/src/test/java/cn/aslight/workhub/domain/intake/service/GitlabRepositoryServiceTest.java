package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.project.ProjectDetailResponse;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.system.SysConfigService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GitlabRepositoryServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void chooseBestProject_shouldPreferProjectCodeAndNameMatch() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper()
        );
        ProjectDetailResponse project = new ProjectDetailResponse(
                8L,
                "WCH-PAY",
                "沃橙支付项目",
                "研发",
                "供应链科技",
                "admin",
                "ACTIVE",
                null,
                LocalDateTime.now(),
                LocalDateTime.now()
        );

        GitlabRepositoryService.GitlabProject selected = service.chooseBestProject(
                project,
                List.of(
                        new GitlabRepositoryService.GitlabProject("1", "公共组件", "common", "platform/common", "http://gitlab/common.git", "http://gitlab/common"),
                        new GitlabRepositoryService.GitlabProject("2", "沃橙支付项目", "wch-pay", "supply/wch-pay", "http://gitlab/supply/wch-pay.git", "http://gitlab/supply/wch-pay")
                )
        );

        assertEquals("http://gitlab/supply/wch-pay.git", selected.httpUrlToRepo());
    }

    @Test
    void repositoryDirectoryName_shouldKeepGitlabProjectPathAsIs() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper()
        );
        GitlabRepositoryService.GitlabProject project = new GitlabRepositoryService.GitlabProject(
                "3",
                "Foo Service",
                "foo service (new)",
                "platform/foo service (new)",
                "http://gitlab/platform/foo-service.git",
                "http://gitlab/platform/foo-service"
        );

        assertEquals("foo service (new)", service.repositoryDirectoryName(project, project.httpUrlToRepo()));
    }

    @Test
    void repositoryDirectoryName_shouldKeepInferredRepositoryNameAsIs() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper()
        );
        GitlabRepositoryService.GitlabProject project = new GitlabRepositoryService.GitlabProject(
                "4",
                "Foo Service",
                null,
                "platform/foo service",
                "http://gitlab/platform/foo service.git",
                "http://gitlab/platform/foo service"
        );

        assertEquals("foo service", service.repositoryDirectoryName(project, project.httpUrlToRepo()));
    }

    @Test
    void groupWorkspaceRoot_shouldUseGitlabGroupNameAsDirectoryName() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper(),
                Path.of("/Users/aslight/IDEAWorkspace")
        );

        assertEquals(
                Path.of("/Users/aslight/IDEAWorkspace/ca-assets"),
                service.groupWorkspaceRoot("ca-assets")
        );
    }

    @Test
    void groupWorkspaceRoot_shouldRejectPathTraversal() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper(),
                Path.of("/Users/aslight/IDEAWorkspace")
        );

        assertThrows(IllegalArgumentException.class, () -> service.groupWorkspaceRoot("../outside"));
    }

    @Test
    void repositoryPath_shouldRejectNestedOrParentPath() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper(),
                Path.of("/Users/aslight/IDEAWorkspace")
        );
        Path groupRoot = service.groupWorkspaceRoot("ca-assets");

        assertThrows(IllegalArgumentException.class, () -> service.repositoryPath(groupRoot, "../outside"));
        assertThrows(IllegalArgumentException.class, () -> service.repositoryPath(groupRoot, "subgroup/repository"));
    }

    @Test
    void fetchCommand_shouldUnshallowExistingShallowRepository() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper(),
                Path.of("/Users/aslight/IDEAWorkspace")
        );

        List<String> command = service.fetchCommand(
                Path.of("/Users/aslight/IDEAWorkspace/ca-assets/assets-payment"),
                "token",
                true
        );

        assertTrue(command.contains("--unshallow"));
        assertFalse(command.contains("--depth"));
        assertEquals("origin", command.get(command.size() - 1));
    }

    @Test
    void fetchCommand_shouldUseNormalFetchForCompleteRepository() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper(),
                Path.of("/Users/aslight/IDEAWorkspace")
        );

        List<String> command = service.fetchCommand(
                Path.of("/Users/aslight/IDEAWorkspace/ca-assets/assets-payment"),
                "token",
                false
        );

        assertFalse(command.contains("--unshallow"));
        assertFalse(command.contains("--depth"));
        assertEquals("origin", command.get(command.size() - 1));
    }

    @Test
    void cloneCommand_shouldCloneCompleteRepository() {
        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                mock(BusinessLineMapper.class),
                new ObjectMapper(),
                Path.of("/Users/aslight/IDEAWorkspace")
        );

        List<String> command = service.cloneCommand(
                "http://gitlab/ca-assets/assets-payment.git",
                "token",
                Path.of("/Users/aslight/IDEAWorkspace/ca-assets/assets-payment")
        );

        assertFalse(command.contains("--depth"));
        // 长路径参数写在 clone 后面，git 会把它记进新仓库的配置
        assertEquals(List.of("clone", "-c", "core.longpaths=true", "http://gitlab/ca-assets/assets-payment.git"),
                command.subList(3, 7));
    }

    @Test
    void gitArguments_shouldPassCredentialByEnvironmentAndClearHostCredentialHelpers() {
        GitlabRepositoryService service = new GitlabRepositoryService(null, null, null, tempDir);
        Path repository = tempDir.resolve("scf/scf-saps");

        List<String> clone = GitlabRepositoryService.gitArguments(
                service.cloneCommand("http://gitlab/scf/scf-saps.git", "secret-token", repository));
        List<String> fetch = GitlabRepositoryService.gitArguments(service.fetchCommand(repository, "secret-token", false));

        assertEquals(List.of("-c", "credential.helper=", "-c", "http.followRedirects=false",
                "--config-env=http.extraHeader=WORKHUB_GIT_HTTP_HEADER", "clone"), clone.subList(1, 7));
        assertEquals(List.of("-C", repository.toString(), "-c", "credential.helper=", "-c", "http.followRedirects=false",
                "--config-env=http.extraHeader=WORKHUB_GIT_HTTP_HEADER", "fetch", "origin"), fetch.subList(1, 10));
        assertEquals(List.of("clone", "-c", "core.longpaths=true"), clone.subList(6, 9));
        assertEquals("http.extraHeader=Authorization: Basic "
                        + Base64.getEncoder().encodeToString("oauth2:secret-token".getBytes(StandardCharsets.UTF_8)),
                service.cloneCommand("http://gitlab/scf/scf-saps.git", "secret-token", repository).get(2));
        for (List<String> command : List.of(clone, fetch)) {
            assertTrue(command.stream().noneMatch(argument -> argument.contains("secret-token")));
        }
    }

    @Test
    void updateCurrentBranch_shouldKeepNonConflictingChangesAndRejectConflictingChanges() throws Exception {
        Path origin = tempDir.resolve("origin.git");
        Path source = tempDir.resolve("source");
        Path local = tempDir.resolve("local");
        git(tempDir, "init", "--bare", origin.toString());
        git(tempDir, "clone", origin.toString(), source.toString());
        git(source, "config", "user.name", "WorkHub Test");
        git(source, "config", "user.email", "workhub-test@example.com");
        Files.writeString(source.resolve("shared.txt"), "base\n");
        git(source, "add", "shared.txt");
        git(source, "commit", "-m", "base");
        git(source, "push", "-u", "origin", "HEAD");
        git(tempDir, "clone", origin.toString(), local.toString());

        Files.writeString(local.resolve("local-only.txt"), "local change\n");
        Files.writeString(source.resolve("remote-only.txt"), "remote change\n");
        git(source, "add", "remote-only.txt");
        git(source, "commit", "-m", "remote non-conflicting change");
        git(source, "push");
        git(local, "fetch", "origin");

        GitlabRepositoryService service = new GitlabRepositoryService(null, null, null, tempDir);
        service.updateCurrentBranch(local);

        assertEquals(git(source, "rev-parse", "HEAD"), git(local, "rev-parse", "HEAD"));
        assertEquals("local change\n", Files.readString(local.resolve("local-only.txt")));
        assertFalse(Files.exists(local.resolve(".git/MERGE_HEAD")));

        Files.writeString(local.resolve("shared.txt"), "local conflicting change\n");
        Files.writeString(source.resolve("shared.txt"), "remote conflicting change\n");
        git(source, "add", "shared.txt");
        git(source, "commit", "-m", "remote conflicting change");
        git(source, "push");
        git(local, "fetch", "origin");
        String headBeforeConflict = git(local, "rev-parse", "HEAD");

        assertThrows(IllegalStateException.class, () -> service.updateCurrentBranch(local));
        assertEquals(headBeforeConflict, git(local, "rev-parse", "HEAD"));
        assertEquals("local conflicting change\n", Files.readString(local.resolve("shared.txt")));
        assertFalse(Files.exists(local.resolve(".git/MERGE_HEAD")));
    }

    @Test
    void findGitlabGroupName_shouldResolveBusinessLineCode() throws Exception {
        BusinessLineMapper businessLineMapper = mock(BusinessLineMapper.class);
        BusinessLineEntity businessLine = new BusinessLineEntity();
        businessLine.setBusinessLineCode("BL000003");
        businessLine.setBusinessLineName("嘉泰资产平台");
        businessLine.setGitlabGroupName("th-jiatai-amp");
        businessLine.setEnabled(true);
        when(businessLineMapper.findByCode("BL000003")).thenReturn(businessLine);

        GitlabRepositoryService service = new GitlabRepositoryService(
                mock(SysConfigService.class),
                businessLineMapper,
                new ObjectMapper()
        );

        Method method = GitlabRepositoryService.class.getDeclaredMethod("findGitlabGroupName", String.class);
        method.setAccessible(true);

        assertEquals("th-jiatai-amp", method.invoke(service, "BL000003"));
    }

    @Test
    void freezesBothSubgroupsAtSelectedRevisionsAndKeepsUncommittedMaterials() throws Exception {
        Path cache = Files.createDirectories(tempDir.resolve("含 空格/repos"));
        var service = new GitlabRepositoryService(mock(SysConfigService.class), mock(BusinessLineMapper.class),
                new ObjectMapper(), cache);
        var sources = new ArrayList<GitlabRepositoryService.GitlabRepository>();
        for (String name : List.of("一组", "二组")) {
            Path source = Files.createDirectories(cache.resolve("company").resolve(name).resolve("api"));
            git(source, "init", "-b", "master");
            commit(source, name + " master", "master");
            git(source, "update-ref", "refs/remotes/origin/master", "HEAD");
            git(source, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/master");
            commit(source, name, "test");
            git(source, "update-ref", "refs/remotes/origin/test", "HEAD");
            Files.writeString(source.resolve("version.txt"), "未提交材料");
            sources.add(new GitlabRepositoryService.GitlabRepository("https://example.invalid/" + name, source));
        }
        var group = new GitlabRepositoryService.GitlabRepositoryBundle("company", cache.resolve("company"), sources);
        var snapshot = service.snapshot(group, "test");
        assertEquals(snapshot, service.snapshot(group, "test"));
        for (var repo : snapshot.repositories()) {
            assertEquals(repo.localPath().getParent().getFileName().toString(), Files.readString(repo.localPath().resolve("version.txt")));
            assertEquals(repo.commit(), git(repo.localPath(), "rev-parse", "HEAD"));
        }
        assertEquals("未提交材料", Files.readString(sources.getFirst().localPath().resolve("version.txt")));

        // 分支只推到一个仓库：有分支的取分支，没有的取最新 master
        Path first = sources.getFirst().localPath();
        commit(first, "部分分支版本", "partial");
        git(first, "update-ref", "refs/remotes/origin/partial", "HEAD");
        Files.writeString(first.resolve("version.txt"), "未提交材料");
        var partial = service.snapshot(group, "partial");
        assertEquals(List.of("部分分支版本", "二组 master"), versions(partial));
        assertEquals(List.of(git(first, "rev-parse", "refs/remotes/origin/partial"),
                git(sources.get(1).localPath(), "rev-parse", "refs/remotes/origin/master")), commits(partial));

        // 所有仓库都没有这条分支：每个仓库取最新 master
        assertEquals(List.of("一组 master", "二组 master"), versions(service.snapshot(group, "missing")));
    }

    @Test
    void fallsBackToRemoteDefaultBranchWhenRepositoryHasNoMaster() throws Exception {
        Path cache = Files.createDirectories(tempDir.resolve("repos"));
        var service = new GitlabRepositoryService(mock(SysConfigService.class), mock(BusinessLineMapper.class),
                new ObjectMapper(), cache);
        Path source = Files.createDirectories(cache.resolve("company").resolve("一组").resolve("api"));
        git(source, "init", "-b", "develop");
        commit(source, "develop 版本", "develop");
        git(source, "update-ref", "refs/remotes/origin/develop", "HEAD");
        git(source, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/develop");
        // 名字更长的下级分支不算有 missing 这条分支
        git(source, "update-ref", "refs/remotes/origin/missing/nested", "HEAD");
        var group = new GitlabRepositoryService.GitlabRepositoryBundle("company", cache.resolve("company"),
                List.of(new GitlabRepositoryService.GitlabRepository("https://example.invalid/一组", source)));

        var snapshot = service.snapshot(group, "missing");
        assertEquals(List.of("develop 版本"), versions(snapshot));
        assertEquals(snapshot, service.snapshot(group, null));
    }

    @Test
    void namesRepositoryAndBranchWhenSnapshotCannotResolveVersion() throws Exception {
        Path cache = Files.createDirectories(tempDir.resolve("repos"));
        var service = new GitlabRepositoryService(mock(SysConfigService.class), mock(BusinessLineMapper.class),
                new ObjectMapper(), cache);
        Path source = Files.createDirectories(cache.resolve("company").resolve("一组").resolve("api"));
        git(source, "init", "-b", "develop");
        commit(source, "版本", "develop");
        git(source, "update-ref", "refs/remotes/origin/dev", "HEAD");
        var group = new GitlabRepositoryService.GitlabRepositoryBundle("company", cache.resolve("company"),
                List.of(new GitlabRepositoryService.GitlabRepository("https://example.invalid/一组", source)));

        var missing = assertThrows(IllegalStateException.class, () -> service.snapshot(group, "missing"));
        assertTrue(missing.getMessage().startsWith(
                "无法创建只读分析快照，分支：missing，仓库 company/一组/api：没有远端分支 missing，也没有 master，远端默认分支也读取失败"),
                missing.getMessage());
        var invalid = assertThrows(IllegalStateException.class, () -> service.snapshot(group, "bad..name"));
        assertTrue(invalid.getMessage().contains("研发分支名不合法：bad..name"), invalid.getMessage());
    }

    @Test
    void removesReadOnlyFilesWhenCleaningStagingDirectory() throws Exception {
        var service = new GitlabRepositoryService(mock(SysConfigService.class), mock(BusinessLineMapper.class),
                new ObjectMapper(), tempDir);
        Path staging = Files.createDirectories(tempDir.resolve("staging/scf/api/.git/objects/pack"));
        // git 把 pack 文件设成只读
        Path pack = Files.writeString(staging.resolve("pack-abc.pack"), "pack");
        Path source = Files.writeString(tempDir.resolve("staging/scf/api/version.txt"), "版本");
        try {
            assertTrue(pack.toFile().setReadOnly());
            assertTrue(source.toFile().setReadOnly());

            service.removeStaging(tempDir.resolve("staging"));

            assertFalse(Files.exists(tempDir.resolve("staging")));
        } finally {
            pack.toFile().setWritable(true);
            source.toFile().setWritable(true);
        }
    }

    @Test
    void waitsUntilStagingDirectoryIsReleasedBeforePublishingSnapshot() throws Exception {
        var service = new GitlabRepositoryService(mock(SysConfigService.class), mock(BusinessLineMapper.class),
                new ObjectMapper(), tempDir);
        Path root = Files.createDirectories(tempDir.resolve(".workhub-analysis"));
        Path staging = Files.createDirectories(root.resolve(".snapshot-test"));
        Path file = Files.writeString(staging.resolve("version.txt"), "版本");
        Path version = root.resolve("abc123");
        // Windows 上目录里有文件被打开时改不了名；1.5 秒后关闭，模拟杀毒软件、索引服务读完刚检出的文件
        var holder = Thread.ofVirtual().start(() -> {
            // 只以写方式打开、不清空文件
            try (var open = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
                Thread.sleep(1500);
            } catch (Exception ignored) { /* 只负责占住文件 */ }
        });

        service.moveStaging(staging, version);

        holder.join();
        assertFalse(Files.exists(staging));
        assertEquals("版本", Files.readString(version.resolve("version.txt")));
    }

    @Test
    void readsRemoteStandardsFromOneCommitAndKeepsManualOverrides() throws Exception {
        var config = mock(SysConfigService.class);
        var http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        String sha = "f".repeat(40);
        http.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String text = path.contains("/commits/") ? "{\"id\":\"" + sha + "\"}"
                    : path.endsWith("/流程.md/raw") ? "远端流程" : path.endsWith("/design.md/raw") ? "远端模板" : null;
            byte[] bytes = text == null ? new byte[0] : text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(text == null ? 404 : 200, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        http.start();
        try {
            when(config.findPlainValues("gitlab.global")).thenReturn(Map.of(
                    "webApiUrl", "http://127.0.0.1:" + http.getAddress().getPort(), "accessToken", "test"));
            var service = new GitlabRepositoryService(config, mock(BusinessLineMapper.class), new ObjectMapper(), tempDir);
            var synced = service.syncStandards(tempDir, "company/policy", "release/v1", "docs/研发规范/SDD");
            var knowledge = new ProjectKnowledgeBaseService(config, null, new ObjectMapper(),
                    mock(org.springframework.transaction.PlatformTransactionManager.class));
            Path override = tempDir.resolve("研发规范/SDD/design.md");
            Files.createDirectories(override.getParent());
            Files.writeString(override, "本地模板 V1");
            String first = knowledge.readSddSnapshot(tempDir, synced);
            Files.writeString(override, "本地模板 V2");
            assertTrue(first.contains("远端流程") && first.contains("本地模板 V1"));
            assertFalse(first.contains("远端模板"));
            assertTrue(knowledge.readSddSnapshot(tempDir, synced).contains("本地模板 V2"));
            assertEquals("远端模板", Files.readString(synced.resolve("design.md")));
        } finally {
            http.stop(0);
        }
    }

    @Test
    void ensureCheckout_shouldCloneWhenOnlyBasicAuthIsAccepted() throws Exception {
        Path source = pushInitialCommit();
        HttpServer gitlab = gitlabOverHttp(tempDir.resolve("origin.git"), "expected-token");
        gitlab.start();
        try {
            GitlabRepositoryService service = serviceOver(gitlab, "expected-token");

            Path checkout = service.ensureCheckout("scf/scf-saps");

            assertEquals(git(source, "rev-parse", "HEAD"), git(checkout, "rev-parse", "HEAD"));
            String config = Files.readString(checkout.resolve(".git/config"));
            assertFalse(config.contains("expected-token"));
            assertFalse(config.contains("Authorization"));
        } finally {
            gitlab.stop(0);
        }
    }

    @Test
    void ensureCheckout_shouldReportRejectedCredentialWithoutLeavingStagingDirectory() throws Exception {
        pushInitialCommit();
        HttpServer gitlab = gitlabOverHttp(tempDir.resolve("origin.git"), "expected-token");
        gitlab.start();
        try {
            GitlabRepositoryService service = serviceOver(gitlab, "expired-token");

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> service.ensureCheckout("scf/scf-saps"));

            assertTrue(failure.getMessage().contains("GitLab 认证失败"));
            assertTrue(failure.getMessage().contains("gitlab.global.accessToken"));
            try (var entries = Files.list(tempDir.resolve("repos/scf"))) {
                assertEquals(0, entries.count());
            }
        } finally {
            gitlab.stop(0);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void ensureCheckout_shouldCloneAndUpdateRepositoryWithLongPaths() throws Exception {
        // 克隆先进临时目录 .workhub-clone-<20 位数字>，它比正式目录深 27 个字符：
        // 让文件在临时目录里是 265 个字符（超过上限 259），在正式目录里是 238 个字符
        Path source = pushInitialCommit();
        String staged = longFileInside(tempDir.resolve("repos/scf/.workhub-clone-00000000000000000000"), 265);
        commitLongFile(source, staged, "long");
        HttpServer gitlab = gitlabOverHttp(tempDir.resolve("origin.git"), "expected-token");
        gitlab.start();
        try {
            GitlabRepositoryService service = serviceOver(gitlab, "expected-token");

            Path checkout = service.ensureCheckout("scf/scf-saps");

            // 检出可能按 core.autocrlf 换行，比较时去掉行尾
            assertEquals("long", Files.readString(checkout.resolve(staged)).strip());
            assertEquals("true", git(checkout, "config", "core.longpaths"));
            try (var entries = Files.list(tempDir.resolve("repos/scf"))) {
                assertEquals(List.of("scf-saps"), entries.map(path -> path.getFileName().toString()).toList());
            }

            // 之后仓库里来了更长的文件：业务线仓库每次同步都会 fetch 加 merge --ff-only，靠克隆时记进配置的长路径设置
            String longer = longFileInside(checkout, 280);
            commitLongFile(source, longer, "longer");
            serviceOver(gitlab, "expected-token").resolveAndFetch("BL000001");

            assertEquals("longer", Files.readString(checkout.resolve(longer)).strip());
        } finally {
            gitlab.stop(0);
        }
    }

    @Test
    void globalTokenIsOnlyInheritedInsideTheConfiguredInstanceRoot() throws Exception {
        Path source = pushInitialCommit();
        HttpServer gitlab = gitlabOverHttp(tempDir.resolve("origin.git"), "global-test-token");
        gitlab.start();
        try {
            var configs = mock(SysConfigService.class);
            var lines = mock(BusinessLineMapper.class);
            var line = new BusinessLineEntity();
            line.setEnabled(true);
            line.setGitlabGroupName("scf");
            when(lines.findByCode("BL000001")).thenReturn(line);
            String host = "127.0.0.1:" + gitlab.getAddress().getPort();
            String instance = "http://" + host + "/gitlab";
            String repo = "/scf/scf-saps.git";
            when(configs.findPlainValues("gitlab.global"))
                    .thenReturn(Map.of("webApiUrl", instance, "accessToken", "global-test-token"));
            var service = new GitlabRepositoryService(configs, lines, new ObjectMapper(), tempDir.resolve("repos"));
            for (String invalid : List.of(
                    "http://127.0.0.1:1/gitlab" + repo, "https://" + host + "/gitlab" + repo,
                    "http://user@" + host + "/gitlab" + repo, "http://" + host + repo,
                    instance + "-old" + repo, instance + "/.." + repo, instance + "/%2e%2e" + repo,
                    instance + repo + "?other=1", instance + repo + "#other")) {
                when(configs.findPlainValue("gitlab.BL000001", "repoUrl")).thenReturn(invalid);
                var failure = assertThrows(IllegalArgumentException.class, () -> service.resolveAndFetch("BL000001"));
                assertTrue(failure.getMessage().contains("业务线令牌"));
                assertFalse(failure.getMessage().contains("global-test-token"));
            }
            when(configs.findPlainValue("gitlab.BL000001", "repoUrl")).thenReturn(instance + repo);
            Path local = service.resolveAndFetch("BL000001").localPath();
            assertEquals(git(source, "rev-parse", "HEAD"), git(local, "rev-parse", "HEAD"));
        } finally {
            gitlab.stop(0);
        }
    }

    @Test
    void resolveAndFetch_shouldUpdateExistingCheckoutWhenOnlyBasicAuthIsAccepted() throws Exception {
        Path source = pushInitialCommit();
        HttpServer gitlab = gitlabOverHttp(tempDir.resolve("origin.git"), "expected-token");
        gitlab.start();
        try {
            Path checkout = serviceOver(gitlab, "expected-token").ensureCheckout("scf/scf-saps");
            Files.writeString(source.resolve("README.md"), "second\n");
            git(source, "commit", "-am", "second");
            git(source, "push", tempDir.resolve("origin.git").toString(), "main");

            serviceOver(gitlab, "expected-token").resolveAndFetch("BL000001");

            assertEquals(git(source, "rev-parse", "HEAD"), git(checkout, "rev-parse", "HEAD"));
        } finally {
            gitlab.stop(0);
        }
    }

    @Test
    void resolveAndFetch_shouldNotConsultCredentialHelpersWhenFetchIsRejected() throws Exception {
        Path source = pushInitialCommit();
        HttpServer gitlab = gitlabOverHttp(tempDir.resolve("origin.git"), "expected-token");
        gitlab.start();
        try {
            Path checkout = serviceOver(gitlab, "expected-token").ensureCheckout("scf/scf-saps");
            Path consulted = tempDir.resolve("credential-helper-consulted");
            git(checkout, "config", "credential.helper",
                    "!echo consulted > \"" + consulted.toString().replace('\\', '/') + "\"");

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> serviceOver(gitlab, "expired-token").resolveAndFetch("BL000001"));

            assertTrue(failure.getMessage().contains("GitLab 认证失败"));
            assertFalse(Files.exists(consulted));
            assertEquals(git(source, "rev-parse", "HEAD"), git(checkout, "rev-parse", "HEAD"));
            // 对照：不经过平台时，同一条凭据助手会被 git 调用。
            Path emptyGlobalConfig = tempDir.resolve("empty-gitconfig");
            Files.createFile(emptyGlobalConfig);
            ProcessBuilder control = new ProcessBuilder("git", "-C", checkout.toString(), "ls-remote",
                    "http://127.0.0.1:" + gitlab.getAddress().getPort() + "/scf/scf-saps.git")
                    .redirectErrorStream(true);
            control.environment().put("GIT_TERMINAL_PROMPT", "0");
            control.environment().put("GIT_CONFIG_NOSYSTEM", "1");
            control.environment().put("GIT_CONFIG_GLOBAL", emptyGlobalConfig.toString());
            Process process = control.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertNotEquals(0, process.waitFor(), output);
            assertTrue(Files.exists(consulted));
        } finally {
            gitlab.stop(0);
        }
    }

    /** 建一个带一次提交的裸仓库，返回提交所在的工作副本。 */
    private Path pushInitialCommit() throws Exception {
        Path origin = tempDir.resolve("origin.git");
        Path source = tempDir.resolve("source");
        git(tempDir, "init", "--bare", "-b", "main", origin.toString());
        git(tempDir, "init", "-b", "main", source.toString());
        git(source, "config", "user.name", "WorkHub Test");
        git(source, "config", "user.email", "workhub-test@example.com");
        Files.writeString(source.resolve("README.md"), "base\n");
        git(source, "add", "README.md");
        git(source, "commit", "-m", "base");
        git(source, "push", origin.toString(), "main");
        return source;
    }

    /** 一个相对路径：放在 base 目录下时，完整路径正好 length 个字符（用几层很长的目录名拼出来）。 */
    private static String longFileInside(Path base, int length) {
        String file = "long.txt";
        int directories = length - file.length() - base.toString().length() - 1;
        assertTrue(directories >= 2, "临时目录太长，构造不出这个长度的路径");
        var relative = new StringBuilder();
        while (directories > 0) {
            int name = Math.min(100, directories - 1);
            relative.append("d".repeat(name)).append('/');
            directories -= name + 1;
        }
        return relative + file;
    }

    /** 在工作副本里加一个提交，只含这一个文件，并推到仿 GitLab。 */
    private void commitLongFile(Path source, String relative, String content) throws Exception {
        Files.createDirectories(source.resolve(relative).getParent());
        Files.writeString(source.resolve(relative), content + "\n");
        git(source, "-c", "core.longpaths=true", "add", "-A");
        git(source, "-c", "core.longpaths=true", "commit", "-m", content);
        git(source, "-c", "core.longpaths=true", "push", tempDir.resolve("origin.git").toString(), "main");
    }

    /** 仿 GitLab 的 Git over HTTP：只接受 Basic 认证，其余请求返回 401，与真实 GitLab 一致。 */
    private static HttpServer gitlabOverHttp(Path origin, String accessToken) throws Exception {
        return gitlabOverHttp(origin, accessToken, () -> {});
    }

    static HttpServer gitlabOverHttp(Path origin, String accessToken, Runnable onAdvertisement) throws Exception {
        String expected = "Basic " + Base64.getEncoder().encodeToString(("oauth2:" + accessToken).getBytes(StandardCharsets.UTF_8));
        HttpServer server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean advertisement = exchange.getRequestURI().getPath().endsWith("/info/refs");
                if (advertisement) onAdvertisement.run();
                if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"GitLab\"");
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                List<String> command = new ArrayList<>(List.of("git", "upload-pack", "--stateless-rpc"));
                if (advertisement) command.add("--advertise-refs");
                command.add(origin.toString());
                Process uploadPack = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                try (var response = exchange.getResponseBody()) {
                    if (!advertisement) {
                        try (var request = exchange.getRequestBody(); var input = uploadPack.getOutputStream()) {
                            request.transferTo(input);
                        }
                    }
                    exchange.getResponseHeaders().add("Content-Type", advertisement
                            ? "application/x-git-upload-pack-advertisement"
                            : "application/x-git-upload-pack-result");
                    exchange.sendResponseHeaders(200, 0);
                    if (advertisement) response.write("001e# service=git-upload-pack\n0000".getBytes(StandardCharsets.US_ASCII));
                    uploadPack.getInputStream().transferTo(response);
                }
                uploadPack.onExit().join();
            }
        });
        return server;
    }

    /** 业务线 BL000001 绑定仿 GitLab 上的 scf/scf-saps，全局配置指向同一个仿 GitLab。 */
    private GitlabRepositoryService serviceOver(HttpServer gitlab, String accessToken) {
        String webApiUrl = "http://127.0.0.1:" + gitlab.getAddress().getPort();
        SysConfigService config = mock(SysConfigService.class);
        BusinessLineEntity businessLine = new BusinessLineEntity();
        businessLine.setBusinessLineCode("BL000001");
        businessLine.setEnabled(true);
        businessLine.setGitlabGroupName("scf");
        BusinessLineMapper businessLines = mock(BusinessLineMapper.class);
        when(businessLines.findByCode("BL000001")).thenReturn(businessLine);
        when(config.findPlainValue("gitlab.BL000001", "repoUrl")).thenReturn(webApiUrl + "/scf/scf-saps.git");
        when(config.findPlainValue("gitlab.BL000001", "accessToken")).thenReturn(accessToken);
        when(config.findPlainValues("gitlab.global")).thenReturn(Map.of("webApiUrl", webApiUrl, "accessToken", accessToken));
        return new GitlabRepositoryService(config, businessLines, new ObjectMapper(), tempDir.resolve("repos"));
    }

    private String git(Path workingDirectory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command)
                .directory(workingDirectory.toFile())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes()).trim();
        assertEquals(0, process.waitFor(), output);
        return output;
    }

    private void commit(Path repository, String content, String message) throws Exception {
        Files.writeString(repository.resolve("version.txt"), content);
        git(repository, "add", "version.txt");
        git(repository, "-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-m", message);
    }

    private List<String> versions(GitlabRepositoryService.GitlabRepositoryBundle bundle) throws Exception {
        var versions = new ArrayList<String>();
        for (var repo : bundle.repositories()) versions.add(Files.readString(repo.localPath().resolve("version.txt")));
        return versions;
    }

    private List<String> commits(GitlabRepositoryService.GitlabRepositoryBundle bundle) {
        return bundle.repositories().stream().map(GitlabRepositoryService.GitlabRepository::commit).toList();
    }
}
