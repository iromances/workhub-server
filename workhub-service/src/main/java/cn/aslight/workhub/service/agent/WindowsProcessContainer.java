package cn.aslight.workhub.service.agent;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.*;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static cn.aslight.workhub.service.agent.WindowsProcessApi.*;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.*;

/** 每次启动使用全新的低权限 AppContainer。绝不复用已有 profile 或改动安装目录权限。 */
final class WindowsProcessContainer implements AutoCloseable {
    private static final Set<String> WRITABLE = Set.of("work", "home", "storage", "tmp");
    private final String name = "WorkHub." + UUID.randomUUID().toString().replace("-", "");
    private final Path root;
    private MemorySegment sid;
    private MemorySegment systemRead;
    private MemorySegment entry;
    private boolean created;

    WindowsProcessContainer(Path root) {
        this.root = root;
    }

    static void validateRoot(Path root) throws IOException {
        if (!root.isAbsolute() || !root.equals(root.normalize()) || root.getNameCount() < 3
                || !root.getParent().getParent().endsWith(".agent-turns")
                || !root.getFileName().toString().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw new IOException("隔离工位路径无效");
        }
        WindowsAgentFiles.check(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("缺少工位目录");
    }

    void create(Arena arena) throws IOException {
        validateRoot(root);
        var profile = wide(arena, name);
        var result = arena.allocate(ADDRESS);
        systemRead = WindowsRuntimeCapability.registryRead(arena);
        entry = WindowsRuntimeCapability.entry(arena, systemRead);
        int status = CREATE_PROFILE.number(profile, profile, profile, entry, 1, result);
        if (status != 0) throw new IOException("CreateAppContainerProfile HRESULT=" + status);
        created = true;
        sid = result.get(ADDRESS, 0);
        if (sid.address() == 0) throw new IOException("AppContainer 缺少身份");
        grant(arena);
    }

    void checkToken(Arena arena, MemorySegment process) throws IOException {
        var token = openToken(arena, process);
        try {
            if (tokenInfo(arena, token, 29).get(JAVA_INT, 0) != 1 // TokenIsAppContainer
                    || !WindowsRuntimeCapability.matches(tokenInfo(arena, token, 30), systemRead) // TokenCapabilities
                    || EQUAL_SID.number(sid, tokenInfo(arena, token, 31).get(ADDRESS, 0)) == 0) {
                throw new IOException("AppContainer 身份或能力不匹配");
            }
        } finally {
            WindowsProcessApi.close(token);
        }
    }

    /** SECURITY_CAPABILITIES 仅指定当轮 package SID 和 Node 启动需要的注册表读能力。 */
    MemorySegment capabilities(Arena arena) {
        var security = arena.allocate(24, 8);
        security.set(ADDRESS, 0, sid);
        security.set(ADDRESS, 8, entry);
        security.set(JAVA_INT, 16, 1);
        return security;
    }

    private void grant(Arena arena) throws IOException {
        var token = openToken(arena, MemorySegment.ofAddress(-1)); // 当前服务进程
        String owner;
        try {
            owner = sidText(arena, tokenInfo(arena, token, 1).get(ADDRESS, 0));
        } finally {
            WindowsProcessApi.close(token);
        }
        String app = sidText(arena, sid);
        // 根、程序和本轮配置只读。可写目录本身不能被移除，目录里的文件可改名和删除。
        try (var readonly = security(arena, owner, app, false, false);
             var extensions = security(arena, owner, app, false, true);
             var folder = security(arena, owner, app, true, true);
             var writable = security(arena, owner, app, true, false)) {
            WindowsAgentFiles.updateTreeSecurity(root, (relative, handle) -> {
                boolean write = WRITABLE.contains(relative.getName(0).toString()) || relative.startsWith("turn/logs");
                boolean top = relative.getNameCount() == 1 || relative.equals(Path.of("turn/logs"));
                var descriptor = relative.equals(Path.of("runtime/glm")) ? extensions : !write ? readonly : top ? folder : writable;
                descriptor.apply(handle);
            });
        }
    }

    private static Descriptor security(Arena arena, String owner, String app, boolean write, boolean top) throws IOException {
        String dacl = "D:P(A;OICI;FA;;;" + owner + ")(A;OICI;FA;;;SY)";
        if (write) {
            // FILE_GENERIC_READ | WRITE | EXECUTE。仅后代有 DELETE，不授予 WRITE_DAC/WRITE_OWNER。
            dacl += top ? "(A;;0x1201bf;;;" + app + ")(A;OICIIO;0x1301bf;;;" + app + ")"
                    : "(A;OICI;0x1301bf;;;" + app + ")";
            dacl += "S:(ML;OICI;NW;;;LW)";
        } else {
            // 只有本轮程序目录需要对后续创建的扩展包继承只读执行权限。
            dacl += "(A;" + (top ? "OICI" : "") + ";0x1200a9;;;" + app + ")";
        }
        var result = arena.allocate(ADDRESS);
        SECURITY.require(wide(arena, dacl), 1, result, NULL);
        var descriptor = result.get(ADDRESS, 0);
        try {
            return new Descriptor(descriptor, acl(arena, descriptor, GET_DACL),
                    write ? acl(arena, descriptor, GET_SACL) : NULL);
        } catch (IOException ex) {
            FREE_LOCAL.release(descriptor);
            throw ex;
        }
    }

    private static MemorySegment acl(Arena arena, MemorySegment descriptor, Function get) throws IOException {
        var present = arena.allocate(JAVA_INT);
        var pointer = arena.allocate(ADDRESS);
        get.require(descriptor, present, pointer, arena.allocate(JAVA_INT));
        if (present.get(JAVA_INT, 0) == 0 || pointer.get(ADDRESS, 0).address() == 0) throw new IOException("缺少授权清单");
        return pointer.get(ADDRESS, 0);
    }

    private record Descriptor(MemorySegment value, MemorySegment dacl, MemorySegment label) implements AutoCloseable {
        void apply(MemorySegment handle) {
            try {
                int flags = 0x80000004 | (label.address() == 0 ? 0 : 16);
                int error = SET_SECURITY.number(handle, 1, flags, NULL, NULL, dacl, label);
                if (error != 0) throw new IOException("SetSecurityInfo Win32=" + error);
            } catch (IOException ex) {
                System.getLogger(WindowsProcessContainer.class.getName()).log(System.Logger.Level.ERROR, ex.getMessage());
                throw AgentMemoryException.isolation();
            }
        }
        @Override public void close() throws IOException { FREE_LOCAL.release(value); }
    }

    @Override public void close() throws IOException {
        if (!created) return;
        // 删除 profile 和释放 SID 独立收尾。即使删除抛错，也必须且只能释放一次 SID。
        var identity = sid;
        sid = null;
        try (java.io.Closeable releaseSid = () -> {
            if (identity != null && identity.address() != 0) FREE_SID.release(identity);
        }; var arena = Arena.ofConfined()) {
            var profile = wide(arena, name);
            // 只重试本轮创建的 profile。清理有过失败时保留首次错误，不把补救成功当作可提交。
            IOException failure = null;
            for (int attempt = 0; attempt < 4; attempt++) {
                if (attempt != 0) LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50L << (attempt - 1)));
                int status = DELETE_PROFILE.number(profile);
                if (status == 0) {
                    created = false;
                    break;
                }
                if (failure == null) failure = new IOException("DeleteAppContainerProfile HRESULT=" + status);
            }
            if (failure != null) throw failure;
        }
    }
}
