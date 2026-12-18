package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.runtime.HostTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static cn.aslight.workhub.service.intake.KnowledgeArchiveFiles.checked;
import static cn.aslight.workhub.service.intake.KnowledgeArchiveFiles.directory;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 一个项目一把跨进程写锁，准备完成后交给读者版本租约，读取期间不持写锁。
 * JVM 内共用每个锁文件的通道，避免关闭同名文件的其他描述符时丢失 POSIX 锁。
 */
final class GitlabSnapshotStore {
    private static final Logger log = LoggerFactory.getLogger(GitlabSnapshotStore.class);
    private static final Set<Path> WRITERS = ConcurrentHashMap.newKeySet();
    private static final Map<Path, Readers> READERS = new HashMap<>();
    private static final Duration WAIT = Duration.ofSeconds(30);
    private final Path project;
    private final Path heads;
    private final Path versions;

    GitlabSnapshotStore(Path cache, String instanceKey, long projectId) throws IOException {
        Path root = checked(cache, cache.resolve(instanceKey).resolve(Long.toString(projectId)));
        directory(cache, root);
        project = root.toRealPath();
        heads = checked(project, project.resolve("heads"));
        versions = checked(project, project.resolve("versions"));
    }

    Path objects() throws IOException {
        return checked(project, project.resolve("objects.git"));
    }

    Path version(String sha) throws IOException {
        return checked(project, versions.resolve(sha));
    }

    Path stage() throws IOException {
        return Files.createTempDirectory(project, ".prepare-");
    }

    @FunctionalInterface
    interface Operation<T> { T execute() throws Exception; }

    <T> T write(Operation<T> operation) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!WRITERS.add(project)) waitForWriter(deadline);
        try (var channel = FileChannel.open(checked(project, project.resolve("write.lock")),
                StandardOpenOption.WRITE, StandardOpenOption.CREATE, LinkOption.NOFOLLOW_LINKS)) {
            while (channel.tryLock() == null) waitForWriter(deadline);
            directory(project, heads);
            directory(project, versions);
            return operation.execute();
        } finally {
            WRITERS.remove(project);
        }
    }

    private static void waitForWriter(long deadline) throws InterruptedException {
        if (System.nanoTime() >= deadline) {
            throw new GitlabSnapshotService.SnapshotException("SYNC_FAILED", "等待仓库同步超时，请稍后重试");
        }
        Thread.sleep(25);
    }

    /** 仅在持有项目写锁时更新指针。SHA 仍被其他分支或读者使用时保留该目录。 */
    void remember(String branch, String sha) throws Exception {
        String key = KnowledgeArchiveFiles.digest(branch.getBytes(UTF_8));
        Path head = checked(project, heads.resolve(key));
        if (!Files.exists(head) || !sha.equals(Files.readString(head))) {
            // 仅固定各已访问分支的当前提交，旧对象可由 Git 在后续 fetch 时自动整理。
            GitlabRepositoryService.snapshotGit(objects(), null, null, "update-ref", "refs/workhub/" + key, sha)
                    .requireSuccess();
            KnowledgeArchiveFiles.atomicWrite(project, head, sha.getBytes(UTF_8));
        }
        try {
            retireUnused();
        } catch (IOException | java.io.UncheckedIOException ex) {
            log.warn("GitLab 快照回收暂缓，后续读取重试。原因类型={}", ex.getClass().getSimpleName());
        }
    }

    private void retireUnused() throws IOException {
        // 建立快照的写锁仍在本次请求手中。上次进程异常退出遗留的暂存目录也不可能有在途读者。
        try (var pending = Files.newDirectoryStream(project, ".{retired,prepare}-*")) {
            for (var retired : pending) discardQuietly(retired);
        }
        var keep = new HashSet<String>();
        try (var pointers = Files.list(heads)) {
            for (Path pointer : pointers.toList()) {
                keep.add(Files.readString(checked(project, pointer)));
            }
        }
        try (var snapshots = Files.list(versions)) {
            for (Path snapshot : snapshots.toList()) {
                String revision = snapshot.getFileName().toString();
                if (revision.matches("[a-f0-9]{40}([a-f0-9]{24})?") && !keep.contains(revision)
                        && unused(checked(project, snapshot))) {
                    // 项目写锁阻止新租约。先原子移出可见版本，再清理，避免中断后复用删到一半的内容。
                    Path retired = project.resolve(".retired-" + UUID.randomUUID());
                    Files.move(snapshot, retired, StandardCopyOption.ATOMIC_MOVE);
                    discardQuietly(retired);
                }
            }
        }
    }

    /** 锁文件与纯检出树并列，不向 MCP 暴露；只在项目写锁下取得或检查使用权。 */
    private static FileChannel openLease(Path version) throws IOException {
        return FileChannel.open(checked(version, version.resolve("lease")), StandardOpenOption.READ,
                StandardOpenOption.WRITE, StandardOpenOption.CREATE, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean unused(Path version) throws IOException {
        synchronized (READERS) {
            if (READERS.containsKey(version)) return false;
        }
        try (var channel = openLease(version); FileLock exclusive = channel.tryLock()) {
            return exclusive != null;
        }
    }

    static Lease acquire(Path version) throws IOException {
        synchronized (READERS) {
            Readers current = READERS.get(version);
            if (current == null) {
                FileChannel channel = openLease(version);
                try {
                    if (channel.tryLock(0, Long.MAX_VALUE, true) == null) throw new IOException("无法取得快照读锁");
                } catch (IOException | RuntimeException ex) {
                    channel.close();
                    throw ex;
                }
                current = new Readers(channel);
                READERS.put(version, current);
            }
            current.count++;
            return () -> {
                synchronized (READERS) {
                    Readers readers = READERS.get(version);
                    if (--readers.count == 0) READERS.remove(version).channel.close();
                }
            };
        }
    }

    @FunctionalInterface
    interface Lease extends AutoCloseable { @Override void close() throws IOException; }

    private static final class Readers {
        private final FileChannel channel;
        private int count;
        private Readers(FileChannel channel) { this.channel = channel; }
    }

    static void discardQuietly(Path directory) {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (var entries = Files.walk(directory)) {
            for (var path : entries.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (HostTools.windows() && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !Files.isWritable(path)) {
                    path.toFile().setWritable(true);
                }
                Files.deleteIfExists(path);
            }
        } catch (IOException | java.io.UncheckedIOException ex) {
            log.warn("GitLab 临时目录清理暂缓。原因类型={}", ex.getClass().getSimpleName());
        }
    }
}
