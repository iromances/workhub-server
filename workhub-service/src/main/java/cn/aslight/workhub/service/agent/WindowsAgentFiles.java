package cn.aslight.workhub.service.agent;

import java.io.IOException;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.*;
import static java.nio.charset.StandardCharsets.UTF_16LE;

/**
 * Windows 的默认文件系统不提供 SecureDirectoryStream。以本地卷根为锚，每次只向已打开
 * 的父目录请求一个子节点，禁止重解析和删除共享。读取只用最终句柄，不再按文件名打开。
 */
final class WindowsAgentFiles {
    private WindowsAgentFiles() {}

    private static final Pattern DEVICE = Pattern.compile(
            "(?i)(?:CON|PRN|AUX|NUL|CONIN[$]|CONOUT[$]|CLOCK[$]|(?:COM|LPT)[0-9¹²³]) *");
    private static final int DIRECTORY = 0x10, DEVICE_ATTRIBUTE = 0x40, REPARSE = 0x400;
    private static final int READ_DATA = 1, DELETE = 0x10000, READ_CONTROL = 0x20000, WRITE_DAC = 0x40000, WRITE_OWNER = 0x80000;
    private static final int SECURITY_ACCESS = READ_DATA | READ_CONTROL | WRITE_DAC | WRITE_OWNER;
    private static final int MAX_TREE_DEPTH = 128, MAX_GRANT_ENTRIES = 32_768;

    static void checkName(String name) {
        int dot = name.indexOf('.');
        if (name.isBlank() || name.length() > 255 || name.endsWith(".") || name.endsWith(" ")
                || name.indexOf(':') >= 0 || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.chars().anyMatch(Character::isISOControl) || !UTF_16LE.newEncoder().canEncode(name)
                || DEVICE.matcher(dot < 0 ? name : name.substring(0, dot)).matches()) throw denied();
    }

    /** 校验创建目标。只允许确实不存在的后缀，不把拒绝访问当作不存在。 */
    static void checkTarget(Path file) {
        visit(file, true, 0, (handles, info) -> null);
    }

    static void check(Path file) throws IOException {
        visit(file, false, 0, (handles, info) -> null);
    }

    /**
     * 仅在启动进程之前执行。第一遍核完整树，第二遍按原父目录、名称、卷和文件标识复核，
     * 叶到根授权。根句柄跨两遍持有，子句柄与当前递归同寿命，回调不得保存或释放句柄。
     */
    static void updateTreeSecurity(Path root, BiConsumer<Path, MemorySegment> operation) {
        Path path = root.toAbsolutePath().normalize();
        if (path.getNameCount() == 0 || operation == null) throw denied();
        visit(path, false, SECURITY_ACCESS, (handles, info) -> {
            if (!info.directory()) throw denied();
            var verified = new HashMap<Id, Node>();
            int limit = Math.min(MAX_TREE_DEPTH, 256 - path.getNameCount());
            handles.security(info, null, Path.of(""), limit, verified, null);
            handles.security(info, null, Path.of(""), limit, verified, operation);
            if (!verified.isEmpty()) throw denied();
            return null;
        });
    }

    /** 只投影本轮需要的已安装程序。用同一源句柄完成校验与复制，无需为每个包文件重开祖先目录。 */
    static void project(Path source, Path target, boolean directory) {
        if (target.toAbsolutePath().normalize().startsWith(source.toAbsolutePath().normalize())) throw denied();
        visit(source, false, READ_DATA, (handles, info) -> {
            if (info.directory() != directory) throw denied();
            var buffer = handles.arena.allocate(65536);
            handles.project(info, target, Math.min(32, 256 - source.toAbsolutePath().getNameCount()), buffer);
            return null;
        });
    }

    static Object proofKey(Path file, int length) {
        return visit(file, false, 0, (handles, info) -> {
            if (info.directory() || info.size() != length) throw unavailable();
            return info.id();
        });
    }

    /** CLI 产物可能含有目录联接。不能用 Files.walk 递归后再按路径删除。 */
    static void removeTree(Path root) throws IOException {
        try {
            if (root.toAbsolutePath().normalize().getNameCount() == 0) throw denied();
            visit(root, true, READ_DATA | DELETE, (handles, info) -> {
                handles.remove(info, 0);
                return null;
            });
        } catch (AgentMemoryException e) {
            throw new IOException("无法安全清理本轮目录", e);
        }
    }

