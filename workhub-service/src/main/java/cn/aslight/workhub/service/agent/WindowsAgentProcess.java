package cn.aslight.workhub.service.agent;

import java.io.*;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static cn.aslight.workhub.service.agent.AgentMemoryException.isolation;
import static cn.aslight.workhub.service.agent.WindowsProcessApi.*;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.*;

/**
 * Windows x64 的数字员工执行器。启动时原子指定无网络能力的 LPAC、独占 Job、三个标准句柄，
 * 在恢复挂起的主线程前核验身份。等待的终点是 Job 清空并释放 profile，不只是父进程退出。
 */
final class WindowsAgentProcess extends Process {
    private static final System.Logger LOG = System.getLogger(WindowsAgentProcess.class.getName());
    private static final int START_SUSPENDED = 4, UNICODE = 0x400, EXTENDED = 0x80000, NO_WINDOW = 0x08000000;
    private static final long HANDLES = 0x20002, CAPABILITIES = 0x20009, JOB_LIST = 0x2000D, OPT_OUT = 0x2000F;
    private static final Set<String> VARIABLES = Set.of("SYSTEMROOT", "WINDIR", "COMSPEC", "PATH", "PATHEXT",
            "HOME", "LANG", "APPDATA", "LOCALAPPDATA", "USERPROFILE", "TMP", "TEMP", "TMPDIR",
            "ZCODE_DATA_BASE_DIR", "ZCODE_STORAGE_DIR", "ZCODE_SESSION_DB_PATH", "ZCODE_LOG_DIR",
            "ZCODE_BUILTIN_PROVIDER_CONFIG_FILE", "ZCODE_PERSONAL_PROVIDER_CONFIG_FILE");

    private final WindowsProcessPipes pipes = new WindowsProcessPipes();
    private final WindowsProcessContainer container;
    private final CountDownLatch exit = new CountDownLatch(1);
    private MemorySegment job;
    private MemorySegment process;
    private ProcessHandle handle;
    private ProcessHandle.Info info;
    private int result = -1;
    private volatile boolean stopped;

    private WindowsAgentProcess(Path root) {
        this.container = new WindowsProcessContainer(root);
    }

    static WindowsAgentProcess start(ProcessBuilder builder, Path root) throws IOException {
        return start(builder, root, false);
    }

    static WindowsAgentProcess start(ProcessBuilder builder, Path root, boolean synthetic) throws IOException {
        return start(builder, root, synthetic, null);
    }

    static WindowsAgentProcess start(ProcessBuilder builder, Path root, boolean synthetic, Path packages) throws IOException {
        if (File.separatorChar != '\\' || ADDRESS.byteSize() != 8
                || !Set.of("amd64", "x86_64").contains(System.getProperty("os.arch").toLowerCase(Locale.ROOT))) {
            throw isolation();
        }
        var args = new ArrayList<>(builder.command());
        if (args.isEmpty() || !Path.of(args.getFirst()).equals(root.resolve("runtime/node.exe"))
                || builder.directory() == null || !builder.directory().toPath().equals(root.resolve("work"))) {
            throw isolation();
        }
        // 所有程序和工作目录已经逐段拒绝重解析点。避免 Node 从 C 盘根目录重新解析宿主祖先。
        args.addAll(1, List.of("--preserve-symlinks", "--preserve-symlinks-main", "--no-global-search-paths"));
        String env = environment(builder.environment());
        String command = args.stream().map(WindowsAgentProcess::quote).collect(Collectors.joining(" "));
        if (command.length() >= 32767) throw isolation();
        try {
            // 先完成全部系统函数绑定。缺少本机 API 时不得进入需要依赖这些函数的收尾。
            Objects.requireNonNull(CREATE_PROFILE);
        } catch (LinkageError | RuntimeException ex) {
            diagnostic("系统接口", ex);
            throw isolation();
        }
        var child = new WindowsAgentProcess(root);
        boolean launched = false;
        try (var arena = Arena.ofConfined()) {
            long begin = System.nanoTime();
            child.container.create(arena);
            long granted = System.nanoTime();
            // 当前进程尚未创建。包目录必须全新创建，每一项均继承本轮独占的只读目录权限。
            if (packages != null) {
                var target = root.resolve("runtime/glm/packages");
                WindowsAgentFiles.project(packages, target, true);
                LOG.log(System.Logger.Level.INFO, "Windows runtime grantMs=" + TimeUnit.NANOSECONDS.toMillis(granted - begin)
                        + " projectMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - granted));
            }
            child.createJob(arena);
            child.launch(arena, args.getFirst(), command, env, builder.directory().toString(), synthetic);
            Thread.ofPlatform().daemon().name("workhub-agent-job").start(child::reap);
            launched = true;
            return child;
        } catch (IOException | LinkageError | RuntimeException ex) {
            diagnostic("启动", ex);
            throw isolation();
        } finally {
            if (!launched) {
                child.terminateAndRelease();
                child.pipes.close();
            }
        }
    }

    static String environment(Map<String, String> input) {
        var env = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        for (var entry : input.entrySet()) {
            if (!VARIABLES.contains(entry.getKey().toUpperCase(Locale.ROOT))
                    || entry.getValue().indexOf('\0') >= 0 || env.put(entry.getKey(), entry.getValue()) != null) {
                throw isolation();
            }
        }
        if (!env.containsKey("SystemRoot")) throw isolation();
        // wide 会再补一个 NUL，环境块以两个 NUL 结束。
        return env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue() + '\0').collect(Collectors.joining());
    }

