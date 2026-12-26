package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentMemoryData.Operation;
import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.service.runtime.PrivateFiles;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static cn.aslight.workhub.service.agent.AgentMemoryException.unavailable;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * 活动节点在共享目录持有一个随机校验文件的排他锁。其他节点须读到同一随机内容，
 * 并观察到持有者的文件锁。整盘复制可以复制文件，不能复制活锁。
 * 持有者定期续期。进程退出主动注销，崩溃后等待 90 秒且原校验文件仍匹配才能接管；
 * 校验文件不在本存储时无法互读，登记超过 90 秒无人续期同样按过期回收，再走登记时的标识和清单校验。
 */
final class AgentMemoryStorageProbe implements AutoCloseable {
    private static final int NONCE_LENGTH = 36;
    // Windows 的强制锁按请求的缓冲范围检查，JDK 整读 36 字节也可能请求 8192 字节。
    // 在文件末尾之外单独保留锁位，所有探测者锁同一字节，不改变证明文件长度。
    private static final long WINDOWS_LOCK_POSITION = 1024 * 1024;
    private record Held(String id, Path file, Object fileKey, FileChannel channel, FileLock lock) {}
    // POSIX 关闭同一进程内指向同一文件的另一描述符可能解除文件锁，进程内复用原描述符。
    private static final Map<String, Held> LOCAL = new ConcurrentHashMap<>();
    private final AgentMapper mapper;
    private final Path root;
    private final Path folder;
    private Held held;

    AgentMemoryStorageProbe(AgentMapper mapper, Path root) {
        this.mapper = mapper;
        this.root = root;
        folder = root.resolve(".memory-store");
    }

    String identity(boolean create) {
        Path identity = checked(root, folder.resolve(".identity"));
        if (create && Files.notExists(identity, NOFOLLOW_LINKS)) initialize(identity);
        String value = utf8(read(root, identity, 64));
        if (value.length() != 36) throw unavailable();
        verify(key(value));
        return value;
    }

    private void initialize(Path identity) {
        synchronized (AgentMemoryStorageProbe.class) {
            if (Files.exists(identity, NOFOLLOW_LINKS)) return;
            directory(root, folder);
            Path lock = checked(root, folder.resolve(".initialize"));
            try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                 var ignored = channel.lock()) {
                if (Files.exists(identity, NOFOLLOW_LINKS)) return;
                if (mapper.storageProbe() != null || !mapper.committedMemoryStores().isEmpty()) throw unavailable();
                Path pending = folder.resolve(".identity-" + id());
                PrivateFiles.writeNew(pending, bytes(id()));
                Files.move(pending, identity, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw unavailable();
            }
        }
    }

    private synchronized void verify(String store) {
        try {
            for (int retry = 0; retry < 3; retry++) {
                Operation probe = mapper.storageProbe();
                if (held != null && (probe == null || !probe.operationId().equals(held.id()))) release();
                if (probe == null) {
                    if (register(store)) return;
                    continue;
                }
                if (!store.equals(probe.versionId())) throw unavailable();
                Path file = checked(root, folder.resolve(".proof-" + key(probe.operationId())));
                // 换到另一块磁盘后看不到原持有者的校验文件：登记 90 秒无人续期才算持有者已退出，按过期回收。
                if (Files.notExists(file, NOFOLLOW_LINKS)) {
                    if (renewedRecently(probe)) throw unavailable();
                    mapper.expireStorageProbe(probe);
                    continue;
                }
                if (!active(probe, file)) {
                    if (renewedRecently(probe)) throw unavailable();
                    if (mapper.expireStorageProbe(probe) == 1) Files.deleteIfExists(file);
                    continue;
                }
                return;
            }
        } catch (IOException | OverlappingFileLockException ex) {
            throw unavailable();
        }
        throw unavailable();
    }

    /** 持有者每 15 秒续期，数据库时间距上次续期不满 90 秒即认为它还在。 */
    private boolean renewedRecently(Operation probe) {
        return mapper.memoryDatabaseTime().isBefore(probe.createdAt().plusSeconds(90));
    }

    /**
     * 核验没通过时的存储状态，只用来写服务端日志：只有固定词和计数，不含路径、条目名称和正文。
     * 自身取不到时如实写出，不抛出。
     */
    String state() {
        try {
            StringBuilder state = new StringBuilder("标识=");
            Path identity = checked(root, folder.resolve(".identity"));
            state.append(Files.isRegularFile(identity, NOFOLLOW_LINKS) ? "存在"
                    : Files.exists(identity, NOFOLLOW_LINKS) ? "异常" : "缺失");
            Operation probe = mapper.storageProbe();
            if (probe == null) {
                state.append("，登记=无");
            } else {
                long age = Math.max(0, Duration.between(probe.createdAt(), mapper.memoryDatabaseTime()).getSeconds());
                Path file = checked(root, folder.resolve(".proof-" + key(probe.operationId())));
                state.append("，登记=").append(age < 90 ? "续期中" : "已过期").append('(').append(age).append("秒前)")
                        .append("，凭证文件=").append(Files.isRegularFile(file, NOFOLLOW_LINKS) ? "在本机" : "不在本机");
            }
            var manifests = mapper.publishedMemoryManifests();
            int missing = 0;
            int mismatched = 0;
            for (var manifest : manifests) {
                Path file = folder.resolve(key(manifest.agentId())).resolve("versions")
                        .resolve(key(manifest.versionId())).resolve("manifest.json");
                try {
                    if (!hash(read(root, file, AgentMemoryStore.MAX_MANIFEST)).equals(manifest.manifestSha256())) mismatched++;
                } catch (RuntimeException absent) {
                    missing++;
                }
            }
            return state.append("，正式存储数=").append(mapper.committedMemoryStores().size())
                    .append("，清单总数=").append(manifests.size())
                    .append("，缺失=").append(missing).append("，不符=").append(mismatched).toString();
        } catch (RuntimeException ex) {
            return "未取到(" + ex.getClass().getSimpleName() + ")";
        }
    }

