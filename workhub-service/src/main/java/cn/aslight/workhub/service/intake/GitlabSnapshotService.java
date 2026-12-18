package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.agent.AgentCodePolicy;
import cn.aslight.workhub.service.agent.AgentGitLabClient;
import cn.aslight.workhub.service.agent.AgentGitLabClient.Target;
import cn.aslight.workhub.service.runtime.InstanceDirectories;
import cn.aslight.workhub.service.system.GitlabSettingsService;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;

import static cn.aslight.workhub.service.intake.GitlabRepositoryService.snapshotGit;
import static cn.aslight.workhub.service.intake.KnowledgeArchiveFiles.checked;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 员工查询专用，每次从远端分支核验提交，不依赖开发、交付或需求评估工作区。 */
@Service
public class GitlabSnapshotService {
    public static final String CACHE_DIRECTORY = ".workhub-gitlab-read";
    private final GitlabSettingsService settings;
    private final AgentGitLabClient gitlab;
    private final Path cache;

    public GitlabSnapshotService(GitlabSettingsService settings, AgentGitLabClient gitlab, InstanceDirectories directories) {
        this.settings = settings;
        this.gitlab = gitlab;
        this.cache = directories.repositories.resolveSibling(CACHE_DIRECTORY).toAbsolutePath().normalize();
    }

    @FunctionalInterface
    public interface Reader<T> { T read(Snapshot snapshot) throws IOException; }

    public record Snapshot(Path root, String commitSha, Instant checkedAt, Instant syncedAt, String syncAction) {}

    public static final class SnapshotException extends RuntimeException {
        private final String code;
        public SnapshotException(String code, String message) {
            super(message);
            this.code = code;
        }
        public String code() { return code; }
    }

    private record Revision(String sha, Instant checkedAt) {}
    private record Prepared(Snapshot snapshot, GitlabSnapshotStore.Lease lease) {}

    /** 调用方先核验业务线、项目、环境及工具权限，只可在回调内访问对应提交。 */
    public <T> T withSnapshot(String projectPath, String branch, boolean production, Reader<T> reader) throws IOException {
        AgentCodePolicy.branch(branch);
        Target target = resolve(projectPath, branch, production);
        Prepared prepared;
        try {
            String instance = KnowledgeArchiveFiles.digest(target.baseUri().toString().getBytes(UTF_8));
            var store = new GitlabSnapshotStore(cache, instance, target.projectId());
            prepared = store.write(() -> prepare(store, target, branch));
        } catch (SnapshotException ex) {
            throw ex;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SnapshotException("SYNC_FAILED", "仓库同步中断，请重新读取");
        } catch (Exception ex) {
            throw new SnapshotException("SYNC_FAILED", "仓库同步或完整性检查失败，请检查 Git 权限、存储空间后重试");
        }
        try (var lease = prepared.lease()) {
            return reader.read(prepared.snapshot());
        }
    }

    private Target resolve(String path, String branch, boolean production) {
        try {
            var connection = settings.connection();
            // 配置保存是原子操作，解析后若管理员同时切换了地址与分支，不得将旧分支用于新地址。
            if (production && !branch.equals(connection.productionBranch())) {
                throw new SnapshotException("BRANCH_UNRESOLVED", "GitLab 生产分支策略已变更，请重新读取");
            }
            // resolve 同时验证项目编号、完整命名空间、仓库地址、归档状态，不采用客户端传入的远端地址。
            return gitlab.resolve(URI.create(connection.webApiUrl()), path, connection.accessToken());
        } catch (SnapshotException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new SnapshotException("REMOTE_UNAVAILABLE", "无法核验 GitLab 项目，请检查连接、项目地址和访问权限");
        }
    }

    private Revision check(Target target, String branch) {
        AgentGitLabClient.Branch result;
        try {
            result = gitlab.branch(target, branch);
            if (result != null && (!branch.equals(result.name())
                    || !result.sha().matches("[a-f0-9]{40}([a-f0-9]{24})?"))) throw new IllegalStateException();
        } catch (RuntimeException ex) {
            throw new SnapshotException("REMOTE_UNAVAILABLE", "无法核验 GitLab 远端提交，请检查连接和权限后重试");
        }
        if (result == null) {
            throw new SnapshotException("BRANCH_NOT_FOUND", "仓库 " + target.projectPath() + " 未找到远端分支 " + branch + "，请核对分支来源");
        }
        return new Revision(result.sha(), Instant.now());
    }