    static byte[] read(Path file, int max) {
        return visit(file, false, READ_DATA, (handles, info) -> {
            if (info.directory()) throw denied();
            if (info.size() > max) throw bad("文件超过上限");
            int length = Math.toIntExact(info.size());
            var data = handles.arena.allocate(Math.max(1, length));
            var count = handles.arena.allocate(JAVA_INT);
            var leaf = handles.open.getLast();
            if (length != 0 && ((int) Win.READ.invokeExact(leaf, data, length, count, NULL) == 0
                    || count.get(JAVA_INT, 0) != length)) throw unavailable();
            if (!info.equals(handles.info(leaf))) throw denied();
            return data.asSlice(0, length).toArray(JAVA_BYTE);
        });
    }

    private record Id(long volume, long low, long high) {}
    private record Info(Id id, boolean directory, long size, long written) {}
    private record Node(Id parent, String name, Info file) {}

    @FunctionalInterface
    private interface Operation<T> {
        T run(Handles handles, Info info) throws Throwable;
    }

    @FunctionalInterface
    private interface Child {
        void visit(String name, Handles handles, Info info) throws Throwable;
    }

    private static <T> T visit(Path input, boolean missingAllowed, int access, Operation<T> operation) {
        Path path = input.toAbsolutePath().normalize();
        if (path.getFileSystem() != FileSystems.getDefault() || path.getRoot() == null
                || !path.getRoot().toString().matches("[A-Za-z]:\\\\") || path.getNameCount() > 256) throw denied();
        path.forEach(part -> checkName(part.toString()));
        if (ADDRESS.byteSize() != 8) throw unavailable();
        try (var handles = new Handles()) {
            Info info = handles.drive(path.getRoot().toString());
            long volume = info.id().volume();
            for (int i = 0; i < path.getNameCount(); i++) {
                if (!info.directory()) throw denied();
                info = handles.child(handles.open.getLast(), path.getName(i).toString(), i == path.getNameCount() - 1, access);
                if (info == null && missingAllowed) return null;
                if (info == null) throw unavailable();
                if (info.id().volume() != volume) throw denied();
            }
            return operation.run(handles, info);
        } catch (AgentMemoryException e) {
            throw e;
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            throw unavailable();
        }
    }

    private static final class Handles implements AutoCloseable {
        private final Arena arena = Arena.ofConfined();
        private final List<MemorySegment> open = new ArrayList<>();
        private final MemorySegment basic = arena.allocate(52, 4);
        private final MemorySegment identity = arena.allocate(24, 8);

        private static final int READ_ATTRIBUTES = 0x80, SYNCHRONIZE = 0x100000, TRAVERSE = 0x20;
        private static final int SHARE_READ = 1, SHARE_WRITE = 2;

        Info drive(String root) throws Throwable {
            var name = arena.allocateFrom(root, UTF_16LE);
            if ((int) Win.DRIVE_TYPE.invokeExact(name) != 3) throw denied(); // DRIVE_FIXED
            int flags = 0x02000000 | 0x00200000; // BACKUP_SEMANTICS | OPEN_REPARSE_POINT
            var handle = (MemorySegment) Win.CREATE.invokeExact(name, READ_ATTRIBUTES | SYNCHRONIZE | TRAVERSE,
                    SHARE_READ | SHARE_WRITE, NULL, 3, flags, NULL);
            if (handle.address() == -1L || handle.address() == 0) throw unavailable();
            open.add(handle);
            return info(handle);
        }