    private static Object fileKey(Path file) throws IOException {
        if (HostTools.windows()) return WindowsAgentFiles.proofKey(file, NONCE_LENGTH);
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() != NONCE_LENGTH || attributes.fileKey() == null) throw unavailable();
        if (file.getFileSystem().supportedFileAttributeViews().contains("unix")
                && ((Number) Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS)).intValue() != 1) throw unavailable();
        return attributes.fileKey();
    }

    private boolean active(Operation probe, Path file) throws IOException {
        var local = LOCAL.get(probe.operationId());
        if (local != null) {
            if (!local.lock().isValid() || !local.fileKey().equals(fileKey(file))
                    || !Files.isSameFile(local.file(), file)) throw unavailable();
            verifyContent(local.channel(), probe);
            return true;
        }
        Object before = fileKey(file);
        try (var channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, NOFOLLOW_LINKS)) {
            verifyContent(channel, probe);
            try (var lock = proofLock(channel)) {
                if (!before.equals(fileKey(file))) throw unavailable();
                return lock == null;
            }
        }
    }

    /** Windows 强制字节区间锁也阻止其他进程读取。只锁随机内容之后的一字节，不扩展文件。 */
    static FileLock proofLock(FileChannel channel) throws IOException {
        return HostTools.windows() ? channel.tryLock(WINDOWS_LOCK_POSITION, 1, false) : channel.tryLock();
    }

    private static void verifyContent(FileChannel channel, Operation probe) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(NONCE_LENGTH);
        if (channel.read(bytes, 0) != NONCE_LENGTH || !hash(bytes.array()).equals(probe.payloadHash())) throw unavailable();
    }

    private boolean register(String store) throws IOException {
        // 进程全部退出后仍必须与已有正式版本属于同一存储，不能让另一块空盘先行登记。
        if (mapper.committedMemoryStores().stream().anyMatch(id -> !store.equals(id))) throw unavailable();
        // 只在选举持锁者时逐一验证已发布清单，防止带有同一标识的过期备份抢占登记。
        for (var manifest : mapper.publishedMemoryManifests()) {
            Path file = folder.resolve(key(manifest.agentId())).resolve("versions")
                    .resolve(key(manifest.versionId())).resolve("manifest.json");
            if (!hash(read(root, file, AgentMemoryStore.MAX_MANIFEST)).equals(manifest.manifestSha256())) throw unavailable();
        }
        String id = id();
        byte[] nonce = bytes(id());
        Path file = checked(root, folder.resolve(".proof-" + id));
        PrivateFiles.writeNew(file, nonce);
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
        try {
            FileLock lock = proofLock(channel);
            if (lock == null) throw unavailable();
            Held candidate = new Held(id, file, fileKey(file), channel, lock);
            LOCAL.put(id, candidate);
            if (mapper.registerStorageProbe(id, hash(nonce), store) != 1) return false;
            held = candidate;
            return true;
        } finally {
            if (held == null) {
                LOCAL.remove(id);
                channel.close();
                Files.deleteIfExists(file);
            }
        }
    }

    private void release() throws IOException {
        Held previous = held;
        held = null;
        LOCAL.remove(previous.id(), previous);
        previous.channel().close();
        Files.deleteIfExists(previous.file());
    }

    /** 只续期已建立的本机凭证。无业务访问的节点不创建目录或数据库记录。 */
    synchronized void renew() {
        if (held == null) return;
        Operation probe = mapper.storageProbe();
        try {
            if (probe == null || !probe.operationId().equals(held.id())) {
                release();
                return;
            }
            if (!active(probe, held.file())) throw unavailable();
            mapper.refreshStorageProbe(held.id());
        } catch (IOException e) {
            throw unavailable();
        }
    }

    @Override public synchronized void close() {
        if (held == null) return;
        boolean deregistered = false;
        try {
            mapper.releaseStorageProbe(held.id());
            deregistered = true;
        } finally {
            try {
                if (deregistered) release();
                else {
                    // 数据库暂不可用时保留随机文件，以便之后核验和接管过期登记。
                    LOCAL.remove(held.id(), held);
                    held.channel().close();
                    held = null;
                }
            } catch (IOException e) { throw unavailable(); }
        }
    }
}