    /** 直接传给 CreateProcessW，不经 cmd 或 PowerShell 解析。 */
    static String quote(String value) {
        if (value.indexOf('\0') >= 0) throw isolation();
        var out = new StringBuilder("\"");
        int slashes = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                slashes++;
            } else {
                out.append("\\".repeat(c == '"' ? 2 * slashes + 1 : slashes)).append(c);
                slashes = 0;
            }
        }
        return out.append("\\".repeat(2 * slashes)).append('"').toString();
    }

    private void createJob(Arena arena) throws IOException {
        job = CREATE_JOB.pointer(NULL, NULL);
        var limits = arena.allocate(144, 8); // JOBOBJECT_EXTENDED_LIMIT_INFORMATION
        limits.set(JAVA_INT, 16, 0x2000); // KILL_ON_JOB_CLOSE，禁止 breakaway
        SET_JOB.require(job, 9, limits, (int) limits.byteSize());
    }

    private static void attribute(MemorySegment list, long key, MemorySegment data) throws IOException {
        UPDATE_ATTR.require(list, 0, key, data, data.byteSize(), NULL, NULL);
    }

    private void launch(Arena arena, String exe, String command, String env, String cwd, boolean synthetic) throws IOException {
        var size = arena.allocate(JAVA_LONG);
        if (INIT_ATTR.error(NULL, 4, 0, size) != 122) throw isolation(); // ERROR_INSUFFICIENT_BUFFER
        var attrs = arena.allocate(size.get(JAVA_LONG, 0), 8);
        var startup = arena.allocate(112, 8); // STARTUPINFOEXW
        startup.set(JAVA_INT, 0, 112);
        startup.set(JAVA_INT, 60, 0x100); // STARTF_USESTDHANDLES
        startup.set(ADDRESS, 104, attrs);
        var created = arena.allocate(24, 8); // PROCESS_INFORMATION
        INIT_ATTR.require(attrs, 4, 0, size);
        MemorySegment thread = null;
        try {
            attribute(attrs, CAPABILITIES, container.capabilities(arena));
            attribute(attrs, OPT_OUT, arena.allocateFrom(JAVA_INT, 1)); // 不继承 ALL APPLICATION PACKAGES 的授权
            attribute(attrs, JOB_LIST, arena.allocateFrom(ADDRESS, job));
            attribute(attrs, HANDLES, pipes.prepare(arena, startup));
            CREATE.require(wide(arena, exe), wide(arena, command), NULL, NULL, 1,
                    EXTENDED | UNICODE | NO_WINDOW | START_SUSPENDED, wide(arena, env), wide(arena, cwd), startup, created);
            process = created.get(ADDRESS, 0);
            thread = created.get(ADDRESS, 8);
            pipes.childStarted();
            var joined = arena.allocate(JAVA_INT);
            IN_JOB.require(process, job, joined);
            if (joined.get(JAVA_INT, 0) == 0) throw isolation();
            container.checkToken(arena, process);
            handle = ProcessHandle.of(Integer.toUnsignedLong(created.get(JAVA_INT, 16))).orElseThrow(AgentMemoryException::isolation);
            info = handle.info();
            if (info.startInstant().isEmpty()) throw isolation();
            pipes.drainError(synthetic);
            if (RESUME.number(thread) != 1) throw isolation();
        } finally {
            WindowsProcessApi.close(thread);
            FREE_ATTR.release(attrs);
        }
    }

    private void reap() {
        try (var arena = Arena.ofConfined()) {
            if (WAIT.number(process, -1) != 0) throw new IOException("WaitForSingleObject 失败");
            var code = arena.allocate(JAVA_INT);
            EXIT.require(process, code);
            result = code.get(JAVA_INT, 0);
        } catch (IOException | RuntimeException ex) {
            diagnostic("等待", ex);
        } finally {
            try { terminateAndRelease(); }
            finally { exit.countDown(); }
        }
    }

    private static Closeable releaseHandle(MemorySegment handle) {
        return () -> {
            if (handle != null && handle.address() != 0) CLOSE.require(handle);
        };
    }

    private synchronized void terminateAndRelease() {
        // 反序关闭。即便终止或查询失败，也先关闭唯一的 Job 句柄触发 KILL_ON_JOB_CLOSE，
        // 再释放进程句柄、profile 和 SID。兜底关闭不能代替 Job 清空的证据。
        try (var profile = container;
             var releaseProcess = releaseHandle(process);
             var releaseJob = releaseHandle(job);
             var arena = Arena.ofConfined()) {
            if (process != null) {
                if (job == null) throw new IOException("无法确认已关闭的 Job");
                STOP_JOB.require(job, 1);
                var accounting = arena.allocate(48, 8);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (true) {
                    QUERY_JOB.require(job, 1, accounting, 48, NULL);
                    if (accounting.get(JAVA_INT, 40) == 0) break;
                    if (System.nanoTime() >= until) throw new IOException("Job 尚有存活进程");
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
            }
        } catch (IOException | RuntimeException | LinkageError ex) {
            result = -1;
            diagnostic("未确认完整回收", ex);
            for (var failure : ex.getSuppressed()) diagnostic("清理", failure);
            return;
        } finally {
            job = process = null;
            pipes.exited();
        }
        stopped = true;
    }

    private static void diagnostic(String stage, Throwable ex) {
        String reason = ex instanceof IOException && ex.getMessage() != null
                && ex.getMessage().matches("[a-zA-Z]+ (Win32|HRESULT)=-?[0-9]+") ? ex.getMessage() : ex.getClass().getSimpleName();
        // 不记录用户路径、参数、环境或任意异常正文，仅保留实现内部的位置。
        String location = Arrays.stream(ex.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith(WindowsAgentProcess.class.getPackageName() + ".Windows"))
                .filter(frame -> !frame.getClassName().startsWith(WindowsProcessApi.class.getName()))
                .findFirst().map(frame -> frame.getFileName() + "." + frame.getMethodName() + ":" + frame.getLineNumber())
                .orElse("unknown");
        LOG.log(System.Logger.Level.ERROR, "Windows 员工隔离" + stage + "，原因=" + reason + "，位置=" + location);
    }

    String diagnosticTags() { return pipes.probeStage(); }
    boolean confirmedStopped() { return stopped; }
    @Override public OutputStream getOutputStream() { return pipes.stdin(); }
    @Override public InputStream getInputStream() { return pipes.stdout(); }
    @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
    @Override public long pid() { return handle.pid(); }
    @Override public ProcessHandle toHandle() { return handle; }
    @Override public ProcessHandle.Info info() { return info; }
    @Override public boolean isAlive() { return exit.getCount() != 0; }
    @Override public int waitFor() throws InterruptedException { exit.await(); return result; }
    @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return exit.await(timeout, unit); }
    @Override public int exitValue() {
        if (isAlive()) throw new IllegalThreadStateException("受限进程尚未退出");
        return result;
    }
    @Override public synchronized void destroy() {
        if (job == null) return;
        try { STOP_JOB.require(job, 1); }
        catch (IOException | RuntimeException | LinkageError ex) {
            // 等待线程可能仍在等父进程退出，不能等它返回才触发最后一个 Job 句柄关闭。
            diagnostic("终止", ex);
            var failedJob = job;
            job = null;
            WindowsProcessApi.close(failedJob);
        }
    }
    @Override public Process destroyForcibly() { destroy(); return this; }

    /** 同一隔离路径验证读写、只读程序、相邻私有数据和回环网络。仅检查合成文件，不能把启动崩溃当成拒绝成功。 */
    static void verify(ProcessBuilder builder, Path root) throws IOException, InterruptedException {
        WindowsProcessContainer.validateRoot(root);
        String marker = UUID.randomUUID().toString();
        Path outside = root.resolveSibling(".probe-" + marker);
        Path inside = root.resolve("work/probe-" + marker);
        AgentMemoryFiles.write(root.getParent(), outside, marker.getBytes(StandardCharsets.UTF_8));
        try (var server = new ServerSocket()) {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            var probe = new ProcessBuilder(builder.command().getFirst(), "-e", PROBE, inside.toString(),
                    outside.toString(), marker, Integer.toString(server.getLocalPort())).directory(builder.directory());
            probe.environment().clear();
            probe.environment().putAll(builder.environment());
            var child = start(probe, root, true);
            try (var output = child.getInputStream()) {
                try {
                    if (!child.waitFor(15, TimeUnit.SECONDS)) throw isolation();
                } finally {
                    // 先停止进程树再关管道，防止超时或中断时 close 等待仍持有写端的子进程。
                    if (child.isAlive()) child.destroyForcibly();
                    if (!child.waitFor(5, TimeUnit.SECONDS) || !child.confirmedStopped()) throw isolation();
                }
                byte[] expected = marker.getBytes(StandardCharsets.UTF_8);
                if (child.exitValue() != 0
                        || !Arrays.equals(output.readNBytes(64), expected)
                        || !Arrays.equals(WindowsAgentFiles.read(inside, 64), expected)
                        || !Arrays.equals(WindowsAgentFiles.read(outside, 64), expected)) {
                    LOG.log(System.Logger.Level.ERROR, "Windows 员工隔离探针未通过，退出码=" + child.exitValue()
                            + " probe=" + child.pipes.probeStage());
                    throw isolation();
                }
            }
        } finally {
            Files.deleteIfExists(outside);
            Files.deleteIfExists(inside);
        }
    }

    private static final String PROBE = """
            const fs = require('node:fs'), net = require('node:net');
            fs.writeSync(2,'WH_PROBE_RUNTIME\\n');
            const [inside, outside, marker, port] = process.argv.slice(1);
            function denied(call, code) {
              try { call(); } catch (err) {
                if (err.code === 'EACCES' || err.code === 'EPERM') return;
                process.exit(code + 1);
              }
              process.exit(code);
            }
            fs.writeFileSync(inside, marker, {flag: 'wx'});
            if (fs.readFileSync(inside, 'utf8') !== marker) process.exit(11);
            fs.writeSync(2,'WH_PROBE_WRITE\\n');
            denied(() => fs.readFileSync(outside), 12);
            denied(() => fs.openSync(outside, 'r+'), 14);
            denied(() => fs.writeFileSync(require('node:path').join(require('node:path').dirname(process.execPath), marker),
                                          marker, {flag:'wx'}), 16);
            fs.writeSync(2,'WH_PROBE_BOUNDARY\\n');
            const socket = net.connect(Number(port), '127.0.0.1');
            socket.on('connect', () => process.exit(18));
            socket.on('error', err => {
              if (err.code !== 'EACCES' && err.code !== 'EPERM') process.exit(19);
              process.stdout.write(marker);
            });
            """;
}