        Info child(MemorySegment parent, String name, boolean last, int requested) throws Throwable {
            // Windows x64 UNICODE_STRING、OBJECT_ATTRIBUTES 和 IO_STATUS_BLOCK。
            var string = arena.allocate(16, 8);
            string.set(JAVA_SHORT, 0, (short) (2 * name.length()));
            string.set(JAVA_SHORT, 2, (short) (2 * name.length() + 2));
            string.set(ADDRESS, 8, arena.allocateFrom(name, UTF_16LE));
            var attributes = arena.allocate(48, 8);
            attributes.set(JAVA_INT, 0, 48);
            attributes.set(ADDRESS, 8, parent);
            attributes.set(ADDRESS, 16, string);
            attributes.set(JAVA_INT, 24, 0x40 | 0x1000); // OBJ_CASE_INSENSITIVE | OBJ_DONT_REPARSE
            var result = arena.allocate(ADDRESS);
            // 目录请求 TRAVERSE，纯属性句柄不参与 Windows 共享访问检查。
            int access = READ_ATTRIBUTES | SYNCHRONIZE | (last ? requested : TRAVERSE);
            int share = last && requested != 0 ? SHARE_READ : SHARE_READ | SHARE_WRITE;
            int options = 0x00200000 | 0x20; // FILE_OPEN_REPARSE_POINT | FILE_SYNCHRONOUS_IO_NONALERT
            int status = (int) Win.NT_CREATE.invokeExact(result, access, attributes, arena.allocate(16, 8),
                    NULL, 0, share, 1, options, NULL, 0); // FILE_OPEN，不创建
            if (status == 0xC0000034 || status == 0xC000003A) return null; // NAME / PATH NOT FOUND
            if (status != 0) throw denied();
            var handle = result.get(ADDRESS, 0);
            open.add(handle);
            return info(handle);
        }

        void children(Info file, int access, Child visitor) throws Throwable {
            if (!file.directory()) return;
            var handle = open.getLast();
            var ioStatus = arena.allocate(16, 8);
            var entry = arena.allocate(1024, 8);
            // FileNamesInformation。第二遍仍使用同一个根目录句柄，须显式重置枚举位置。
            byte restart = 1;
            while (true) {
                int status = (int) Win.NEXT.invokeExact(handle, NULL, NULL, NULL, ioStatus, entry,
                        1024, 12, (byte) 1, NULL, restart);
                restart = 0;
                if (status == 0x80000006) break; // STATUS_NO_MORE_FILES
                if (status != 0) throw unavailable();
                int length = entry.get(JAVA_INT, 8);
                if (length <= 0 || length > 510 || length % 2 != 0
                        || ioStatus.get(JAVA_LONG, 8) < length + 12) throw denied();
                String name = new String(entry.asSlice(12, length).toArray(JAVA_CHAR));
                if (name.equals(".") || name.equals("..")) continue;
                checkName(name);
                try (var sub = new Handles()) {
                    var node = sub.child(handle, name, true, access);
                    if (node == null || node.id().volume() != file.id().volume()) throw denied();
                    visitor.visit(name, sub, node);
                }
            }
        }

        void project(Info file, Path target, int remaining, MemorySegment data) throws Throwable {
            if (remaining < 0 || Thread.currentThread().isInterrupted()) throw denied();
            var handle = open.getLast();
            if (file.directory()) {
                Files.createDirectory(target);
                children(file, READ_DATA, (name, sub, node) ->
                        sub.project(node, target.resolve(name), remaining - 1, data));
            } else {
                var count = arena.allocate(JAVA_INT);
                try (var out = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    for (long left = file.size(); left > 0;) {
                        int n = (int) Math.min(left, data.byteSize());
                        if ((int) Win.READ.invokeExact(handle, data, n, count, NULL) == 0
                                || count.get(JAVA_INT, 0) != n) throw unavailable();
                        var bytes = data.asSlice(0, n).asByteBuffer();
                        while (bytes.hasRemaining()) if (out.write(bytes) <= 0) throw unavailable();
                        left -= n;
                    }
                }
            }
            if (!file.equals(info(handle))) throw denied();
        }

        void security(Info file, Id parent, Path relative, int remaining, Map<Id, Node> verified,
                      BiConsumer<Path, MemorySegment> apply) throws Throwable {
            if (remaining < 0 || Thread.currentThread().isInterrupted()) throw denied();
            var expected = new Node(parent, relative.getFileName().toString(), file);
            if (apply == null) {
                if (verified.size() >= MAX_GRANT_ENTRIES || verified.putIfAbsent(file.id(), expected) != null) throw denied();
            } else if (!expected.equals(verified.remove(file.id()))) {
                throw denied();
            }
            // READ_DATA 在目录上即 FILE_LIST_DIRECTORY。两遍都拒绝共享写入和删除。
            children(file, SECURITY_ACCESS, (name, sub, node) ->
                    sub.security(node, file.id(), relative.resolve(name), remaining - 1, verified, apply));
            var handle = open.getLast();
            if (file.directory() && !file.equals(info(handle))) throw denied();
            if (apply == null) return;
            apply.accept(relative, handle);
            if (!file.id().equals(info(handle).id())) throw denied();
        }