    private Prepared prepare(GitlabSnapshotStore store, Target target, String branch) throws Exception {
        Revision revision = check(target, branch);
        Path objects = store.objects();
        boolean first = !Files.exists(objects, LinkOption.NOFOLLOW_LINKS);
        boolean fetched = false;
        for (int attempt = 0; attempt < 2; attempt++) {
            String sha = revision.sha();
            Path version = store.version(sha);
            String action = "REUSED";
            if (!Files.exists(version, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.exists(objects)) initialize(store, objects, sha);
                if (!hasCommit(objects, sha)) {
                    fetched = true;
                    // 按完整分支引用 fetch，避免同名标签。只允许一次因推送竞争产生的重试。
                    var fetch = snapshotGit(objects, null, target.accessToken(), "fetch", "--quiet",
                            "--no-tags", "--depth=1", "--no-recurse-submodules",
                            target.baseUri().resolve(target.projectPath() + ".git").toString(), "refs/heads/" + branch);
                    if (fetch.exitCode() != 0 || !sha.equals(snapshotGit(objects, null, null,
                            "rev-parse", "--verify", "FETCH_HEAD^{commit}").requireSuccess().strip())) {
                        if (attempt == 0) {
                            revision = check(target, branch);
                            if (fetch.exitCode() == 0 || !sha.equals(revision.sha())) continue;
                        }
                        throw new SnapshotException("SYNC_FAILED", "拉取目标分支失败或分支持续变化，请检查权限后重新读取");
                    }
                }
                build(store, objects, version, sha);
                action = first ? "CLONED" : fetched ? "FETCHED" : "BUILT";
            } else {
                verify(objects, version, sha);
            }
            Instant syncedAt = Instant.parse(Files.readString(checked(version, version.resolve("ready"))));
            store.remember(branch, sha);
            var result = new Snapshot(version.resolve("tree"), sha, revision.checkedAt(), syncedAt, action);
            return new Prepared(result, GitlabSnapshotStore.acquire(version));
        }
        throw new SnapshotException("SYNC_FAILED", "远端分支持续变化，请重新读取");
    }

    private void initialize(GitlabSnapshotStore store, Path objects, String sha) throws Exception {
        Path staging = store.stage();
        try {
            String format = sha.length() == 40 ? "sha1" : "sha256";
            snapshotGit(staging, null, null, "init", "--quiet", "--bare", "--template=",
                    "--object-format=" + format).requireSuccess();
            GitlabRepositoryService.publishSnapshot(staging, objects);
        } finally {
            GitlabSnapshotStore.discardQuietly(staging);
        }
    }

    private boolean hasCommit(Path objects, String sha) throws Exception {
        var result = snapshotGit(objects, null, null, "rev-parse", "--verify", "--quiet", "--end-of-options", sha + "^{commit}");
        return result.exitCode() != 1 && sha.equals(result.requireSuccess().strip());
    }

    /** 独立索引和工作树，目录内没有 .git、状态文件或对开发工作区的引用。 */
    private void build(GitlabSnapshotStore store, Path objects, Path version, String sha) throws Exception {
        Path staging = store.stage();
        try {
            Path tree = Files.createDirectory(staging.resolve("tree"));
            Path index = staging.resolve("index");
            snapshotGit(tree, index, null, "--git-dir=" + objects, "--work-tree=" + tree, "read-tree", sha).requireSuccess();
            snapshotGit(tree, index, null, "--git-dir=" + objects, "--work-tree=" + tree,
                    "checkout-index", "--all", "--index").requireSuccess();
            verify(objects, staging, sha);
            Files.writeString(staging.resolve("ready"), Instant.now().toString());
            GitlabRepositoryService.publishSnapshot(staging, version);
        } finally {
            GitlabSnapshotStore.discardQuietly(staging);
        }
    }

    /** 复用时同样检查缺失、修改及额外文件，禁止将损坏的已发布版本当成有效内容。 */
    private void verify(Path objects, Path version, String sha) throws Exception {
        Path tree = checked(version, version.resolve("tree"));
        Path index = checked(version, version.resolve("index"));
        if (!Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("快照不完整");
        }
        snapshotGit(tree, index, null, "--git-dir=" + objects, "--work-tree=" + tree,
                "diff-index", "--quiet", "--no-ext-diff", "--ignore-submodules=all", sha, "--").requireSuccess();
        String additional = snapshotGit(tree, index, null, "--git-dir=" + objects, "--work-tree=" + tree,
                "ls-files", "--others", "--directory", "-z").requireSuccess();
        if (!additional.isEmpty()) throw new IOException("快照包含额外文件");
    }
}