        void remove(Info file, int depth) throws Throwable {
            if (depth > MAX_TREE_DEPTH) throw denied();
            var handle = open.getLast();
            children(file, READ_DATA | DELETE, (name, sub, node) -> sub.remove(node, depth + 1));
            if (!file.id().equals(info(handle).id())) throw denied();
            // FileDispositionInfo 仅删除已核实的对象，非空目录、重解析点、硬链接等留待补偿。
            var delete = arena.allocateFrom(JAVA_BYTE, (byte) 1);
            if ((int) Win.DISPOSE.invokeExact(handle, 4, delete, 1) == 0) throw unavailable();
        }

        Info info(MemorySegment handle) throws Throwable {
            // BY_HANDLE_FILE_INFORMATION 校验文件类型与链接数；FileIdInfo 保留 128 位文件标识。
            if ((int) Win.TYPE.invokeExact(handle) != 1
                    || (int) Win.BASIC.invokeExact(handle, basic) == 0
                    || (int) Win.INFO.invokeExact(handle, 18, identity, 24) == 0) throw unavailable();
            int flags = basic.get(JAVA_INT, 0);
            boolean directory = (flags & DIRECTORY) != 0;
            if ((flags & (DEVICE_ATTRIBUTE | REPARSE)) != 0
                    || !directory && basic.get(JAVA_INT, 40) != 1) throw denied();
            var id = new Id(identity.get(JAVA_LONG, 0), identity.get(JAVA_LONG, 8), identity.get(JAVA_LONG, 16));
            long size = ((long) basic.get(JAVA_INT, 32) << 32) | Integer.toUnsignedLong(basic.get(JAVA_INT, 36));
            if (size < 0 || (id.low() | id.high()) == 0) throw unavailable();
            return new Info(id, directory, size, basic.get(JAVA_LONG_UNALIGNED, 20));
        }

        @Override public void close() {
            boolean failed = false;
            for (var handle : open.reversed()) {
                try {
                    if ((int) Win.CLOSE.invokeExact(handle) == 0) failed = true;
                } catch (Throwable failure) {
                    failed = true;
                }
            }
            arena.close();
            if (failed) throw unavailable();
        }
    }

    /** 仅在 Windows 访问本机文件时链接系统库。 */
    private static final class Win {
        private static final SymbolLookup LIB = SymbolLookup.libraryLookup("kernel32.dll", Arena.global())
                .or(SymbolLookup.libraryLookup("ntdll.dll", Arena.global()));
        private static final MethodHandle DRIVE_TYPE = call("GetDriveTypeW", JAVA_INT, ADDRESS);
        private static final MethodHandle CREATE = call("CreateFileW", ADDRESS, ADDRESS, JAVA_INT, JAVA_INT,
                ADDRESS, JAVA_INT, JAVA_INT, ADDRESS);
        private static final MethodHandle NT_CREATE = call("NtCreateFile", JAVA_INT, ADDRESS, JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT);
        private static final MethodHandle TYPE = call("GetFileType", JAVA_INT, ADDRESS);
        private static final MethodHandle BASIC = call("GetFileInformationByHandle", JAVA_INT, ADDRESS, ADDRESS);
        private static final MethodHandle INFO = call("GetFileInformationByHandleEx", JAVA_INT,
                ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
        private static final MethodHandle READ = call("ReadFile", JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
        private static final MethodHandle NEXT = call("NtQueryDirectoryFile", JAVA_INT, ADDRESS, ADDRESS, ADDRESS,
                ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_BYTE, ADDRESS, JAVA_BYTE);
        private static final MethodHandle DISPOSE = call("SetFileInformationByHandle", JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
        private static final MethodHandle CLOSE = call("CloseHandle", JAVA_INT, ADDRESS);

        private static MethodHandle call(String name, MemoryLayout result, MemoryLayout... args) {
            return Linker.nativeLinker().downcallHandle(LIB.find(name).orElseThrow(), FunctionDescriptor.of(result, args));
        }
    }
}
